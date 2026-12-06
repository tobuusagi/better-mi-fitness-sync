package com.bettermifitness.sync.health

import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class MiSleepDailyMergeExperimentTest {
    private val day = MI_DAILY_MERGE_TEST_DAY
    private val start = day + 105 * 60
    private val mid = start + 7_200
    private val end = day + 405 * 60
    private val plan = assertNotNull(planMiSleepPilot(day, listOf(
        PixelSleepSession(FITBIT_SOURCE_PACKAGE, start * 1_000, end * 1_000, 28_800, 28_800,
            listOf(PixelSleepStage(start * 1_000, mid * 1_000, 4),
                PixelSleepStage(mid * 1_000, end * 1_000, 5)), end * 1_000)
    )))

    private val phoneReportValue = buildJsonObject {
        put("total_duration", 260)
        put("sleep_score", 71)
        put("opaque_report_field", buildJsonObject { put("ref", "synthetic-report-ref") })
        putJsonArray("segment_details") {
            add(buildJsonObject {
                put("bedtime", start + 25 * 60)
                put("wake_up_time", end - 15 * 60)
                put("duration", 260)
                put("opaque_segment_field", buildJsonObject { put("ref", "synthetic-segment-ref") })
            })
        }
    }
    private val phoneReport = JsonObject(plan.daily + mapOf(
        "value" to JsonPrimitive(phoneReportValue.toString()),
        "opaque_row_field" to JsonPrimitive("keep"),
    ))
    private val rawValue = assertNotNull(plan.raw.single().valueObject())
    private val bridge = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive(PIXEL_IMPORT_SOURCE)))
    private val phoneRaw = buildJsonObject {
        put("sid", "phone_fixture"); put("value", buildJsonObject { put("opaque_raw_ref", "keep") })
    }

    @Test fun replacesOnlyDocumentedSleepFieldsAndNeverTouchesRaw() {
        val raw = listOf(bridge, phoneRaw)
        val before = raw.toString()
        val proposed = assertNotNull(buildMiSleepDailyCandidate(plan, raw, listOf(phoneReport)))
        val merged = assertNotNull(proposed.valueObject())
        val segment = merged.segment()
        assertEquals(start, segment.number("bedtime"))
        assertEquals(end, segment.number("wake_up_time"))
        assertEquals(300L, merged.number("total_duration"))
        assertEquals(120L, merged.number("sleep_deep_duration"))
        assertEquals(180L, merged.number("sleep_light_duration"))
        assertEquals(phoneReportValue["sleep_score"], merged["sleep_score"])
        assertEquals(phoneReportValue["opaque_report_field"], merged["opaque_report_field"])
        assertEquals(phoneReportValue.segment()["opaque_segment_field"], segment["opaque_segment_field"])
        assertEquals(phoneReport.filterKeys { it != "value" }, proposed.filterKeys { it != "value" })
        assertEquals(phoneReportValue, phoneReport.valueObject())
        assertEquals(before, raw.toString())
        assertEquals(2, rawValue["items"]?.jsonArray?.size)
        assertNull(segment["items"], "Don't add an unverified redundant timeline field")
    }

    @Test fun replacesTimelineWhenOriginalAlreadyCarriesIt() {
        val oldSegment = JsonObject(phoneReportValue.segment() + ("items" to JsonArray(emptyList())))
        val oldReport = JsonObject(phoneReportValue + ("segment_details" to JsonArray(listOf(oldSegment))))
        val row = JsonObject(phoneReport + ("value" to oldReport))
        val result = assertNotNull(buildMiSleepDailyCandidate(plan, listOf(bridge), listOf(row)))
        assertEquals(rawValue["items"], result.valueObject()?.segment()?.get("items"))
        assertIs<JsonObject>(result["value"], "Preserve wire value representation")
    }

    @Test fun v4SummaryErrorsDontOverrideV5TotalsOrBlockIdenticalRawTimeline() {
        val oldValue = JsonObject(rawValue + mapOf(
            "sleep_deep_duration" to JsonPrimitive(180), "sleep_light_duration" to JsonPrimitive(120)
        ))
        val legacyBridge = JsonObject(bridge + ("value" to JsonPrimitive(oldValue.toString())))
        val result = assertNotNull(buildMiSleepDailyCandidate(plan, listOf(legacyBridge), listOf(phoneReport)))
        assertEquals(120L, result.valueObject()?.number("sleep_deep_duration"))
        assertEquals(180L, result.valueObject()?.number("sleep_light_duration"))
    }

    @Test fun refusesAmbiguousProvenanceReportsAndUnsupportedTimeAliases() {
        assertNull(buildMiSleepDailyCandidate(plan, listOf(phoneRaw), listOf(phoneReport)))
        assertNull(buildMiSleepDailyCandidate(plan, listOf(bridge, bridge), listOf(phoneReport)))
        val alteredRaw = JsonObject(bridge + ("value" to JsonObject(rawValue + ("items" to JsonArray(emptyList())))))
        assertNull(buildMiSleepDailyCandidate(plan, listOf(alteredRaw), listOf(phoneReport)))
        val deleted = JsonObject(bridge + ("deleted" to JsonPrimitive(true)))
        assertNull(buildMiSleepDailyCandidate(plan, listOf(deleted), listOf(phoneReport)))
        assertNull(buildMiSleepDailyCandidate(plan, listOf(bridge), listOf(phoneReport, phoneReport)))
        val wrongDay = JsonObject(phoneReport + ("time" to JsonPrimitive(day - 86_400)))
        assertNull(buildMiSleepDailyCandidate(plan, listOf(bridge), listOf(wrongDay)))
        val ambiguousTime = JsonObject(phoneReportValue.segment() + ("device_bedtime" to JsonPrimitive(start + 25 * 60)))
        val ambiguous = JsonObject(phoneReport + ("value" to
            JsonObject(phoneReportValue + ("segment_details" to JsonArray(listOf(ambiguousTime))))))
        assertNull(buildMiSleepDailyCandidate(plan, listOf(bridge), listOf(ambiguous)))
        val outside = JsonObject(phoneReportValue.segment() + ("bedtime" to JsonPrimitive(start - 60)))
        val outsideReport = JsonObject(phoneReport + ("value" to
            JsonObject(phoneReportValue + ("segment_details" to JsonArray(listOf(outside))))))
        assertNull(buildMiSleepDailyCandidate(plan, listOf(bridge), listOf(outsideReport)))
    }

    @Test fun preservesNativeReportAnchorAndMissingZoneOnTheWire() = runBlocking {
        val anchor = day + 8 * 3600
        val nativeReport = JsonObject(phoneReport - "zone_offset" + ("time" to JsonPrimitive(anchor)))
        assertEquals("eligible", explainMiSleepDailyCandidate(plan, listOf(bridge), listOf(nativeReport)))
        var current = nativeReport
        var writes = 0
        val protocol = MiSleepPilotProtocol("test-phone") { request ->
            when (request.path.substringAfterLast('/')) {
                "get_aggregated_fitness_data_by_time" -> reply(listOf(current))
                "get_fitness_data_by_time" -> reply(listOf(bridge))
                "up_aggregated_fitness_data" -> {
                    writes++
                    current = (request.payload.getValue("data_list") as List<*>).single() as JsonObject
                    assertEquals(anchor, current.number("time"))
                    assertFalse(current.containsKey("zone_offset"))
                    buildJsonObject { put("code", 0) }
                }
                else -> error("Unexpected raw write")
            }
        }
        assertEquals(MiSleepDailyMergeResult.VERIFIED,
            protocol.replaceDailyForTest(plan, { original, _ -> assertEquals(nativeReport, original); true }, {}))
        assertEquals(1, writes)
        assertEquals(300L, current.valueObject()?.number("total_duration"))
    }

    @Test fun onlyDailyPostAfterVerifiedBackupAndReadback() = runBlocking {
        var report = phoneReport
        var backupSaved = false
        val writes = mutableListOf<MiSleepRequest>()
        val protocol = MiSleepPilotProtocol("test-phone") { request ->
            when (request.path.substringAfterLast('/')) {
                "get_aggregated_fitness_data_by_time" -> reply(listOf(report))
                "get_fitness_data_by_time" -> reply(listOf(phoneRawForRead(), bridge))
                "up_aggregated_fitness_data" -> {
                    assertTrue(backupSaved)
                    writes += request
                    report = (request.payload.getValue("data_list") as List<*>).single() as JsonObject
                    assertNull(report["opaque_row_field"])
                    buildJsonObject { put("code", 0) }
                }
                else -> error("Unexpected raw write")
            }
        }
        val result = protocol.replaceDailyForTest(plan, saveOnce = { original, _ ->
            assertEquals(phoneReport, original)
            backupSaved = true
            true
        }, assertSameAccount = {})
        assertEquals(MiSleepDailyMergeResult.VERIFIED, result)
        assertEquals(1, writes.size)
        assertEquals(300L, report.valueObject()?.number("total_duration"))
        assertEquals(phoneReportValue["opaque_report_field"], report.valueObject()?.get("opaque_report_field"))
    }

    @Test fun outOfScopeReservedAndChangedReportsNeverWrite() = runBlocking {
        var dailyReads = 0
        val protocol = MiSleepPilotProtocol("test-phone") { request ->
            when (request.path.substringAfterLast('/')) {
                "get_aggregated_fitness_data_by_time" -> {
                    dailyReads++
                    reply(listOf(if (dailyReads < 3) phoneReport else JsonObject(
                        phoneReport + ("opaque_row_field" to JsonPrimitive("changed"))
                    )))
                }
                "get_fitness_data_by_time" -> reply(listOf(phoneRawForRead(), bridge))
                else -> error("No write permitted")
            }
        }
        assertEquals(MiSleepDailyMergeResult.NOT_APPLICABLE,
            protocol.replaceDailyForTest(plan.copy(dayStartSeconds = day + 86_400), { _, _ -> error("No backup") }, {}))
        assertEquals(0, dailyReads)
        assertEquals(MiSleepDailyMergeResult.BACKUP_EXISTS,
            protocol.replaceDailyForTest(plan, { _, _ -> false }, {}))
        assertEquals(MiSleepDailyMergeResult.CHANGED,
            protocol.replaceDailyForTest(plan, { _, _ -> true }, {}))
    }

    @Test fun diagnosticsGiveSpecificSafeLabelsWithoutReportContent() {
        assertEquals("eligible", explainMiSleepDailyCandidate(plan, listOf(bridge), listOf(phoneReport)))
        val withUnknownZone = JsonObject(phoneReport + ("zone_offset" to JsonPrimitive(0)))
        val message = explainMiSleepDailyCandidate(plan, listOf(bridge), listOf(withUnknownZone))
        assertTrue("report_zone_zero" in message)
        assertTrue("candidate_blocked" in message)
        assertFalse("synthetic-report-ref" in message)
    }

    private fun phoneRawForRead() =
        JsonObject(phoneRaw + mapOf("key" to JsonPrimitive("sleep"), "time" to JsonPrimitive(end - 15 * 60)))

    private fun reply(rows: List<JsonObject>) = buildJsonObject {
        put("code", 0)
        put("result", buildJsonObject {
            put("data_list", JsonArray(rows))
            put("has_more", false)
        })
    }

    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.segment() = getValue("segment_details").jsonArray.single().jsonObject
}
