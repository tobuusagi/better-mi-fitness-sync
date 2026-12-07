package com.bettermifitness.sync.health

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiSleepPilotTest {
    private val day = miSleepCnDayStart(1_794_470_400)
    private val start = (day - 3_600) * 1_000
    private val half = (day + 3_600) * 1_000
    private val end = (day + 7_200) * 1_000
    private val session = PixelSleepSession(
        FITBIT_SOURCE_PACKAGE, start, end, 28_800, 28_800,
        listOf(PixelSleepStage(start, half, 4), PixelSleepStage(half, end, 5)), end,
    )
    private val plan = assertNotNull(planMiSleepPilot(day, listOf(session)))

    @Test fun calendarDateMapsToSameChinaWakeDayAcrossMidnight() {
        val midnightUtc = 1_798_761_600_000L // 2027-01-01 00:00 UTC
        val midnightChina = midnightUtc / 1_000 - 28_800
        assertEquals(midnightChina, pickerMillisToSleepDay(midnightUtc))
        assertEquals(midnightUtc, sleepDayToPickerMillis(midnightChina))
        val firstNightWakeAfterMidnight = midnightChina + 5 * 3_600
        assertEquals(midnightUtc, sleepDayToPickerMillis(miSleepCnDayStart(firstNightWakeAfterMidnight)))
        val wakeBeforeMidnight = midnightChina - 1
        assertEquals(midnightUtc - 86_400_000L, sleepDayToPickerMillis(miSleepCnDayStart(wakeBeforeMidnight)))
    }

    @Test fun crossingMidnightKeepsSessionsAndMatchesDailyWakeDate() {
        val raw = Json.parseToJsonElement(plan.raw.single().getValue("value").jsonPrimitive.content).jsonObject
        val daily = Json.parseToJsonElement(plan.daily.getValue("value").jsonPrimitive.content).jsonObject
        assertEquals((end / 1_000).toString(), plan.raw.single().getValue("time").jsonPrimitive.content)
        assertEquals(day.toString(), plan.daily.getValue("time").jsonPrimitive.content)
        assertEquals("120", raw.getValue("sleep_light_duration").jsonPrimitive.content)
        assertEquals("28800", plan.raw.single().getValue("zone_offset").jsonPrimitive.content)
        assertEquals("32", raw.getValue("timezone").jsonPrimitive.content)
        val dailySegment = daily.getValue("segment_details").jsonArray.single().jsonObject
        assertEquals("32", dailySegment.getValue("timezone").jsonPrimitive.content)
        assertEquals((start / 1_000).toString(), dailySegment.getValue("bedtime").jsonPrimitive.content)
        assertEquals("60", daily.getValue("sleep_deep_duration").jsonPrimitive.content)
        assertEquals("60", raw.getValue("sleep_deep_duration").jsonPrimitive.content)
        assertEquals("120", daily.getValue("sleep_light_duration").jsonPrimitive.content)
        assertEquals(raw["sleep_deep_duration"], dailySegment["sleep_deep_duration"])
        assertEquals(raw["sleep_light_duration"], dailySegment["sleep_light_duration"])
        assertEquals(listOf("3", "2"), raw.getValue("items").jsonArray.map { it.jsonObject.getValue("state").jsonPrimitive.content })
        assertEquals(listOf("sleep"), (plan.payload("test", true)["data_list"] as List<*>).map { (it as JsonObject).getValue("key").jsonPrimitive.content })
    }

    @Test fun rejectsUnknownGapsOverlapsAndExplicitNonCnOffsets() {
        assertNull(planMiSleepPilot(day, listOf(session.copy(endOffsetSeconds = -18_000))))
        assertNull(planMiSleepPilot(day, listOf(session.copy(stages = session.stages.dropLast(1)))))
        assertNull(planMiSleepPilot(day, listOf(session.copy(stages = listOf(PixelSleepStage(start, end, 0))))))
        assertNull(planMiSleepPilot(day, listOf(session.copy(stages = listOf(PixelSleepStage(start, half, 4), PixelSleepStage(half + 1000, end, 5))))))
        assertNull(planMiSleepPilot(day, listOf(session, session.copy(startMs = start + 1000))))
    }

    @Test fun reportsDuplicatesAndPartialRowsAsConflict() {
        assertEquals(MiSleepCloudDay.EXACT, classifyMiSleepPilot(plan, plan.raw, listOf(plan.daily)))
        assertEquals(MiSleepCloudDay.OTHER, classifyMiSleepPilot(plan, plan.raw + plan.raw, listOf(plan.daily)))
        assertEquals(MiSleepCloudDay.OTHER, classifyMiSleepPilot(plan, plan.raw, emptyList()))
    }

    @Test fun mockRoundTripPushesRawAndDailyExactlyOnce() = runBlocking {
        val server = FakeServer()
        val ledger = MemoryLedger()
        assertEquals(MiSleepPilotResult.VERIFIED, runMiSleepPilot(plan, server.protocol, ledger))
        assertEquals(MiSleepPilotResult.ALREADY_PRESENT, runMiSleepPilot(plan, server.protocol, ledger))
        assertEquals(listOf("up_fitness_data", "up_aggregated_fitness_data"), server.writes)
    }

    @Test fun droppedReplyAndDelayedVisibilityDoNotResend() = runBlocking {
        val server = FakeServer().apply { dropWrite = true }
        val ledger = MemoryLedger()
        assertFailsWith<IllegalStateException> { runMiSleepPilot(plan, server.protocol, ledger) }
        assertEquals(MiSleepPilotResult.UNCONFIRMED, runMiSleepPilot(plan, server.protocol, ledger))
        assertEquals(listOf("up_fitness_data"), server.writes)
    }

    @Test fun failedPreflightAndInvalidPaginationDoNotWrite() = runBlocking {
        val server = FakeServer().apply { incomplete = true }
        val ledger = MemoryLedger()
        assertFailsWith<IllegalStateException> { runMiSleepPilot(plan, server.protocol, ledger) }
        assertTrue(server.writes.isEmpty())
        assertTrue(ledger.days.isEmpty())
    }

    @Test fun partialUploadDoesNotRewriteItsRawRows() = runBlocking {
        val server = FakeServer().apply { dropDaily = true }
        val ledger = MemoryLedger()
        assertFailsWith<IllegalStateException> { runMiSleepPilot(plan, server.protocol, ledger) }
        assertEquals(MiSleepPilotResult.UNCONFIRMED, runMiSleepPilot(plan, server.protocol, ledger))
        assertEquals(listOf("up_fitness_data", "up_aggregated_fitness_data"), server.writes)
    }

    @Test fun missingOffsetsUseCnWakeDateWithoutChangingStageTimes() {
        val noOffset = session.copy(startOffsetSeconds = null, endOffsetSeconds = null)
        assertEquals(plan, planMiSleepPilot(day, listOf(noOffset)))
    }

    @Test fun appendAddsOnlyOwnSourceAndLeavesDailyAndPhoneRows() = runBlocking {
        val phone = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive("phone")))
        val originalReport = JsonObject(plan.daily + ("owner" to JsonPrimitive("phone")))
        val server = FakeServer().apply { raw += phone; daily += originalReport }
        val ledger = MemoryLedger()
        assertEquals(MiSleepAppendResult.VERIFIED, server.protocol.appendKeepingDaily(plan, ledger))
        assertEquals(MiSleepAppendResult.ALREADY_PRESENT, server.protocol.appendKeepingDaily(plan, ledger))
        assertEquals(listOf("up_fitness_data"), server.writes)
        assertEquals(listOf(originalReport), server.daily)
        assertEquals(phone, server.raw.first())
        assertEquals(PIXEL_IMPORT_SOURCE, server.raw.last().getValue("sid").jsonPrimitive.content)
    }

    @Test fun appendClearsStaleReservationWhenCloudHasNoOwnRows() = runBlocking {
        val phone = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive("phone")))
        val originalReport = JsonObject(plan.daily + ("owner" to JsonPrimitive("phone")))
        val server = FakeServer().apply { raw += phone; daily += originalReport }
        val ledger = MemoryLedger()
        // A previous write reserved the day, but its rows never landed (or
        // were deleted from the cloud), so the cloud holds no own rows.
        // The stale reservation must not block the re-append.
        assertTrue(ledger.reserve(plan.dayStartSeconds))
        assertEquals(MiSleepAppendResult.VERIFIED, server.protocol.appendKeepingDaily(plan, ledger))
        assertEquals(listOf("up_fitness_data"), server.writes)
    }

    @Test fun appendWithLegacySameEndDoesNotSend() = runBlocking {
        val legacy = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive("default")))
        val server = FakeServer().apply { raw += legacy; daily += plan.daily }
        assertEquals(MiSleepAppendResult.CONFLICT, server.protocol.appendKeepingDaily(plan, MemoryLedger()))
        assertTrue(server.writes.isEmpty())
    }

    @Test fun pilotRowsStampImportSource() {
        assertEquals("957829883", plan.raw.single().getValue("sid").jsonPrimitive.content)
        assertEquals("957829883", plan.daily.getValue("sid").jsonPrimitive.content)
        assertEquals(PIXEL_IMPORT_SOURCE, plan.raw.single().getValue("sid").jsonPrimitive.content)
        assertEquals(PIXEL_IMPORT_SOURCE, plan.daily.getValue("sid").jsonPrimitive.content)
    }

    @Test fun postRowsAndDayReadsRoundTrip() = runBlocking {
        val server = FakeServer().apply { raw += plan.raw; daily += plan.daily }
        assertEquals(listOf(plan.raw.single()), server.protocol.readSleepRows(plan))
        assertEquals(listOf(plan.daily), server.protocol.readDailyRows(plan))
        val tombstone = JsonObject(plan.raw.single() + ("deleted" to JsonPrimitive(true)))
        server.protocol.postRows(listOf(tombstone), aggregate = false)
        assertEquals(listOf("up_fitness_data"), server.writes)
        assertEquals(listOf(plan.raw.single(), tombstone), server.raw)
        server.protocol.postRows(listOf(plan.daily), aggregate = true)
        assertEquals(listOf("up_fitness_data", "up_aggregated_fitness_data"), server.writes)
        assertEquals(2, server.daily.size)
    }

    @Test fun lightAndDeepStagesMapToCorrectMiStates() {
        // HC stage codes (Android API): LIGHT=4, DEEP=5, REM=6, AWAKE=1.
        // Mi segment states: DEEP=2, LIGHT=3, REM=4, AWAKE=5.
        // Unequal lengths so the totals distinguish deep from light too.
        val mixed = PixelSleepSession(
            FITBIT_SOURCE_PACKAGE, start, end, 28_800, 28_800,
            listOf(
                PixelSleepStage(start, start + 1_800_000, 4),
                PixelSleepStage(start + 1_800_000, start + 9_000_000, 5),
                PixelSleepStage(start + 9_000_000, start + 10_200_000, 6),
                PixelSleepStage(start + 10_200_000, end, 1),
            ), end,
        )
        val mixedPlan = assertNotNull(planMiSleepPilot(day, listOf(mixed)))
        val rawValue = Json.parseToJsonElement(
            mixedPlan.raw.single().getValue("value").jsonPrimitive.content,
        ).jsonObject
        assertEquals(
            listOf(3, 2, 4, 5),
            rawValue.getValue("items").jsonArray.map { it.jsonObject.getValue("state").jsonPrimitive.int },
        )
        assertEquals(120L, rawValue.getValue("sleep_deep_duration").jsonPrimitive.long)
        assertEquals(30L, rawValue.getValue("sleep_light_duration").jsonPrimitive.long)
        assertEquals(20L, rawValue.getValue("sleep_rem_duration").jsonPrimitive.long)
        assertEquals(10L, rawValue.getValue("sleep_awake_duration").jsonPrimitive.long)
        val dailyValue = Json.parseToJsonElement(
            mixedPlan.daily.getValue("value").jsonPrimitive.content,
        ).jsonObject
        assertEquals(120L, dailyValue.getValue("sleep_deep_duration").jsonPrimitive.long)
        assertEquals(30L, dailyValue.getValue("sleep_light_duration").jsonPrimitive.long)
        assertEquals(20L, dailyValue.getValue("sleep_rem_duration").jsonPrimitive.long)
        assertEquals(10L, dailyValue.getValue("sleep_awake_duration").jsonPrimitive.long)
    }

    @Test fun isWatchSidMatchesNumericWatchPrefixesOnly() {
        assertTrue(isWatchSid("900613507"))
        assertTrue(isWatchSid("957829883"))
        assertTrue(isWatchSid("900000000"))
        assertTrue(!isWatchSid("hlth.gen_108799103870997"))
        assertTrue(!isWatchSid("google_health_pixel_import"))
        assertTrue(!isWatchSid("default"))
        assertTrue(!isWatchSid(null))
        assertTrue(!isWatchSid(""))
    }

    @Test fun landedByFingerprintIgnoresSidAndDaily() = runBlocking {
        val otherSid = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive("phone")))
        val server = FakeServer().apply {
            raw += otherSid
            daily += JsonObject(plan.daily + ("value" to JsonPrimitive("{}")))
        }
        val detail = server.protocol.inspectPilotLanded(plan)
        assertTrue(detail.landed)
        assertEquals(1, detail.fingerprintMatches)
        assertEquals(1, detail.fingerprintTotal)
        assertTrue(!detail.dailyMatches)
    }

    @Test fun landedByImportSourceRowEvenWithoutFingerprintMatch() = runBlocking {
        val importSourceOther = JsonObject(
            plan.raw.single() + mapOf("sid" to JsonPrimitive("957829883"), "time" to JsonPrimitive(day + 3_600)),
        )
        val server = FakeServer().apply { raw += importSourceOther }
        val detail = server.protocol.inspectPilotLanded(plan)
        assertTrue(detail.landed)
        assertEquals(0, detail.fingerprintMatches)
    }

    @Test fun landedByLegacyDefaultRowEvenWithoutFingerprintMatch() = runBlocking {
        val legacyOther = JsonObject(
            plan.raw.single() + mapOf("sid" to JsonPrimitive("default"), "time" to JsonPrimitive(day + 3_600)),
        )
        val server = FakeServer().apply { raw += legacyOther }
        val detail = server.protocol.inspectPilotLanded(plan)
        assertTrue(detail.landed)
        assertEquals(0, detail.fingerprintMatches)
    }

    @Test fun realWatchRowIsSkippedNotLanded() = runBlocking {
        val watch = JsonObject(
            plan.raw.single() + mapOf("sid" to JsonPrimitive("900613507"), "time" to JsonPrimitive(day + 3_600)),
        )
        val server = FakeServer().apply { raw += watch }
        val detail = server.protocol.inspectPilotLanded(plan)
        assertTrue(detail.hasWatchRows)
        assertEquals(listOf("900613507"), detail.watchSids)
        assertTrue(!detail.landed)
        assertEquals(0, detail.fingerprintMatches)
    }

    @Test fun vitalRowUsesHeartRateKeyAndImportSource() {
        val row = com.bettermifitness.sync.sync.miVitalRow(1_700_000_000L, 62)
        assertEquals("heart_rate", row.getValue("key").jsonPrimitive.content)
        assertEquals("1700000000", row.getValue("time").jsonPrimitive.content)
        assertEquals("957829883", row.getValue("sid").jsonPrimitive.content)
        assertEquals("28800", row.getValue("zone_offset").jsonPrimitive.content)
        val value = Json.parseToJsonElement(row.getValue("value").jsonPrimitive.content).jsonObject
        assertEquals("1700000000", value.getValue("time").jsonPrimitive.content)
        assertEquals("62", value.getValue("bpm").jsonPrimitive.content)
        assertEquals("32", value.getValue("timezone").jsonPrimitive.content)
    }

    @Test fun appendDoesNotSendIfANoExistingReportAndDoesNotResendOnUncertainReply() = runBlocking {
        val server = FakeServer()
        val ledger = MemoryLedger()
        assertEquals(MiSleepAppendResult.NO_EXISTING_REPORT, server.protocol.appendKeepingDaily(plan, ledger))
        assertTrue(server.writes.isEmpty())
        server.daily += plan.daily
        server.dropWrite = true
        assertFailsWith<IllegalStateException> { server.protocol.appendKeepingDaily(plan, ledger) }
        assertEquals(MiSleepAppendResult.UNCONFIRMED, server.protocol.appendKeepingDaily(plan, ledger))
        assertEquals(listOf("up_fitness_data"), server.writes)
    }

    @Test fun appendCannotVerifyIfCloudReplacesTheDailyReport() = runBlocking {
        val server = FakeServer().apply { daily += plan.daily; mutateDailyOnRaw = true }
        assertEquals(MiSleepAppendResult.UNCONFIRMED, server.protocol.appendKeepingDaily(plan, MemoryLedger()))
        assertEquals(listOf("up_fitness_data"), server.writes)
    }

    private fun originalReport(vararg ranges: Pair<Long, Long>): JsonObject {
        val value = buildJsonObject {
            put("unmapped_original_metadata", "keep")
            putJsonArray("segment_details") {
                ranges.forEach { (start, end) ->
                    add(buildJsonObject {
                        put("bedtime", start)
                        put("wake_up_time", end)
                    })
                }
            }
        }
        return JsonObject(plan.daily + ("value" to JsonPrimitive(value.toString())))
    }

    @Test fun reportPreviewReadsOnlyAndKeepsSeparateIntervals() = runBlocking {
        val localEnd = end / 1_000
        val server = FakeServer().apply { daily += originalReport(localEnd to (localEnd + 3_600)) }
        val before = server.daily.toList()
        val preview = server.protocol.previewDailyMerge(plan)
        assertEquals(MiSleepReportState.READY, preview.state)
        assertEquals(MiSleepPreviewMatch.DISJOINT, preview.candidates.single().match)
        assertEquals(3_600L, preview.originalCoverageSeconds)
        assertEquals(14_400L, preview.projectedCoverageSeconds)
        assertEquals(before, server.daily)
        assertEquals(emptyList(), server.writes)
    }

    @Test fun reportPreviewNeverCountsAnOverlappingPeriodTwice() {
        val localStart = start / 1_000
        val original = originalReport(localStart to localStart + 2_700, localStart + 1_800 to localStart + 3_600)
        val preview = buildMiSleepReportPreview(plan, emptyList(), listOf(original))
        assertEquals(MiSleepPreviewMatch.OVERLAPS, preview.candidates.single().match)
        assertEquals(3_600L, preview.candidates.single().overlappingSeconds)
        assertEquals(3_600L, preview.originalCoverageSeconds)
        assertEquals(preview.originalWindows, preview.projectedWindows)
    }

    @Test fun containingPixelWindowWithExistingRawDoesNotReplacePhoneReport() = runBlocking {
        // Synthetic timings: one broader Pixel session contains the entire phone session.
        val phone = originalReport((start / 1_000 + 25 * 60) to (end / 1_000 - 15 * 60))
        val value = Json.parseToJsonElement(phone.getValue("value").jsonPrimitive.content).jsonObject
        // Stand-in for an opaque field, not a claim that Xiaomi stores recordings here.
        val phoneWithOpaqueData = JsonObject(phone + ("value" to JsonPrimitive(
            JsonObject(value + ("opaque" to buildJsonObject { put("ref", "keep-unchanged") })).toString()
        )))
        val cloudPixel = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive(PIXEL_IMPORT_SOURCE)))
        val server = FakeServer().apply {
            raw += cloudPixel
            daily += phoneWithOpaqueData
        }
        val preview = server.protocol.previewDailyMerge(plan)
        assertEquals(1, preview.bridgeCloudCount)
        val candidate = preview.candidates.single()
        assertEquals(MiSleepPreviewMatch.OVERLAPS, candidate.match)
        assertTrue(candidate.alreadyInCloud)
        assertEquals(140 * 60L, candidate.overlappingSeconds)
        assertEquals(40 * 60L, candidate.window.seconds - candidate.overlappingSeconds)
        assertEquals(preview.originalWindows, preview.projectedWindows)
        assertEquals(MiSleepPilotResult.CONFLICT, runMiSleepPilot(plan, server.protocol, MemoryLedger()))
        assertEquals(listOf(phoneWithOpaqueData), server.daily)
        assertEquals(listOf(cloudPixel), server.raw)
        assertTrue(server.writes.isEmpty())
    }

    @Test fun reportPreviewMarksMatchingWindowAndAlreadyAppendedSourceSeparately() {
        val cloud = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive(PIXEL_IMPORT_SOURCE)))
        val preview = buildMiSleepReportPreview(plan, listOf(cloud), listOf(plan.daily))
        assertEquals(1, preview.bridgeCloudCount)
        assertEquals(MiSleepPreviewMatch.SAME_WINDOW, preview.candidates.single().match)
        assertTrue(preview.candidates.single().alreadyInCloud)
        assertEquals(preview.originalWindows, preview.projectedWindows)
    }

    @Test fun reportPreviewDoesNotGuessWhenNoUniqueParseableReportExists() {
        assertEquals(MiSleepReportState.MISSING_REPORT, buildMiSleepReportPreview(plan, emptyList(), emptyList()).state)
        assertEquals(MiSleepReportState.MULTIPLE_REPORTS, buildMiSleepReportPreview(plan, emptyList(), listOf(plan.daily, plan.daily)).state)
        val unknown = JsonObject(plan.daily + ("value" to JsonPrimitive("{}")))
        assertEquals(MiSleepReportState.UNSUPPORTED, buildMiSleepReportPreview(plan, emptyList(), listOf(unknown)).state)
        val malformed = originalReport((start / 1_000) to (end / 1_000), 99L to 101L)
        val preview = buildMiSleepReportPreview(plan, emptyList(), listOf(malformed))
        assertEquals(MiSleepReportState.UNSUPPORTED, preview.state)
        assertTrue(preview.projectedWindows.isEmpty())
    }

    private class MemoryLedger : MiSleepPilotLedger {
        val days = mutableSetOf<Long>()
        override suspend fun reserve(dayStartSeconds: Long) = days.add(dayStartSeconds)
        override suspend fun wasReserved(dayStartSeconds: Long) = dayStartSeconds in days
        override suspend fun clearReservation(dayStartSeconds: Long) {
            days.remove(dayStartSeconds)
        }
    }

    private class FakeServer {
        val writes = mutableListOf<String>()
        var dropWrite = false
        var dropDaily = false
        var incomplete = false
        var mutateDailyOnRaw = false
        val raw = mutableListOf<JsonObject>()
        val daily = mutableListOf<JsonObject>()
        val protocol = MiSleepPilotProtocol("test-phone") { request ->
            val route = request.path.substringAfterLast('/')
            if (route.startsWith("up_")) {
                assertEquals(MiSleepRequest.Method.POST, request.method)
                writes += route
                check(!dropWrite && !(dropDaily && route == "up_aggregated_fitness_data")) { "Simulated lost response" }
                val target = if (route == "up_fitness_data") raw else daily
                target += (request.payload.getValue("data_list") as List<*>).map { it as JsonObject }
                if (mutateDailyOnRaw && route == "up_fitness_data") daily.clear()
                buildJsonObject { put("code", 0) }
            } else {
                val isDaily = route == "get_aggregated_fitness_data_by_time"
                assertEquals(if (isDaily) MiSleepRequest.Method.GET else MiSleepRequest.Method.POST, request.method)
                buildJsonObject {
                    put("code", 0)
                    put("result", buildJsonObject {
                        putJsonArray("data_list") { (if (isDaily) daily else raw).forEach { add(it) } }
                        if (!incomplete) put("has_more", false)
                    })
                }
            }
        }
    }
}
