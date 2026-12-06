package com.bettermifitness.sync.health

import kotlinx.serialization.json.*

// Live pilot remains disabled in the shared build. These values are synthetic fixtures.
internal const val MI_LIVE_DAILY_MERGE_PILOT = false
internal const val MI_DAILY_MERGE_TEST_DAY = 1_893_772_800L
internal val miDailyMergeFixtureMinutes = listOf(130L, 390L, 105L, 405L)
internal enum class MiSleepDailyMergeResult { VERIFIED, NOT_APPLICABLE, BACKUP_EXISTS, CHANGED, UNCONFIRMED }

private val stageSummaries = setOf(
    "sleep_deep_duration", "sleep_light_duration", "sleep_rem_duration", "sleep_awake_duration"
)
private val ambiguousSpanFields = setOf("device_bedtime", "device_wake_up_time", "bed_timestamp",
    "out_bed_timestamp", "start_time", "end_time", "night_duration", "daytime_duration")

private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content
internal fun JsonObject.valueObject(): JsonObject? = when (val value = get("value")) {
    is JsonObject -> value
    is JsonPrimitive -> if (value.isString)
        runCatching { Json.parseToJsonElement(value.content) as? JsonObject }.getOrNull() else null
    else -> null
}

// The cloud may anchor an existing report at a non-midnight time within the query day.
private fun JsonObject.hasReportTime(day: Long): Boolean =
    number("time")?.let { it in day until day + 86_400 } == true

// A missing outer offset is legitimate for native CN reports. Preserve the omission.
// If Xiaomi does provide an offset, require the known CN value and preserve it as supplied.
private fun JsonObject.hasCompatibleReportZone(): Boolean =
    !containsKey("zone_offset") || number("zone_offset") == 28_800L

internal fun buildMiSleepDailyCandidate(
    plan: MiSleepPilotPlan,
    raw: List<JsonObject>,
    reports: List<JsonObject>,
): JsonObject? {
    val original = reports.singleOrNull() ?: return null
    if (original.string("deleted") == "true" || original.string("key") != "sleep" ||
        original.string("tag") != "daily_report" || !original.hasReportTime(plan.dayStartSeconds) ||
        !original.hasCompatibleReportZone()) return null
    val imported = raw.filter { it.string("sid") == PIXEL_IMPORT_SOURCE }.singleOrNull() ?: return null
    val expected = plan.raw.singleOrNull() ?: return null
    if (imported.string("deleted") == "true" ||
        listOf("key", "time", "zone_offset").any { imported[it] != expected[it] }) return null
    val uploadedDetail = imported.valueObject() ?: return null
    val currentDetail = expected.valueObject() ?: return null
    // Match the actual raw timeline, not just event boundaries or older summary values.
    if (listOf("bedtime", "wake_up_time", "items").any { uploadedDetail[it] != currentDetail[it] }) return null

    fun JsonObject.segmentOrNull() =
        (get("segment_details") as? JsonArray)?.singleOrNull() as? JsonObject
    val originalValue = original.valueObject() ?: return null
    val originalSegment = originalValue.segmentOrNull() ?: return null
    val pixelValue = plan.daily.valueObject() ?: return null
    val pixelSegment = pixelValue.segmentOrNull() ?: return null
    if ((originalValue.keys + originalSegment.keys).any { it in ambiguousSpanFields } ||
        originalValue.keys.any { it in setOf("bedtime", "wake_up_time", "items", "duration") }) return null

    val originalStart = originalSegment.number("bedtime") ?: return null
    val originalEnd = originalSegment.number("wake_up_time") ?: return null
    val pixelStart = pixelSegment.number("bedtime") ?: return null
    val pixelEnd = pixelSegment.number("wake_up_time") ?: return null
    if (originalStart >= originalEnd || originalStart < pixelStart || originalEnd > pixelEnd) return null
    val segmentFields = stageSummaries + setOf("bedtime", "wake_up_time", "duration")
    val replaceSegment = pixelSegment.filterKeys { it in segmentFields }.toMutableMap()
    if ("items" in originalSegment) replaceSegment["items"] = currentDetail["items"] as? JsonArray ?: return null
    if ("awake_count" in originalSegment) replaceSegment["awake_count"] = currentDetail["awake_count"] ?: return null
    val newSegment = JsonObject(originalSegment + replaceSegment)
    val reportFields = stageSummaries + setOf("total_duration", "awake_count")
    val newValue = JsonObject(originalValue + pixelValue.filterKeys { it in reportFields } +
        ("segment_details" to JsonArray(listOf(newSegment))))
    val encoded = if (original["value"] is JsonPrimitive) JsonPrimitive(newValue.toString()) else newValue
    return JsonObject(original + ("value" to encoded))
}

/** Fixed labels only: no account identifiers, report JSON, timestamps, or audio. */
internal fun explainMiSleepDailyCandidate(
    plan: MiSleepPilotPlan, raw: List<JsonObject>, reports: List<JsonObject>,
): String {
    val report = reports.singleOrNull() ?: return "report_count=${reports.size}"
    val bridge = raw.filter { it.string("sid") == PIXEL_IMPORT_SOURCE }
    val imported = bridge.singleOrNull() ?: return "bridge_count=${bridge.size}"
    val expected = plan.raw.singleOrNull() ?: return "archive_sessions=${plan.raw.size}"
    val reportValue = report.valueObject() ?: return "report_value=unsupported"
    val segment = ((reportValue["segment_details"] as? JsonArray)?.singleOrNull() as? JsonObject)
        ?: return "phone_segments=unsupported"
    val detail = imported.valueObject() ?: return "bridge_value=unsupported"
    val local = expected.valueObject() ?: return "archive_value=unsupported"
    val findings = mutableListOf<String>()
    fun check(label: String, ok: Boolean) { if (!ok) findings += label }
    check("report_deleted", report.string("deleted") != "true")
    check("report_tag", report.string("tag") == "daily_report")
    check("report_day", report.hasReportTime(plan.dayStartSeconds))
    check("report_zone_" + when (report.number("zone_offset")) {
        null -> "missing"
        32L -> "quarters"
        0L -> "zero"
        else -> "other"
    }, report.hasCompatibleReportZone())
    check("bridge_deleted", imported.string("deleted") != "true")
    listOf("key", "time", "zone_offset").forEach { k ->
        if (imported[k] != expected[k]) findings += "bridge_row_$k"
    }
    listOf("bedtime", "wake_up_time").forEach { k ->
        check("bridge_window_$k", detail[k] == local[k])
    }
    if (detail["items"] != local["items"]) {
        val c = detail["items"] as? JsonArray
        val l = local["items"] as? JsonArray
        fun shape(rows: JsonArray?) = rows?.mapNotNull { it as? JsonObject }
            ?.map { item -> listOf("start_time", "end_time", "state").map { item.number(it) } }
        findings += if (c != null && l != null && shape(c) == shape(l)) "bridge_items_repr"
            else "bridge_items_content"
    }
    val knownFields = ambiguousSpanFields + setOf("bedtime", "wake_up_time", "duration", "items")
    val rootAliases = reportValue.keys.intersect(knownFields)
    val segmentAliases = segment.keys.intersect(ambiguousSpanFields)
    if (rootAliases.isNotEmpty()) findings += "report_fields:" + rootAliases.sorted().joinToString(",")
    if (segmentAliases.isNotEmpty()) findings += "segment_fields:" + segmentAliases.sorted().joinToString(",")
    val preview = buildMiSleepReportPreview(plan, raw, reports)
    val phone = preview.originalWindows.singleOrNull()
    val pixel = preview.candidates.singleOrNull()?.window
    check("partial_containment", phone != null && pixel != null && phone.start >= pixel.start && phone.end <= pixel.end)
    if (phone != null && pixel != null) {
        val m = listOf(phone.start, phone.end, pixel.start, pixel.end).map { (it - MI_DAILY_MERGE_TEST_DAY) / 60 }
        check("test_window_changed", m == miDailyMergeFixtureMinutes)
    }
    check("candidate_blocked", buildMiSleepDailyCandidate(plan, raw, reports) != null)
    return findings.joinToString(" · ").ifBlank { "eligible" }
}
