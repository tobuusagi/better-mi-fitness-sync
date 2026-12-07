package com.bettermifitness.sync.sync

import android.content.Context
import android.os.Environment
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android file copy of the sync log, for adb pull debugging.
 *
 * Primary: <external-files>/sync-log.txt, i.e.
 * /sdcard/Android/data/com.bettermifitness.sync.sleepbridge/files/sync-log.txt
 * (app-specific external storage, no permission needed, adb-pullable).
 * Fallback: /sdcard/Download/sleep-bridge-sync-log.txt.
 *
 * Append-only; once the file passes 1MB it is truncated to the newest
 * ~512KB (whole lines). A file failure never affects a sync run. The sink
 * honours the file-log toggle (default on); when off, nothing is written.
 */
internal class AndroidSyncLogFileSink(
    private val context: Context,
    private val syncPreferences: SyncPreferencesPort,
) : SyncLogFileSink {
    override suspend fun append(entry: SyncLogEntry) {
        try {
            val enabled = try {
                syncPreferences.syncLogFileEnabled.first()
            } catch (e: Exception) {
                true
            }
            if (!enabled) return
            val text = formatSyncLogEntry(entry) + "\n---\n"
            withContext(Dispatchers.IO) {
                val file = resolveFile() ?: return@withContext
                appendKeepingTail(file, text)
            }
        } catch (e: Exception) {
            // Never break sync for a log write.
        }
    }

    private fun resolveFile(): File? {
        val primary = try {
            context.getExternalFilesDir(null)?.let { File(it, "sync-log.txt") }
        } catch (e: Exception) {
            null
        }
        if (primary != null) return primary
        return try {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(downloads, "sleep-bridge-sync-log.txt")
        } catch (e: Exception) {
            null
        }
    }

    private fun appendKeepingTail(file: File, text: String) {
        try {
            val maxBytes = 1024 * 1024L
            val keepBytes = 512 * 1024L
            if (file.exists() && file.length() > maxBytes) {
                val bytes = file.readBytes()
                val start = (bytes.size - keepBytes).coerceAtLeast(0).toInt()
                var cut = start
                while (cut < bytes.size && bytes[cut] != '\n'.code.toByte()) cut++
                if (cut < bytes.size) cut++
                val tail = if (cut < bytes.size) bytes.copyOfRange(cut, bytes.size) else ByteArray(0)
                file.writeBytes(tail)
            }
            file.parentFile?.mkdirs()
            file.appendText(text, Charsets.UTF_8)
        } catch (e: Exception) {
            // Never break sync for a log write.
        }
    }
}
