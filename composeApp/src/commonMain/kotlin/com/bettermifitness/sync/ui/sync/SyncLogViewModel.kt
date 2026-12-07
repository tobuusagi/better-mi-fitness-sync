package com.bettermifitness.sync.ui.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.sync.SyncLogEntry
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** Sync log screen: observes the stored sync_log_json and parses it into entries. */
class SyncLogViewModel(
    private val syncPreferences: SyncPreferencesPort,
) : ViewModel() {
    private val json = Json { ignoreUnknownKeys = true }

    val entries: StateFlow<List<SyncLogEntry>> = syncPreferences.syncLogJson
        .map { raw ->
            if (raw.isNullOrBlank()) return@map emptyList()
            try {
                json.decodeFromString<List<SyncLogEntry>>(raw)
            } catch (e: Exception) {
                emptyList()
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** File copy of the sync log (default on). Persisted; survives app restart. */
    val fileLogEnabled: StateFlow<Boolean> = syncPreferences.syncLogFileEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setFileLogEnabled(enabled: Boolean) {
        viewModelScope.launch {
            try {
                syncPreferences.setSyncLogFileEnabled(enabled)
            } catch (e: Exception) {
                // The toggle just won't stick; the log screen is unaffected.
            }
        }
    }
}
