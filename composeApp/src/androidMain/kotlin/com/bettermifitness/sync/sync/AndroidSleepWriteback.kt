package com.bettermifitness.sync.sync

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.health.MiSleepPilotLedger
import com.bettermifitness.sync.health.MiSleepPilotPlan
import com.bettermifitness.sync.health.MiSleepPilotProtocol
import com.bettermifitness.sync.health.PixelSleepArchive
import com.bettermifitness.sync.health.PixelSleepSession
import com.bettermifitness.sync.health.cnSleepProtocol
import com.bettermifitness.sync.health.countHeartRateByOrigin
import com.bettermifitness.sync.health.readPixelHeartRate
import com.bettermifitness.sync.health.readPixelSleepHistory
import com.mifitness.miclient.api.MiDataClient
import kotlinx.coroutines.CancellationException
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
 * Heart-rate writes go through [MiDataClient.requestCnSleep], the same CN
 * health form (buildCnHealthForm + region_tag/handleparams headers) the
 * sleep protocol uses, with a serialized JSON payload. The generic
 * encryptedPost channel this used before never landed a single night on
 * the CN host; the Map-based post path is also out, it re-encodes
 * JsonObject rows via toString and corrupts them
 * (MiDataClient.mapToJsonElement has no JsonElement branch).
 */
internal class AndroidSleepWritebackEnv(
    private val context: Context,
    private val session: MiSessionManager,
    private val syncPreferences: SyncPreferencesPort,
) : SleepWritebackEnv {
    private companion object {
        const val TAG = "SleepWriteback"
    }

    private val healthConnectClient: HealthConnectClient by lazy {
        HealthConnectClient.getOrCreate(context)
    }

    /** Handle wrapping the live client; the loop only sees the three fields. */
    private class AndroidHandle(val client: MiDataClient) : SleepWritebackHandle {
        override val accountId: String get() = client.accountId
        override val healthHost: String get() = client.healthHost
        override val phoneId: String get() = client.phoneId
    }

    /**
     * Refresh the local archive from Health Connect before every write-back, so
     * a scheduled run also sees sleep that arrived since the preview page was
     * last opened. A failed refresh (e.g. background read denied) never fails
     * the sync: the stored archive is used instead.
     */
    override suspend fun loadArchiveSessions(): List<PixelSleepSession> {
        try {
            val incoming = readPixelSleepHistory(healthConnectClient)
            PixelSleepArchive.merge(context, incoming)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Sleep archive refresh failed; using stored archive", e)
        }
        return PixelSleepArchive.load(context)
    }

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

    override suspend fun heartRateOriginCounts(startMs: Long, endMs: Long): Map<String, Int> =
        countHeartRateByOrigin(healthConnectClient, startMs, endMs)

    override suspend fun writeHeartRate(handle: SleepWritebackHandle, rows: List<JsonObject>) {
        val client = (handle as AndroidHandle).client
        val payload = buildJsonObject {
            put("phone_id", client.phoneId)
            put("data_list", JsonArray(rows))
        }
        val result = client.requestCnSleep(
            path = "/app/v1/data/up_fitness_data",
            payload = payload,
        )
        val code = (result as? JsonObject)?.get("code")
            ?.let { (it as? JsonPrimitive)?.intOrNull }
        check(code == 0) { "Heart rate write was not confirmed (code=$code)" }
    }

    override suspend fun readCloudHeartRate(
        handle: SleepWritebackHandle,
        startSeconds: Long,
        endSeconds: Long,
    ): List<JsonObject> {
        val client = (handle as AndroidHandle).client
        return cnSleepProtocol(client, readOnly = true)
            .readHeartRateRowsInWindow(startSeconds, endSeconds)
    }

    override suspend fun isHeartRateBackfilled(accountId: String, dayStartSeconds: Long): Boolean =
        PixelSleepArchive.isHeartRateBackfilled(context, accountId, dayStartSeconds)

    override suspend fun markHeartRateBackfilled(accountId: String, dayStartSeconds: Long) =
        PixelSleepArchive.markHeartRateBackfilled(context, accountId, dayStartSeconds)

    override suspend fun clearHeartRateBackfilled(accountId: String, dayStartSeconds: Long) =
        PixelSleepArchive.clearHeartRateBackfilled(context, accountId, dayStartSeconds)

    override suspend fun isDayHeartRateBackfilled(accountId: String, dayStartSeconds: Long): Boolean =
        PixelSleepArchive.isDayHeartRateBackfilled(context, accountId, dayStartSeconds)

    override suspend fun markDayHeartRateBackfilled(accountId: String, dayStartSeconds: Long) =
        PixelSleepArchive.markDayHeartRateBackfilled(context, accountId, dayStartSeconds)

    override fun sleepProtocol(handle: SleepWritebackHandle): MiSleepPilotProtocol {
        val client = (handle as AndroidHandle).client
        return cnSleepProtocol(client)
    }
}
