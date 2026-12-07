package com.bettermifitness.sync.health

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.bettermifitness.sync.sync.HeartRateSample
import java.time.Instant

/**
 * Read Pixel (Fitbit) heart-rate samples from Health Connect for one sleep window.
 * Heart rate only. HRV, SpO2 and skin temperature are deliberately NOT read here
 * (fei 2026-12-06: keep only the heart-rate write-back).
 */
internal suspend fun readPixelHeartRate(
    client: HealthConnectClient,
    startMs: Long,
    endMs: Long,
): List<HeartRateSample> {
    val samples = mutableListOf<HeartRateSample>()
    var token: String? = null
    do {
        val response = client.readRecords(
            ReadRecordsRequest(
                HeartRateRecord::class,
                timeRangeFilter = TimeRangeFilter.between(
                    Instant.ofEpochMilli(startMs),
                    Instant.ofEpochMilli(endMs),
                ),
                dataOriginFilter = setOf(DataOrigin(FITBIT_SOURCE_PACKAGE)),
                pageToken = token,
            ),
        )
        for (record in response.records) {
            for (sample in record.samples) {
                val bpm = sample.beatsPerMinute.toInt()
                if (bpm in 20..250) {
                    samples += HeartRateSample(
                        timeSeconds = sample.time.toEpochMilli() / 1_000,
                        bpm = bpm,
                    )
                }
            }
        }
        token = response.pageToken
    } while (token != null)
    return samples
        .sortedBy { it.timeSeconds }
        .distinctBy { it.timeSeconds }
}
