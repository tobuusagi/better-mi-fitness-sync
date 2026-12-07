package com.bettermifitness.sync.health

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.roundToLong

private const val CN_OFFSET = 28_800L
// The inner sleep segment's timezone uses quarter hours; the outer zone_offset uses seconds.
private const val CN_TIMEZONE_UNITS = 32
private const val DAY = 86_400L

/** Experimental CN-only contract. Kept separate from the archive and the existing weight sync. */
data class MiSleepPilotPlan(
    val dayStartSeconds: Long,
    val raw: List<JsonObject>,
    val daily: JsonObject,
) {
    // Treat the two writes separately. Only the coordinator may sequence them.
    fun payload(phoneId: String, aggregate: Boolean): Map<String, Any> {
        require(phoneId.isNotBlank())
        return mapOf("phone_id" to phoneId, "data_list" to if (aggregate) listOf(daily) else raw)
    }
}

private data class Run(val start: Long, val end: Long, val state: Int)

// Health Connect SleepSessionRecord stage codes -> Mi Fitness raw detail stage codes.
// HC: LIGHT=4, DEEP=5, REM=6, AWAKE=1, AWAKE_IN_BED=7 (Android API).
// Mi: DEEP=2, LIGHT=3, REM=4, AWAKE=5 (HealthDataNormalizer.miSleepStageKind).
// Unknown, undifferentiated sleep and out-of-bed have no verified equivalent here.
private const val MI_DEEP = 2
private const val MI_LIGHT = 3
private const val MI_REM = 4
private const val MI_AWAKE = 5

private fun miStage(type: Int): Int? = when (type) {
    1, 7 -> MI_AWAKE
    4 -> MI_LIGHT
    5 -> MI_DEEP
    6 -> MI_REM
    else -> null
}

private fun minutes(seconds: Long) = (seconds / 60.0).roundToLong()
internal fun miSleepCnDayStart(seconds: Long): Long = (seconds + CN_OFFSET) / DAY * DAY - CN_OFFSET

// Material's calendar encodes a calendar date as UTC midnight in milliseconds,
// whereas the cloud uses China-local midnight in epoch seconds for that same date.
internal fun sleepDayToPickerMillis(dayStartSeconds: Long): Long = (dayStartSeconds + CN_OFFSET) * 1_000
internal fun pickerMillisToSleepDay(utcMidnightMillis: Long): Long = utcMidnightMillis / 1_000 - CN_OFFSET


/**
 * Prepare one explicit wake day. Do not infer stages, fill gaps, round timestamps,
 * rebuild sessions or upload only a subset of that day's saved sessions.
 */
internal fun planMiSleepPilot(day: Long, saved: List<PixelSleepSession>): MiSleepPilotPlan? {
    if (day < 0 || day > Long.MAX_VALUE - DAY || miSleepCnDayStart(day) != day) return null
    val sessions = preparePixelSleepPreview(saved)
        .filter { it.endMs > 0 && miSleepCnDayStart(it.endMs / 1_000) == day }
        .sortedBy { it.startMs }
    if (sessions.isEmpty() || sessions.zipWithNext().any { (a, b) -> a.endMs > b.startMs }) return null

    val raw = mutableListOf<JsonObject>()
    val segments = mutableListOf<JsonObject>()
    var totalDeep = 0L
    var totalLight = 0L
    var totalRem = 0L
    var totalAwake = 0L
    var totalSpan = 0L
    var awakeCount = 0
    for (session in sessions) {
        if (listOfNotNull(session.startOffsetSeconds, session.endOffsetSeconds).any { it.toLong() != CN_OFFSET } ||
            session.startMs < 0 || session.startMs % 1_000 != 0L || session.endMs % 1_000 != 0L
        ) return null
        val stages = session.stages.sortedBy { it.startMs }
        if (stages.firstOrNull()?.startMs != session.startMs || stages.lastOrNull()?.endMs != session.endMs ||
            stages.zipWithNext().any { (a, b) -> a.endMs != b.startMs }
        ) return null
        val runs = mutableListOf<Run>()
        for (stage in stages) {
            val state = miStage(stage.type) ?: return null
            if (stage.startMs >= stage.endMs || stage.startMs % 1_000 != 0L || stage.endMs % 1_000 != 0L) return null
            val run = Run(stage.startMs / 1_000, stage.endMs / 1_000, state)
            val last = runs.lastOrNull()
            if (last?.state == state) runs[runs.lastIndex] = last.copy(end = run.end) else runs += run
        }
        val bedtime = runs.firstOrNull { it.state != MI_AWAKE }?.start ?: return null
        val wake = session.endMs / 1_000
        fun stageMinutes(state: Int) = minutes(runs.filter { it.state == state }.sumOf { it.end - it.start })
        val deep = stageMinutes(MI_DEEP)
        val light = stageMinutes(MI_LIGHT)
        val rem = stageMinutes(MI_REM)
        val awake = stageMinutes(MI_AWAKE)
        val count = runs.count { it.state == MI_AWAKE }
        val span = minutes(wake - bedtime)
        fun kotlinx.serialization.json.JsonObjectBuilder.stageTotals() {
            put("sleep_deep_duration", deep)
            put("sleep_light_duration", light)
            put("sleep_rem_duration", rem)
            put("sleep_awake_duration", awake)
        }
        val segment = buildJsonObject {
            put("bedtime", bedtime)
            put("wake_up_time", wake)
            put("duration", span)
            put("timezone", CN_TIMEZONE_UNITS)
            stageTotals()
        }
        segments += segment
        val detail = buildJsonObject {
            segment.forEach { (key, value) -> put(key, value) }
            put("duration", deep + light + rem)
            put("bed_timestamp", session.startMs / 1_000)
            put("out_bed_timestamp", wake)
            put("awake_count", count)
            putJsonArray("items") {
                runs.forEach {
                    add(buildJsonObject {
                        put("start_time", it.start)
                        put("end_time", it.end)
                        put("state", it.state)
                    })
                }
            }
        }
        raw += miSleepRow(wake, detail, aggregate = false)
        totalDeep += deep
        totalLight += light
        totalRem += rem
        totalAwake += awake
        totalSpan += span
        awakeCount += count
    }
    val daily = buildJsonObject {
        put("total_duration", totalSpan)
        put("sleep_deep_duration", totalDeep)
        put("sleep_light_duration", totalLight)
        put("sleep_rem_duration", totalRem)
        put("sleep_awake_duration", totalAwake)
        put("awake_count", awakeCount)
        putJsonArray("segment_details") { segments.forEach { add(it) } }
    }
    return MiSleepPilotPlan(day, raw, miSleepRow(day, daily, aggregate = true))
}

private fun miSleepRow(time: Long, value: JsonObject, aggregate: Boolean): JsonObject = buildJsonObject {
    put("key", "sleep")
    put("time", time)
    put("value", value.toString())
    put("zone_offset", CN_OFFSET)
    put("zone_name", "Asia/Shanghai")
    put("sid", PIXEL_IMPORT_SOURCE)
    if (aggregate) put("tag", "daily_report") else {
        put("deleted", false)
    }
}

enum class MiSleepCloudDay { EMPTY, EXACT, OTHER }
/** Called only on complete wake-day snapshots. Ignore row metadata, not extra sleep rows. */
internal fun classifyMiSleepPilot(
    plan: MiSleepPilotPlan,
    raw: List<JsonObject>,
    daily: List<JsonObject>,
): MiSleepCloudDay {
    if (raw.isEmpty() && daily.isEmpty()) return MiSleepCloudDay.EMPTY
    if ((raw + daily).any { (it["deleted"] as? JsonPrimitive)?.content == "true" }) {
        return MiSleepCloudDay.OTHER
    }
    fun identity(row: JsonObject, kind: String): List<Any?> {
        val value = row["value"]
        val parsed = if (value is JsonPrimitive && value.isString) {
            runCatching { Json.parseToJsonElement(value.content) }.getOrNull()
        } else value
        return listOf(row["key"], row[kind], row["time"], row["zone_offset"], parsed)
    }
    fun matches(actual: List<JsonObject>, expected: List<JsonObject>, kind: String): Boolean =
        actual.size == expected.size &&
            actual.groupingBy { identity(it, kind) }.eachCount() == expected.groupingBy { identity(it, kind) }.eachCount()

    return if (matches(raw, plan.raw, "sid") && matches(daily, listOf(plan.daily), "tag")) {
        MiSleepCloudDay.EXACT
    } else MiSleepCloudDay.OTHER
}

internal enum class MiSleepPilotResult { VERIFIED, ALREADY_PRESENT, CONFLICT, UNCONFIRMED }

interface MiSleepPilotCloud {
    /** Must inspect all raw and daily rows for the wake day. Failed/incomplete reads must throw. */
    suspend fun inspect(plan: MiSleepPilotPlan): MiSleepCloudDay
    suspend fun writeRaw(plan: MiSleepPilotPlan)
    suspend fun writeDaily(plan: MiSleepPilotPlan)
}

interface MiSleepPilotLedger {
    /** Atomically and durably reserve account + day before the first write; never reset on an error. */
    suspend fun reserve(dayStartSeconds: Long): Boolean
    suspend fun wasReserved(dayStartSeconds: Long): Boolean
    /**
     * Drop a stale reservation for one day (e.g. its cloud rows were deleted,
     * or a previous write never landed). The next write re-reserves the day.
     * Only used when the cloud holds no rows from this bridge for the day.
     */
    suspend fun clearReservation(dayStartSeconds: Long)
}

/** One wake day, with no blind retries. */
internal suspend fun runMiSleepPilot(
    plan: MiSleepPilotPlan,
    cloud: MiSleepPilotCloud,
    ledger: MiSleepPilotLedger,
): MiSleepPilotResult = when (cloud.inspect(plan)) {
    MiSleepCloudDay.EXACT -> MiSleepPilotResult.ALREADY_PRESENT
    MiSleepCloudDay.OTHER -> if (ledger.wasReserved(plan.dayStartSeconds)) {
        MiSleepPilotResult.UNCONFIRMED
    } else MiSleepPilotResult.CONFLICT
    MiSleepCloudDay.EMPTY -> if (!ledger.reserve(plan.dayStartSeconds)) {
        MiSleepPilotResult.UNCONFIRMED
    } else {
        // A thrown error or interruption leaves the reservation in place. The next invocation can
        // verify by reading, but must not send either POST again after an ambiguous outcome.
        cloud.writeRaw(plan)
        cloud.writeDaily(plan)
        if (cloud.inspect(plan) == MiSleepCloudDay.EXACT) MiSleepPilotResult.VERIFIED
        else MiSleepPilotResult.UNCONFIRMED
    }
}
