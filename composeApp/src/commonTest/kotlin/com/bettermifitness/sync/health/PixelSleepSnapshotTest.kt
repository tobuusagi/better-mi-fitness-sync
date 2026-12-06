package com.bettermifitness.sync.health

import kotlin.test.Test
import kotlin.test.assertEquals

class PixelSleepSnapshotTest {
    private val original = PixelSleepSession(
        sourcePackage = "com.fitbit.FitbitMobile",
        startMs = 1_000,
        endMs = 9_000,
        startOffsetSeconds = 28_800,
        endOffsetSeconds = 32_400,
        stages = listOf(PixelSleepStage(2_000, 4_000, 5), PixelSleepStage(5_000, 8_000, 6)),
        modifiedMs = 9_100,
    )

    @Test
    fun retainsExactSourceTimesStagesAndOffsetsAndRejectsOtherWriters() {
        assertEquals(
            listOf(original),
            preparePixelSleepPreview(
                listOf(
                    original.copy(sourcePackage = "com.xiaomi.wearable"),
                    original.copy(sourcePackage = "com.bettermifitness.sync"),
                    original.copy(endMs = original.startMs),
                    original,
                ),
            ),
        )
    }

    @Test
    fun deduplicatesIdenticalIntervalsWithLatestRevisionWithoutMergingNaps() {
        val revised = original.copy(modifiedMs = 9_800, stages = emptyList())
        val nap = original.copy(startMs = 10_000, endMs = 20_000)
        assertEquals(listOf(nap, revised), preparePixelSleepPreview(listOf(original, nap, revised)))
    }

    @Test
    fun prefersCompleteStageDataWhenRevisionTimesAreEqual() {
        assertEquals(listOf(original), preparePixelSleepPreview(listOf(original.copy(stages = emptyList()), original)))
    }
}
