package com.bettermifitness.sync.ui.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.sync.SyncLogEntry
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.Json

/** Sync log screen: observes the stored sync_log_json and parses it into entries. */
class SyncLogViewModel(
    syncPreferences: SyncPreferencesPort,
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
}
