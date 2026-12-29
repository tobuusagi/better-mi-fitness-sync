package com.bettermifitness.sync.health

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Separate from account credentials. No cloud backup or plaintext fallback. */
internal object PixelSleepArchive {
    private val lock = Mutex()

    @Suppress("DEPRECATION")
    private fun prefs(context: Context) = EncryptedSharedPreferences.create(
        context.applicationContext,
        "pixel_sleep_archive",
        MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    /** Pass the active account's stable ID, not a token. A failed write never frees its slot. */
    fun pilotLedger(context: Context, accountId: String): MiSleepPilotLedger {
        require(accountId.isNotBlank())
        return object : MiSleepPilotLedger {
            override suspend fun wasReserved(dayStartSeconds: Long): Boolean = withContext(Dispatchers.IO) {
                lock.withLock { prefs(context).contains("mi_sleep_pilot_v1:$dayStartSeconds:$accountId") }
            }
            override suspend fun reserve(dayStartSeconds: Long): Boolean = withContext(Dispatchers.IO) {
                lock.withLock {
                    val store = prefs(context)
                    val key = "mi_sleep_pilot_v1:$dayStartSeconds:$accountId"
                    if (store.contains(key)) return@withLock false
                    check(store.edit().putBoolean(key, true).commit()) { "Sleep pilot reservation failed" }
                    true
                }
            }
            override suspend fun clearReservation(dayStartSeconds: Long) {
                withContext(Dispatchers.IO) {
                    lock.withLock {
                        prefs(context).edit()
                            .remove("mi_sleep_pilot_v1:$dayStartSeconds:$accountId").commit()
                    }
                }
            }
        }
    }

    // Distinct from the raw append ledger. A failed or ambiguous write cannot be repeated.
    suspend fun saveDailyTestBackup(
        context: Context, accountId: String, day: Long, original: JsonObject, candidate: JsonObject,
    ): Boolean = withContext(Dispatchers.IO) {
        require(accountId.isNotBlank() && day == MI_DAILY_MERGE_TEST_DAY)
        lock.withLock {
            val store = prefs(context)
            val key = "mi_sleep_daily_test_v1:$day:$accountId"
            if (store.contains(key)) return@withLock false
            val snapshot = JsonObject(mapOf("original" to original, "candidate" to candidate))
            check(store.edit().putString(key, snapshot.toString()).commit()) { "Daily sleep backup failed" }
            true
        }
    }

    suspend fun load(context: Context): List<PixelSleepSession> = withContext(Dispatchers.IO) {
        lock.withLock { prefs(context).getString("archive_v1", null)?.let(PixelSleepArchiveCodec::decode).orEmpty() }
    }

    suspend fun confirmedPilot(context: Context, accountId: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock { prefs(context).getBoolean("mi_sleep_verified_v1:$accountId", false) }
    }

    suspend fun confirmPilot(context: Context, accountId: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(prefs(context).edit().putBoolean("mi_sleep_verified_v1:$accountId", true).commit()) {
                "Sleep confirmation commit failed"
            }
        }
    }

    /** True when this account has a pilot reservation on or after the given day. */
    suspend fun hasPilotReservation(
        context: Context,
        accountId: String,
        sinceDayStartSeconds: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            prefs(context).all.keys.any { key ->
                if (!key.startsWith("mi_sleep_pilot_v1:") || !key.endsWith(":$accountId")) return@any false
                val day = key.removePrefix("mi_sleep_pilot_v1:")
                    .removeSuffix(":$accountId").toLongOrNull() ?: return@any false
                day >= sinceDayStartSeconds
            }
        }
    }

    suspend fun isHeartRateBackfilled(
        context: Context,
        accountId: String,
        dayStartSeconds: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        lock.withLock { prefs(context).getBoolean("mi_sleep_hr_v1:$dayStartSeconds:$accountId", false) }
    }

    suspend fun markHeartRateBackfilled(
        context: Context,
        accountId: String,
        dayStartSeconds: Long,
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(
                prefs(context).edit()
                    .putBoolean("mi_sleep_hr_v1:$dayStartSeconds:$accountId", true).commit(),
            ) { "Heart rate backfill commit failed" }
        }
    }

    suspend fun isDayHeartRateBackfilled(
        context: Context,
        accountId: String,
        dayStartSeconds: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        lock.withLock { prefs(context).getBoolean("mi_day_hr_v2:$dayStartSeconds:$accountId", false) }
    }

    suspend fun markDayHeartRateBackfilled(
        context: Context,
        accountId: String,
        dayStartSeconds: Long,
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(
                prefs(context).edit()
                    .putBoolean("mi_day_hr_v2:$dayStartSeconds:$accountId", true).commit(),
            ) { "Day heart rate backfill commit failed" }
        }
    }

    /** Clear the backfill flag after the day's heart-rate rows were deleted (overwrite). */
    suspend fun clearHeartRateBackfilled(
        context: Context,
        accountId: String,
        dayStartSeconds: Long,
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(
                prefs(context).edit()
                    .remove("mi_sleep_hr_v1:$dayStartSeconds:$accountId").commit(),
            ) { "Heart rate backfill clear failed" }
        }
    }

    suspend fun merge(context: Context, incoming: List<PixelSleepSession>): List<PixelSleepSession> =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val prefs = prefs(context)
                val previous = prefs.getString("archive_v1", null)
                val merged = mergePixelSleepArchive(
                    previous?.let(PixelSleepArchiveCodec::decode).orEmpty(),
                    incoming,
                )
                val encoded = PixelSleepArchiveCodec.encode(merged)
                if (encoded != previous && merged.isNotEmpty()) {
                    check(prefs.edit().putString("archive_v1", encoded).commit()) { "Sleep archive commit failed" }
                }
                merged
            }
        }
}
