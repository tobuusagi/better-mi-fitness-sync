package com.bettermifitness.sync.health

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Request description separated from transport for verification against mock responses. */
internal data class MiSleepRequest(
    val method: Method,
    val path: String,
    val payload: Map<String, Any>,
) {
    enum class Method { GET, POST }
}

internal class MiSleepPilotProtocol(
    private val phoneId: String,
    private val execute: suspend (MiSleepRequest) -> JsonElement,
) : MiSleepPilotCloud {
    override suspend fun inspect(plan: MiSleepPilotPlan): MiSleepCloudDay =
        classifyMiSleepPilot(plan, read(plan, false), read(plan, true))

    /** Read both cloud shapes for a single day. This path never writes or reserves it. */
    suspend fun previewDailyMerge(plan: MiSleepPilotPlan): MiSleepReportPreview =
        buildMiSleepReportPreview(plan, read(plan, false), read(plan, true))

    /**
     * An explicitly selected existing day, never used by bulk mode. Keep the original
     * daily report untouched and make only a raw write under this bridge's own source.
     * The server may not display or accept arbitrary third-party source names.
     */
    suspend fun appendKeepingDaily(plan: MiSleepPilotPlan, ledger: MiSleepPilotLedger): MiSleepAppendResult {
        val dailyBefore = read(plan, true)
        if (dailyBefore.isEmpty() || dailyBefore.any { isDeleted(it) }) {
            return MiSleepAppendResult.NO_EXISTING_REPORT
        }
        val before = read(plan, false)
        val candidates = plan.raw.map { row ->
            JsonObject(row + ("sid" to JsonPrimitive(PIXEL_IMPORT_SOURCE)))
        }
        val ours = before.filter { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE }
        if (ours.isNotEmpty()) {
            return if (sameRawRows(ours, candidates)) MiSleepAppendResult.ALREADY_PRESENT
                else MiSleepAppendResult.UNCONFIRMED
        }
        if (ledger.wasReserved(plan.dayStartSeconds)) return MiSleepAppendResult.UNCONFIRMED
        // Older releases used the default origin. Never duplicate a matching session
        // or change its identity, including records written before this update.
        val expectedTimes = candidates.map { (it["time"] as JsonPrimitive).longOrNull }.toSet()
        if (before.any { row ->
                val sid = (row["sid"] as? JsonPrimitive)?.content
                val time = (row["time"] as? JsonPrimitive)?.longOrNull
                (sid == null || sid == "default") && time in expectedTimes
            }) return MiSleepAppendResult.CONFLICT

        if (!ledger.reserve(plan.dayStartSeconds)) return MiSleepAppendResult.UNCONFIRMED
        write(plan.copy(raw = candidates), aggregate = false)
        val after = read(plan, false)
        val appended = after.filter { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE }
        val original = after.filterNot { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE }
        val dailyAfter = read(plan, true)
        return if (sameRawRows(appended, candidates) &&
            sameRows(original, before) && sameRows(dailyAfter, dailyBefore)
        ) MiSleepAppendResult.VERIFIED else MiSleepAppendResult.UNCONFIRMED
    }

    suspend fun checkDailyTest(plan: MiSleepPilotPlan): String {
        require(plan.dayStartSeconds == MI_DAILY_MERGE_TEST_DAY)
        return explainMiSleepDailyCandidate(plan, read(plan, false), read(plan, true))
    }

    /** One explicitly approved date, independent of the normal import and archive. */
    suspend fun replaceDailyForTest(
        plan: MiSleepPilotPlan,
        saveOnce: suspend (original: JsonObject, candidate: JsonObject) -> Boolean,
        assertSameAccount: () -> Unit,
    ): MiSleepDailyMergeResult {
        if (plan.dayStartSeconds != MI_DAILY_MERGE_TEST_DAY) return MiSleepDailyMergeResult.NOT_APPLICABLE
        assertSameAccount()
        val reports = read(plan, true)
        val raw = read(plan, false)
        val original = reports.singleOrNull() ?: return MiSleepDailyMergeResult.NOT_APPLICABLE
        val candidate = buildMiSleepDailyCandidate(plan, raw, reports)
            ?: return MiSleepDailyMergeResult.NOT_APPLICABLE
        if (candidate == original) return MiSleepDailyMergeResult.NOT_APPLICABLE
        // Require the freshly observed phone/Pixel spans to be the ones approved for this test.
        val preview = buildMiSleepReportPreview(plan, raw, reports)
        val phoneSpan = preview.originalWindows.singleOrNull() ?: return MiSleepDailyMergeResult.NOT_APPLICABLE
        val pixelSpan = preview.candidates.singleOrNull()?.takeIf { it.alreadyInCloud }?.window
            ?: return MiSleepDailyMergeResult.NOT_APPLICABLE
        fun minute(seconds: Long) = (seconds - MI_DAILY_MERGE_TEST_DAY) / 60
        if (listOf(minute(phoneSpan.start), minute(phoneSpan.end), minute(pixelSpan.start), minute(pixelSpan.end))
            != miDailyMergeFixtureMinutes
        ) return MiSleepDailyMergeResult.NOT_APPLICABLE
        assertSameAccount()
        if (!saveOnce(original, candidate)) return MiSleepDailyMergeResult.BACKUP_EXISTS
        if (!sameRows(read(plan, true), reports) || !sameRows(read(plan, false), raw))
            return MiSleepDailyMergeResult.CHANGED
        assertSameAccount()
        // Send the normal aggregate envelope only. Never echo server-managed row metadata back.
        val fields = setOf("key", "time", "value", "zone_offset", "zone_name", "tag")
        write(plan.copy(daily = JsonObject(candidate.filterKeys { it in fields })), aggregate = true)
        val after = read(plan, true).singleOrNull()
        val rawAfter = read(plan, false)
        assertSameAccount()
        return if (after != null && candidate.valueObject() == after.valueObject() &&
            candidate.filterKeys { it != "value" && it in fields }.all { (k, v) -> after[k] == v } &&
            sameRows(rawAfter, raw)
        ) MiSleepDailyMergeResult.VERIFIED else MiSleepDailyMergeResult.UNCONFIRMED
    }

    override suspend fun writeRaw(plan: MiSleepPilotPlan) = write(plan, false)
    override suspend fun writeDaily(plan: MiSleepPilotPlan) = write(plan, true)

    private suspend fun write(plan: MiSleepPilotPlan, aggregate: Boolean) {
        val path = if (aggregate) "up_aggregated_fitness_data" else "up_fitness_data"
        requireSuccess(execute(MiSleepRequest(MiSleepRequest.Method.POST, "/app/v1/data/$path", plan.payload(phoneId, aggregate))))
    }

    private suspend fun read(plan: MiSleepPilotPlan, aggregate: Boolean): List<JsonObject> {
        val rows = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        val path = if (aggregate) "get_aggregated_fitness_data_by_time" else "get_fitness_data_by_time"
        val method = if (aggregate) MiSleepRequest.Method.GET else MiSleepRequest.Method.POST
        repeat(50) {
            val query = buildMap<String, Any> {
                put("key", "sleep")
                put("start_time", plan.dayStartSeconds - 1)
                put("end_time", plan.dayStartSeconds + 86_400)
                put("reverse", true)
                put("limit", 50)
                if (aggregate) put("tag", "daily_report")
                cursor?.let { put("next_key", it) }
            }
            val result = requireSuccess(execute(MiSleepRequest(method, "/app/v1/data/$path", query)))["result"] as? JsonObject
                ?: error("Sleep read missing result")
            val page = result["data_list"] as? JsonArray ?: error("Sleep read missing rows")
            for (element in page) {
                val row = element as? JsonObject ?: error("Sleep read returned an invalid row")
                val time = (row["time"] as? JsonPrimitive)?.longOrNull ?: error("Sleep read missing row time")
                check((row["key"] as? JsonPrimitive)?.content == "sleep") { "Sleep read returned a different metric" }
                if (time in plan.dayStartSeconds until plan.dayStartSeconds + 86_400) rows += row
            }
            val more = (result["has_more"] as? JsonPrimitive)?.booleanOrNull
                ?: error("Sleep read did not confirm pagination state")
            if (!more) return rows
            val next = (result["next_key"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }
                ?: error("Sleep read missing continuation")
            check(page.isNotEmpty() && seen.add(next)) { "Sleep read pagination did not advance" }
            cursor = next
        }
        error("Sleep read exceeded page limit")
    }

    private fun requireSuccess(value: JsonElement): JsonObject {
        val envelope = value as? JsonObject ?: error("Invalid sleep reply")
        check((envelope["code"] as? JsonPrimitive)?.intOrNull == 0) { "Sleep request was not confirmed" }
        return envelope
    }
}


// A provenance label for the import app, not an identifier of a registered Xiaomi device.
internal const val PIXEL_IMPORT_SOURCE = "google_health_pixel_import"
internal enum class MiSleepAppendResult { VERIFIED, ALREADY_PRESENT, NO_EXISTING_REPORT, CONFLICT, UNCONFIRMED }

private fun isDeleted(row: JsonObject) = (row["deleted"] as? JsonPrimitive)?.content == "true"

private fun sameRows(a: List<JsonObject>, b: List<JsonObject>): Boolean =
    a.groupingBy { it }.eachCount() == b.groupingBy { it }.eachCount()

private fun sameRawRows(a: List<JsonObject>, b: List<JsonObject>): Boolean {
    val keys = setOf("sid", "key", "time", "zone_offset", "value")
    fun row(it: JsonObject) = JsonObject(it.filterKeys { key -> key in keys })
    return a.none(::isDeleted) && b.none(::isDeleted) && sameRows(a.map(::row), b.map(::row))
}
