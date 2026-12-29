package com.bettermifitness.sync.sync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SyncLogItem(
    val key: String,
    val direction: String,
    val status: String,
    val count: Int,
)

@Serializable
data class SyncLogWriteback(
    val windowDays: Int,
    val newCount: Int,
    val existingCount: Int,
    val skippedCount: Int,
    val hrCount: Int,
    // Default keeps log entries written before 1000131 decodable.
    val hrFailedCount: Int = 0,
    // Defaults keep log entries written before 1000135 decodable.
    val dayHrCount: Int = 0,
    val dayHrFailedCount: Int = 0,
    val dayHrDays: Int = 0,
    val remaining: Int,
    val skipDetails: List<String>,
    val detail: String,
    val autoConfirmed: Boolean,
    val skipReason: String?,
)

@Serializable
data class SyncLogEntry(
    val timestampIso: String,
    val trigger: String,
    val outcome: String,
    val normalItems: List<SyncLogItem>,
    val writeback: SyncLogWriteback?,
    val summary: String,
)

/** Convert a write-back run summary into its log form. */
fun SleepWritebackSummary.toLogWriteback(): SyncLogWriteback = SyncLogWriteback(
    windowDays = windowDays,
    newCount = newCount,
    existingCount = existingCount,
    skippedCount = skippedCount,
    hrCount = hrCount,
    hrFailedCount = hrFailedCount,
    dayHrCount = dayHrCount,
    dayHrFailedCount = dayHrFailedCount,
    dayHrDays = dayHrDays,
    remaining = remaining,
    skipDetails = skipDetails,
    detail = detail,
    autoConfirmed = autoConfirmed,
    skipReason = skipReason,
)

/** Platform sink for the file copy of the sync log (Android external storage). Absent on platforms without one. */
interface SyncLogFileSink {
    suspend fun append(entry: SyncLogEntry)
}

/**
 * Plain-text rendering of one log entry, same content as the log screen:
 * time, trigger, outcome, normal items, summary, skip details and the
 * per-night detail. Used for the file copy (adb pull).
 */
fun formatSyncLogEntry(entry: SyncLogEntry): String {
    val lines = mutableListOf<String>()
    lines += "[${entry.timestampIso}] ${entry.trigger} outcome=${entry.outcome}"
    if (entry.normalItems.isNotEmpty()) {
        lines += entry.normalItems.joinToString(" · ") { "${it.key} ${it.status} ${it.count}" }
    }
    if (entry.summary.isNotBlank()) lines += entry.summary
    val writeback = entry.writeback
    if (writeback != null) {
        if (writeback.skipDetails.isNotEmpty()) {
            lines += "跳过明细："
            lines += writeback.skipDetails
        }
        if (writeback.detail.isNotBlank()) {
            lines += "逐晚诊断："
            lines += writeback.detail
        }
    }
    return lines.joinToString("\n")
}

/**
 * Append-only sync log, newest first, last 30 entries, persisted in the same
 * DataStore as the other sync prefs (key sync_log_json). A log failure never
 * affects a sync run. When a [fileSink] is provided (Android), each entry is
 * also appended to the log file; the sink itself honours the file-log toggle.
 */
class SyncLogStore(
    private val dataStore: DataStore<Preferences>,
    private val fileSink: SyncLogFileSink? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun append(entry: SyncLogEntry) {
        try {
            val updated = (listOf(entry) + load()).take(30)
            dataStore.edit { it[SYNC_LOG_KEY] = json.encodeToString(updated) }
        } catch (e: Exception) {
            // Never break sync for a log write.
        }
        try {
            fileSink?.append(entry)
        } catch (e: Exception) {
            // Never break sync for a log write.
        }
    }

    suspend fun load(): List<SyncLogEntry> {
        return try {
            val raw = dataStore.data.first()[SYNC_LOG_KEY] ?: return emptyList()
            json.decodeFromString<List<SyncLogEntry>>(raw)
        } catch (e: Exception) {
            emptyList()
        }
    }

    val entriesFlow: Flow<List<SyncLogEntry>> = dataStore.data.map { prefs ->
        val raw = prefs[SYNC_LOG_KEY] ?: return@map emptyList()
        try {
            json.decodeFromString<List<SyncLogEntry>>(raw)
        } catch (e: Exception) {
            emptyList()
        }
    }

    companion object {
        val SYNC_LOG_KEY = stringPreferencesKey("sync_log_json")
    }
}
