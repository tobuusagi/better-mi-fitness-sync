package com.bettermifitness.sync.health

internal data class PixelSleepStage(
    val startMs: Long,
    val endMs: Long,
    val type: Int,
)

internal data class PixelSleepSession(
    val sourcePackage: String,
    val startMs: Long,
    val endMs: Long,
    val startOffsetSeconds: Int?,
    val endOffsetSeconds: Int?,
    val stages: List<PixelSleepStage>,
    val modifiedMs: Long,
    val recordId: String? = null,
)

internal const val FITBIT_SOURCE_PACKAGE = "com.fitbit.FitbitMobile"

/** Keep source stages and offsets unchanged. Filter before de-duplicating. */
internal fun preparePixelSleepPreview(records: List<PixelSleepSession>): List<PixelSleepSession> =
    records.asSequence()
        .filter { it.sourcePackage == FITBIT_SOURCE_PACKAGE && it.startMs < it.endMs }
        .sortedWith(
            compareByDescending<PixelSleepSession> { it.modifiedMs }
                .thenByDescending { it.stages.size },
        )
        .distinctBy { it.recordId?.takeIf(String::isNotBlank)?.let { id -> "id:$id" } ?: "time:${it.startMs}:${it.endMs}" }
        .distinctBy { it.startMs to it.endMs }
        .sortedByDescending { it.endMs }
        .toList()
