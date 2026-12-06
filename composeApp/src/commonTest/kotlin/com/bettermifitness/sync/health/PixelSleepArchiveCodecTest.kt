package com.bettermifitness.sync.health

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class PixelSleepArchiveCodecTest {
    private val night = PixelSleepSession(
        sourcePackage = "com.fitbit.FitbitMobile",
        startMs = 100,
        endMs = 300,
        startOffsetSeconds = null,
        endOffsetSeconds = 28_800,
        stages = listOf(PixelSleepStage(100, 200, 5), PixelSleepStage(200, 300, 6)),
        modifiedMs = 301,
        recordId = "night",
    )

    @Test
    fun roundTripPreservesAllSleepFields() {
        assertEquals(listOf(night), PixelSleepArchiveCodec.decode(PixelSleepArchiveCodec.encode(listOf(night))))
    }

    @Test
    fun preservesHistoryOutsideCurrentReadWindowAndPrefersRevision() {
        val second = night.copy(recordId = "new", startMs = 400, endMs = 600, stages = emptyList())
        assertEquals(listOf(second, night), mergePixelSleepArchive(listOf(night), listOf(second)))
        val revised = night.copy(endMs = 320, modifiedMs = 500)
        assertEquals(listOf(revised), mergePixelSleepArchive(listOf(night), listOf(night, revised)))
        assertEquals(listOf(night), mergePixelSleepArchive(listOf(night), emptyList()))
    }

    @Test
    fun doesNotSilentlyDiscardUnreadableArchives() {
        assertFails { PixelSleepArchiveCodec.decode("""{"version":2,"sessions":[]}""") }
        assertFails { PixelSleepArchiveCodec.decode("""{"version":1,"sessions":[{}]}""") }
    }
}
