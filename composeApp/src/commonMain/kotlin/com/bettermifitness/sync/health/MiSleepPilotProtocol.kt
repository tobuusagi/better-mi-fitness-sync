package com.bettermifitness.sync.health

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Request description separated from transport for verification against mock responses. */
data class MiSleepRequest(
    val method: Method,
    val path: String,
    val payload: Map<String, Any>,
) {
    enum class Method { GET, POST }
}

class MiSleepPilotProtocol(
    private val phoneId: String,
    private val execute: suspend (MiSleepRequest) -> JsonElement,
) : MiSleepPilotCloud {
    /**
     * Days this protocol instance has reserved through appendKeepingDaily.
     * A fresh protocol is created per sync run, so a day in this set means
     * the reservation was made in this run (a write whose reply may have
     * been lost); a reservation in the persistent ledger but not in this
     * set is stale (from an earlier run) and may be cleared.
     */
    private val reservedThisInstance = mutableSetOf<Long>()
    override suspend fun inspect(plan: MiSleepPilotPlan): MiSleepCloudDay =
        classifyMiSleepPilot(plan, read(plan, false), read(plan, true))

    /** Read-only check whether this pilot's own write already landed. Never writes or reserves. */
    suspend fun inspectPilotLanded(plan: MiSleepPilotPlan): MiSleepPilotLandedDetail {
        val raw = read(plan, false)
        val reports = read(plan, true)
        val sids = raw.mapNotNull { (it["sid"] as? JsonPrimitive)?.content }.distinct()
        val watchSids = sids.filter { isWatchSid(it) }
        val planFingerprints = plan.raw.map { miSleepRowFingerprint(it) }.toSet()
        val fingerprintMatches = planFingerprints.count { fp ->
            raw.any { miSleepRowFingerprint(it) == fp }
        }
        val dailyMatches = reports.any { report ->
            report.valueObject() == plan.daily.valueObject() &&
                (report["tag"] as? JsonPrimitive)?.content == "daily_report"
        }
        val landed = (fingerprintMatches == plan.raw.size && plan.raw.isNotEmpty()) ||
            PIXEL_IMPORT_SOURCE in sids || "default" in sids
        return MiSleepPilotLandedDetail(
            landed = landed,
            cloudRowCount = raw.size,
            sids = sids,
            fingerprintMatches = fingerprintMatches,
            fingerprintTotal = plan.raw.size,
            dailyMatches = dailyMatches,
            hasWatchRows = watchSids.isNotEmpty(),
            watchSids = watchSids,
            hasDaily = reports.isNotEmpty(),
        )
    }

    /** Read this day's heart_rate rows (key heart_rate). Used only to tell if HR was backfilled. */
    suspend fun readHeartRateRows(plan: MiSleepPilotPlan): List<JsonObject> =
        read(plan, aggregate = false, key = "heart_rate")

    /** Read this day's raw sleep rows. Never writes. */
    suspend fun readSleepRows(plan: MiSleepPilotPlan): List<JsonObject> = read(plan, false)

    /** Read this day's daily reports. Never writes. */
    suspend fun readDailyRows(plan: MiSleepPilotPlan): List<JsonObject> = read(plan, true)

    /**
     * Read heart_rate rows in an explicit window. A night spans midnight, so the
     * day window is not enough to find every heart-rate row of one night.
     * Never writes.
     */
    suspend fun readHeartRateRowsInWindow(startSeconds: Long, endSeconds: Long): List<JsonObject> =
        readWindowed(
            key = "heart_rate",
            aggregate = false,
            queryStart = startSeconds - 1,
            queryEnd = endSeconds,
            filterStart = startSeconds,
            filterEnd = endSeconds,
        )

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
        // The cloud holds no rows from this bridge for the day, but the ledger
        // still has a reservation. If this instance reserved the day in this
        // run, a write was attempted and its reply may have been lost; the
        // write may have landed, so do not retry and report UNCONFIRMED.
        // Otherwise the reservation is stale (e.g. the rows were deleted
        // from the cloud, or a previous write never landed); clear it so
        // the day can be appended again. The reserve() below re-reserves
        // this write.
        if (ledger.wasReserved(plan.dayStartSeconds)) {
            if (plan.dayStartSeconds in reservedThisInstance) {
                return MiSleepAppendResult.UNCONFIRMED
            }
            ledger.clearReservation(plan.dayStartSeconds)
        }
        // Older releases used the default origin. Never duplicate a matching session
        // or change its identity, including records written before this update.
        val expectedTimes = candidates.map { (it["time"] as JsonPrimitive).longOrNull }.toSet()
        if (before.any { row ->
                val sid = (row["sid"] as? JsonPrimitive)?.content
                val time = (row["time"] as? JsonPrimitive)?.longOrNull
                (sid == null || sid == "default") && time in expectedTimes
            }) return MiSleepAppendResult.CONFLICT

        if (!ledger.reserve(plan.dayStartSeconds)) return MiSleepAppendResult.UNCONFIRMED
        reservedThisInstance += plan.dayStartSeconds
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
        // Stamp the import source on the daily write as well.
        val fields = setOf("key", "time", "value", "zone_offset", "zone_name", "tag", "sid")
        val stamped = JsonObject(candidate + ("sid" to JsonPrimitive(PIXEL_IMPORT_SOURCE)))
        write(plan.copy(daily = JsonObject(stamped.filterKeys { it in fields })), aggregate = true)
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

    /**
     * Post arbitrary rows (tombstones and the replacement rows of a per-day
     * overwrite) through the same endpoint the normal writes use. The caller
     * owns the row contents; a non-zero reply throws.
     */
    suspend fun postRows(rows: List<JsonObject>, aggregate: Boolean) {
        val path = if (aggregate) "up_aggregated_fitness_data" else "up_fitness_data"
        requireSuccess(
            execute(
                MiSleepRequest(
                    MiSleepRequest.Method.POST,
                    "/app/v1/data/$path",
                    mapOf("phone_id" to phoneId, "data_list" to rows),
                ),
            ),
        )
    }

    private suspend fun write(plan: MiSleepPilotPlan, aggregate: Boolean) {
        val path = if (aggregate) "up_aggregated_fitness_data" else "up_fitness_data"
        requireSuccess(execute(MiSleepRequest(MiSleepRequest.Method.POST, "/app/v1/data/$path", plan.payload(phoneId, aggregate))))
    }

    private suspend fun read(plan: MiSleepPilotPlan, aggregate: Boolean, key: String = "sleep"): List<JsonObject> =
        readWindowed(
            key = key,
            aggregate = aggregate,
            queryStart = plan.dayStartSeconds - 1,
            queryEnd = plan.dayStartSeconds + 86_400,
            filterStart = plan.dayStartSeconds,
            filterEnd = plan.dayStartSeconds + 86_400,
        )

    private suspend fun readWindowed(
        key: String,
        aggregate: Boolean,
        queryStart: Long,
        queryEnd: Long,
        filterStart: Long,
        filterEnd: Long,
    ): List<JsonObject> {
        val rows = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        val path = if (aggregate) "get_aggregated_fitness_data_by_time" else "get_fitness_data_by_time"
        val method = if (aggregate) MiSleepRequest.Method.GET else MiSleepRequest.Method.POST
        repeat(50) {
            val query = buildMap<String, Any> {
                put("key", key)
                put("start_time", queryStart)
                put("end_time", queryEnd)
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
                check((row["key"] as? JsonPrimitive)?.content == key) { "Sleep read returned a different metric" }
                if (time in filterStart until filterEnd) rows += row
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
internal const val PIXEL_IMPORT_SOURCE = "957829883"
enum class MiSleepAppendResult { VERIFIED, ALREADY_PRESENT, NO_EXISTING_REPORT, CONFLICT, UNCONFIRMED }

/** A numeric sid is a real Xiaomi watch (900… / 957…); gen-prefixed and import labels are not. */
internal fun isWatchSid(sid: String?): Boolean =
    sid != null && (sid.startsWith("900") || sid.startsWith("957"))

data class MiSleepPilotLandedDetail(
    val landed: Boolean,
    val cloudRowCount: Int,
    val sids: List<String>,
    val fingerprintMatches: Int,
    val fingerprintTotal: Int,
    val dailyMatches: Boolean,
    val hasWatchRows: Boolean,
    val watchSids: List<String>,
    val hasDaily: Boolean,
)

/**
 * Session fingerprint: key, wake time, zone offset and the parsed session detail
 * (bedtime, wake_up_time, bed/wake timestamps, awake count, per-segment
 * start/end/state). Sid and daily report are deliberately NOT part of it,
 * so a pilot write is recognised even if the daily drifted or the sid differs.
 */
internal fun miSleepRowFingerprint(row: JsonObject): String {
    val value = row.valueObject()
    val key = (row["key"] as? JsonPrimitive)?.content ?: ""
    val time = (row["time"] as? JsonPrimitive)?.longOrNull ?: 0L
    val zone = (row["zone_offset"] as? JsonPrimitive)?.longOrNull ?: 0L
    fun num(obj: JsonObject?, k: String) = (obj?.get(k) as? JsonPrimitive)?.longOrNull
    val items = (value?.get("items") as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        ?.map { item ->
            listOf(
                num(item, "start_time"),
                num(item, "end_time"),
                (item["state"] as? JsonPrimitive)?.intOrNull,
            )
        }
        ?.sortedBy { it.toString() }
        ?: emptyList()
    return listOf(
        key, time, zone,
        num(value, "bedtime"), num(value, "wake_up_time"),
        num(value, "bed_timestamp"), num(value, "out_bed_timestamp"),
        num(value, "awake_count"), items,
    ).toString()
}

private fun isDeleted(row: JsonObject) = (row["deleted"] as? JsonPrimitive)?.content == "true"

private fun sameRows(a: List<JsonObject>, b: List<JsonObject>): Boolean =
    a.groupingBy { it }.eachCount() == b.groupingBy { it }.eachCount()

private fun sameRawRows(a: List<JsonObject>, b: List<JsonObject>): Boolean {
    val keys = setOf("sid", "key", "time", "zone_offset", "value")
    fun row(it: JsonObject) = JsonObject(it.filterKeys { key -> key in keys })
    return a.none(::isDeleted) && b.none(::isDeleted) && sameRows(a.map(::row), b.map(::row))
}
