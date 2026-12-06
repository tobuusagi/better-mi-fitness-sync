package com.bettermifitness.sync.health

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant

/** Reads only Fitbit/Google Health records, never Xiaomi records previously imported by this app. */
internal suspend fun readPixelSleepHistory(
    client: HealthConnectClient,
    now: Instant = Instant.now(),
): List<PixelSleepSession> {
    val sessions = mutableListOf<PixelSleepSession>()
    val seenTokens = mutableSetOf<String>()
    var token: String? = null
    do {
        val response = client.readRecords(
            ReadRecordsRequest(
                SleepSessionRecord::class,
                timeRangeFilter = TimeRangeFilter.between(Instant.EPOCH, now),
                dataOriginFilter = setOf(DataOrigin(FITBIT_SOURCE_PACKAGE)),
                pageToken = token,
            ),
        )
        sessions += response.records.map { record ->
            PixelSleepSession(
                sourcePackage = record.metadata.dataOrigin.packageName,
                startMs = record.startTime.toEpochMilli(),
                endMs = record.endTime.toEpochMilli(),
                startOffsetSeconds = record.startZoneOffset?.totalSeconds,
                endOffsetSeconds = record.endZoneOffset?.totalSeconds,
                stages = record.stages.map {
                    PixelSleepStage(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), it.stage)
                },
                modifiedMs = record.metadata.lastModifiedTime.toEpochMilli(),
                recordId = record.metadata.id,
            )
        }
        token = response.pageToken?.takeIf { it.isNotEmpty() }
        check(token == null || seenTokens.add(token)) { "Repeated Health Connect page token" }
    } while (token != null)
    return preparePixelSleepPreview(sessions)
}
