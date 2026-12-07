package com.bettermifitness.sync.sync

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.health.MiSleepPilotLedger
import com.bettermifitness.sync.health.MiSleepPilotPlan
import com.bettermifitness.sync.health.MiSleepPilotProtocol
import com.bettermifitness.sync.health.PixelSleepArchive
import com.bettermifitness.sync.health.cnSleepProtocol
import com.bettermifitness.sync.health.readPixelHeartRate
import com.mifitness.miclient.api.MiDataClient
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Android implementation of [SleepWritebackEnv].
 *
 * Heart-rate writes go through [MiDataClient.encryptedPost] with a serialized
 * JSON payload, NOT through [MiDataClient.post] with a Map: the Map path
 * re-encodes JsonObject rows via toString and corrupts them
 * (MiDataClient.mapToJsonElement has no JsonElement branch). The serialized
 * payload is byte-identical to what the sleep protocol sends for sleep rows.
 */
internal class AndroidSleepWritebackEnv(
    private val context: Context,
    private val session: MiSessionManager,
    private val syncPreferences: SyncPreferencesPort,
) : SleepWritebackEnv {
    private val healthConnectClient: HealthConnectClient by lazy {
        HealthConnectClient.getOrCreate(context)
    }

    /** Handle wrapping the live client; the loop only sees the three fields. */
    private class AndroidHandle(val client: MiDataClient) : SleepWritebackHandle {
        override val accountId: String get() = client.accountId
        override val healthHost: String get() = client.healthHost
        override val phoneId: String get() = client.phoneId
    }

    override suspend fun loadArchiveSessions() = PixelSleepArchive.load(context)

    override suspend fun activeSession(): SleepWritebackHandle? {
        if (!session.ensureActive()) return null
        return try {
            AndroidHandle(session.api.dataClient())
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun syncRangeDays(): Int = syncPreferences.syncRangeDays.first()

    override suspend fun isPilotConfirmed(accountId: String): Boolean =
        PixelSleepArchive.confirmedPilot(context, accountId)

    override suspend fun confirmPilot(accountId: String) =
        PixelSleepArchive.confirmPilot(context, accountId)

    override fun pilotLedger(accountId: String): MiSleepPilotLedger =
        PixelSleepArchive.pilotLedger(context, accountId)

    override suspend fun readHeartRate(startMs: Long, endMs: Long): List<HeartRateSample> =
        readPixelHeartRate(healthConnectClient, startMs, endMs)

    override suspend fun writeHeartRate(handle: SleepWritebackHandle, rows: List<JsonObject>) {
        val client = (handle as AndroidHandle).client
        val payload = buildJsonObject {
            put("phone_id", client.phoneId)
            put("data_list", JsonArray(rows))
        }
        val result = client.encryptedPost(
            path = "/app/v1/data/up_fitness_data",
            payload = payload.toString(),
        )
        val code = (result as? JsonObject)?.get("code")
            ?.let { (it as? JsonPrimitive)?.intOrNull }
        check(code == 0) { "Heart rate write was not confirmed (code=$code)" }
    }

    override suspend fun readCloudHeartRate(
        handle: SleepWritebackHandle,
        plan: MiSleepPilotPlan,
    ): List<JsonObject> {
        val client = (handle as AndroidHandle).client
        return cnSleepProtocol(client, readOnly = true).readHeartRateRows(plan)
    }

    override suspend fun isHeartRateBackfilled(accountId: String, dayStartSeconds: Long): Boolean =
        PixelSleepArchive.isHeartRateBackfilled(context, accountId, dayStartSeconds)

    override suspend fun markHeartRateBackfilled(accountId: String, dayStartSeconds: Long) =
        PixelSleepArchive.markHeartRateBackfilled(context, accountId, dayStartSeconds)

    override suspend fun clearHeartRateBackfilled(accountId: String, dayStartSeconds: Long) =
        PixelSleepArchive.clearHeartRateBackfilled(context, accountId, dayStartSeconds)

    override fun sleepProtocol(handle: SleepWritebackHandle): MiSleepPilotProtocol {
        val client = (handle as AndroidHandle).client
        return cnSleepProtocol(client)
    }
}
