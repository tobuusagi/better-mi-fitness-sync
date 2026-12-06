package com.bettermifitness.sync.health

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

internal data class SleepPreviewWindow(val start: Long, val end: Long) {
    val seconds get() = end - start
}

internal enum class MiSleepReportState { READY, MISSING_REPORT, MULTIPLE_REPORTS, UNSUPPORTED }
internal enum class MiSleepPreviewMatch { DISJOINT, SAME_WINDOW, OVERLAPS }

internal data class MiSleepPreviewSession(
    val window: SleepPreviewWindow,
    val match: MiSleepPreviewMatch,
    val overlappingSeconds: Long,
    val alreadyInCloud: Boolean,
)

internal data class MiSleepReportPreview(
    val state: MiSleepReportState,
    val dailyReportCount: Int,
    val rawCloudCount: Int,
    val bridgeCloudCount: Int,
    val originalWindows: List<SleepPreviewWindow> = emptyList(),
    val candidates: List<MiSleepPreviewSession> = emptyList(),
) {
    // A projected timeline, not a replacement payload. Keep every original window.
    val projectedWindows: List<SleepPreviewWindow>
        get() = (originalWindows + candidates.filter { it.match == MiSleepPreviewMatch.DISJOINT }
            .map { it.window }).sortedBy { it.start }
    val originalCoverageSeconds get() = unionSeconds(originalWindows)
    val projectedCoverageSeconds get() = unionSeconds(projectedWindows)
}

private fun JsonElement?.innerValue(): JsonObject? = when (this) {
    is JsonObject -> this
    is JsonPrimitive -> if (isString) runCatching { Json.parseToJsonElement(content) as? JsonObject }.getOrNull() else null
    else -> null
}

private fun JsonObject.window(day: Long): SleepPreviewWindow? {
    val start = (get("bedtime") as? JsonPrimitive)?.longOrNull ?: return null
    val end = (get("wake_up_time") as? JsonPrimitive)?.longOrNull ?: return null
    // Expected Unix seconds and a window near the chosen wake day. Do not
    // reinterpret other formats or approximate unknown fields.
    return if (start >= day - 172_800 && end <= day + 86_400 && end > start) {
        SleepPreviewWindow(start, end)
    } else null
}

private fun active(row: JsonObject) = (row["deleted"] as? JsonPrimitive)?.content != "true"

internal fun buildMiSleepReportPreview(
    plan: MiSleepPilotPlan,
    raw: List<JsonObject>,
    daily: List<JsonObject>,
): MiSleepReportPreview {
    val bridgeRows = raw.filter { active(it) && (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE }
    val base = MiSleepReportPreview(MiSleepReportState.UNSUPPORTED, daily.size, raw.count(::active), bridgeRows.size)
    if (daily.isEmpty()) return base.copy(state = MiSleepReportState.MISSING_REPORT)
    if (daily.size != 1) return base.copy(state = MiSleepReportState.MULTIPLE_REPORTS)
    val report = daily.single()
    if (!active(report)) return base
    val day = plan.dayStartSeconds
    val segments = report["value"].innerValue()?.get("segment_details") as? JsonArray ?: return base
    if (segments.isEmpty()) return base
    val original = segments.map { (it as? JsonObject)?.window(day) ?: return base }.sortedBy { it.start }
    val local = plan.raw.map { it["value"].innerValue()?.window(day) ?: return base }.sortedBy { it.start }
    if (local.isEmpty() || local.zipWithNext().any { (a, b) -> a.end > b.start }) return base
    val savedBridgeWindows = bridgeRows.mapNotNull { it["value"].innerValue()?.window(day) }.toSet()
    val candidates = local.map { window ->
        val intersections = original.mapNotNull { old ->
            val start = maxOf(old.start, window.start)
            val end = minOf(old.end, window.end)
            if (start < end) SleepPreviewWindow(start, end) else null
        }
        val overlap = unionSeconds(intersections)
        val match = when {
            original.contains(window) -> MiSleepPreviewMatch.SAME_WINDOW
            overlap > 0 -> MiSleepPreviewMatch.OVERLAPS
            else -> MiSleepPreviewMatch.DISJOINT
        }
        MiSleepPreviewSession(window, match, overlap, window in savedBridgeWindows)
    }
    return base.copy(state = MiSleepReportState.READY, originalWindows = original, candidates = candidates)
}

private fun unionSeconds(windows: List<SleepPreviewWindow>): Long {
    var end = Long.MIN_VALUE
    var total = 0L
    for (window in windows.sortedBy { it.start }) {
        if (window.end > end) total += window.end - maxOf(end, window.start)
        end = maxOf(end, window.end)
    }
    return total
}
