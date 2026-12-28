package com.bettermifitness.sync.sync

import com.bettermifitness.sync.health.MiSleepAppendResult
import com.bettermifitness.sync.health.MiSleepPilotLedger
import com.bettermifitness.sync.health.MiSleepPilotPlan
import com.bettermifitness.sync.health.MiSleepPilotProtocol
import com.bettermifitness.sync.health.MiSleepPilotResult
import com.bettermifitness.sync.health.PixelSleepSession
import com.bettermifitness.sync.health.miSleepCnDayStart
import com.bettermifitness.sync.health.planMiSleepPilot
import com.bettermifitness.sync.health.runMiSleepPilot
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.time.Clock

data class HeartRateSample(val timeSeconds: Long, val bpm: Int)

/** Opaque handle for the active Mi session. Production wraps the real [MiDataClient]; tests use a fake. */
interface SleepWritebackHandle {
    val accountId: String
    val healthHost: String
    val phoneId: String
}

/**
 * Platform capabilities the write-back loop needs. Implemented on Android
 * (AndroidSleepWritebackEnv); the coordinator passes null on platforms
 * without Health Connect / Mi Fitness (iOS).
 */
interface SleepWritebackEnv {
    suspend fun loadArchiveSessions(): List<PixelSleepSession>
    /** Active Mi session handle, or null when there is no active session. Region is NOT filtered here. */
    suspend fun activeSession(): SleepWritebackHandle?
    /** User's sync range in days. May throw when unreadable; the loop falls back to 14. */
    suspend fun syncRangeDays(): Int
    suspend fun isPilotConfirmed(accountId: String): Boolean
    suspend fun confirmPilot(accountId: String)
    fun pilotLedger(accountId: String): MiSleepPilotLedger
    suspend fun readHeartRate(startMs: Long, endMs: Long): List<HeartRateSample>
    /**
     * Diagnostic only: heart-rate sample counts in the window grouped by
     * Health Connect data-origin package, all origins. Used when the
     * Fitbit-filtered read comes back empty, to tell "no data at all" from
     * "data under another origin". Never written to Xiaomi cloud.
     */
    suspend fun heartRateOriginCounts(startMs: Long, endMs: Long): Map<String, Int> = emptyMap()
    suspend fun writeHeartRate(handle: SleepWritebackHandle, rows: List<JsonObject>)
    /** Cloud heart-rate rows in the sleep window (a night spans midnight). */
    suspend fun readCloudHeartRate(
        handle: SleepWritebackHandle,
        startSeconds: Long,
        endSeconds: Long,
    ): List<JsonObject>
    suspend fun isHeartRateBackfilled(accountId: String, dayStartSeconds: Long): Boolean
    suspend fun markHeartRateBackfilled(accountId: String, dayStartSeconds: Long)
    /** Clear the local backfill flag when the day's heart-rate rows were deleted (overwrite). */
    suspend fun clearHeartRateBackfilled(accountId: String, dayStartSeconds: Long)
    /** Cloud protocol for this handle (FakeServer protocol in tests). */
    fun sleepProtocol(handle: SleepWritebackHandle): MiSleepPilotProtocol
}

data class SleepWritebackSummary(
    val windowDays: Int,
    val newCount: Int,
    val existingCount: Int,
    val skippedCount: Int,
    val hrCount: Int,
    val hrFailedCount: Int,
    val remaining: Int,
    val skipDetails: List<String>,
    val detail: String,
    val autoConfirmed: Boolean,
    val skipReason: String?,
) {
    fun summaryText(): String {
        if (skipReason != null) return "睡眠回写未运行：$skipReason。"
        val hrFailedPart = if (hrFailedCount > 0) "心率失败 $hrFailedCount 晚，" else ""
        val base = "睡眠回写：最近 $windowDays 天，新写 $newCount 晚，已有 $existingCount 晚，" +
            "跳过 $skippedCount 晚，心率已写 $hrCount 晚，${hrFailedPart}还剩 $remaining 晚。"
        val confirmPart = if (autoConfirmed) "已按云端已有记录确认试点。" else ""
        val skipPart = if (skipDetails.isEmpty()) "" else {
            val shown = skipDetails.take(6)
            val extra = skippedCount - shown.size
            "跳过：" + shown.joinToString("；") + if (extra > 0) "；等 $extra 晚。" else "。"
        }
        return base + confirmPart + skipPart
    }
}

/** One heart-rate sample as a Xiaomi raw row. Same shape as the verified Mac HR channel. */
internal fun miVitalRow(timeSeconds: Long, bpm: Int): JsonObject = buildJsonObject {
    put("key", "heart_rate")
    put("time", timeSeconds)
    put("value", buildJsonObject {
        put("time", timeSeconds)
        put("bpm", bpm)
        put("timezone", 32)
    }.toString())
    put("zone_offset", 28_800)
    put("zone_name", "Asia/Shanghai")
    put("sid", com.bettermifitness.sync.health.PIXEL_IMPORT_SOURCE)
    put("deleted", false)
}

internal fun sleepDayLabel(dayStartSeconds: Long): String {
    val date = Instant.fromEpochSeconds(dayStartSeconds)
        .toLocalDateTime(TimeZone.of("Asia/Shanghai")).date
    return "${date.monthNumber.toString().padStart(2, '0')}-${date.dayOfMonth.toString().padStart(2, '0')}"
}

private fun diagnoseNight(
    plan: MiSleepPilotPlan,
    detail: com.bettermifitness.sync.health.MiSleepPilotLandedDetail,
): String {
    val label = sleepDayLabel(plan.dayStartSeconds)
    val daily = if (detail.dailyMatches) "符合" else "不符"
    val sids = detail.sids.joinToString(",")
    return when {
        detail.hasWatchRows -> "$label:WATCH sid=${detail.watchSids.joinToString(",")}"
        detail.landed -> "$label:已有 云端${detail.cloudRowCount}行 sid=$sids 指纹${detail.fingerprintMatches}/${detail.fingerprintTotal} 日报$daily"
        detail.cloudRowCount == 0 && !detail.hasDaily -> "$label:EMPTY"
        else -> "$label:OTHER 云端${detail.cloudRowCount}行 sid=$sids 指纹${detail.fingerprintMatches}/${detail.fingerprintTotal} 日报$daily"
    }
}

/** Outcome of one night's heart-rate backfill, with a log-ready detail. */
internal enum class HeartRateBackfillOutcome { WROTE, FLAGGED, IN_CLOUD, NO_SAMPLES, FAILED, PROBE, PROBE_SKIPPED }

internal data class HeartRateBackfillResult(
    val outcome: HeartRateBackfillOutcome,
    val detail: String,
)

private fun Throwable.logLabel(): String {
    val name = this::class.simpleName ?: "Exception"
    val message = message?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    val text = if (message.isEmpty()) name else "$name: $message"
    return if (text.length > 120) text.take(120) + "…" else text
}

/** Field names of a row's `value` payload, without any values. */
private fun valueFieldNames(row: JsonObject): String {
    val value = row["value"] ?: return "无value"
    val obj = when (value) {
        is JsonObject -> value
        is JsonPrimitive -> try {
            Json.parseToJsonElement(value.content) as? JsonObject
        } catch (e: Exception) {
            null
        }
        else -> null
    } ?: return "value不可解析"
    return obj.keys.sorted().joinToString(",")
}

/**
 * Structural comparison for the log: top-level and value field names of a
 * real cloud heart-rate row (non-our sid) versus our row. Non-numeric
 * metadata values (sid/zone/tag) are kept; bpm values and timestamps are
 * never logged.
 */
private fun heartRateStructureNote(cloudRows: List<JsonObject>, ourRow: JsonObject, totalRows: Int): String {
    val ours = "我们顶层[${ourRow.keys.sorted().joinToString(",")}] " +
        "value[${valueFieldNames(ourRow)}] 共${totalRows}行"
    val real = cloudRows.firstOrNull { row ->
        (row["sid"] as? JsonPrimitive)?.content !=
            com.bettermifitness.sync.health.PIXEL_IMPORT_SOURCE
    } ?: return "结构: 云端无真实行; $ours"
    val meta = listOf("sid", "zone_offset", "zone_name", "tag").mapNotNull { key ->
        val v = (real[key] as? JsonPrimitive)?.content ?: return@mapNotNull null
        "$key=${v.take(40)}"
    }.joinToString(" ")
    val note = "结构: 云端真实行 $meta 顶层[${real.keys.sorted().joinToString(",")}] " +
        "value[${valueFieldNames(real)}]; $ours"
    return if (note.length > 600) note.take(600) + "…" else note
}

/**
 * TEMPORARY probe mode (1000133): the 1000132 downgrade writer (100 -> 10
 * -> 1, whole night) ran 35+ minutes without finishing, so this build only
 * probes ONE night per round: each batch size tries a single batch and
 * stops. Remove the probe (and restore a real writer at the granularity
 * the probe finds) once code=-8 is characterised.
 */
internal const val HR_PROBE_MODE = true

private val HR_PROBE_BATCH_SIZES = listOf(100, 50, 20, 10, 5, 1)

/** Per-request cap for probe writes; the HTTP layer alone allows 60s. */
private const val HR_PROBE_TIMEOUT_MS = 30_000L

/** One probe per sync round, shared across nights. */
internal class HeartRateProbeState {
    var used: Boolean = false
}

/** Short probe label: the server code when present, else the exception. */
private fun Throwable.probeLabel(): String {
    val code = Regex("code=(-?\\d+)").find(message.orEmpty())?.groupValues?.get(1)
    return if (code != null) "code=$code" else logLabel()
}

/**
 * Write this night's heart rate after its sleep was verified.
 * Every exit carries a diagnostic detail for the sync log: heart rate
 * silently wrote nothing for weeks because the old Boolean result could
 * not say which exit was taken.
 */
private suspend fun backfillHeartRate(
    env: SleepWritebackEnv,
    handle: SleepWritebackHandle,
    accountId: String,
    plan: MiSleepPilotPlan,
    sessions: List<PixelSleepSession>,
    probeState: HeartRateProbeState,
): HeartRateBackfillResult {
    val day = plan.dayStartSeconds
    val alreadyFlagged = try {
        env.isHeartRateBackfilled(accountId, day)
    } catch (e: Exception) {
        false
    }
    if (alreadyFlagged) {
        return HeartRateBackfillResult(HeartRateBackfillOutcome.FLAGGED, "已标记跳过")
    }
    if (HR_PROBE_MODE && probeState.used) {
        return HeartRateBackfillResult(HeartRateBackfillOutcome.PROBE_SKIPPED, "探针轮跳过")
    }
    val startMs = sessions.minOf { it.startMs }
    val endMs = sessions.maxOf { it.endMs }
    val startSeconds = startMs / 1_000
    val endSeconds = endMs / 1_000
    var cloudReadNote = ""
    val cloudRows = try {
        env.readCloudHeartRate(handle, startSeconds, endSeconds)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        cloudReadNote = "（云端心率读失败 ${e.logLabel()}）"
        emptyList()
    }
    val ownCloudTimes = cloudRows.mapNotNull { row ->
        val sid = (row["sid"] as? JsonPrimitive)?.content
        val time = (row["time"] as? JsonPrimitive)?.longOrNull
        if (sid == com.bettermifitness.sync.health.PIXEL_IMPORT_SOURCE &&
            time != null && time in startSeconds..endSeconds
        ) {
            time
        } else {
            null
        }
    }.toSet()
    val samples = try {
        env.readHeartRate(startMs, endMs)
            .filter { it.bpm in 20..250 }
            .sortedBy { it.timeSeconds }
            .distinctBy { it.timeSeconds }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        return HeartRateBackfillResult(
            HeartRateBackfillOutcome.FAILED,
            "读样本失败 ${e.logLabel()}$cloudReadNote",
        )
    }
    if (samples.isEmpty()) {
        val origins = try {
            val counts = env.heartRateOriginCounts(startMs, endMs)
            if (counts.isEmpty()) {
                "全来源: 无"
            } else {
                val shown = counts.entries.sortedByDescending { it.value }.take(6)
                "全来源: " + shown.joinToString(", ") { "${it.key}=${it.value}" }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            "来源统计失败 ${e.logLabel()}"
        }
        return HeartRateBackfillResult(
            HeartRateBackfillOutcome.NO_SAMPLES,
            "样本0（$origins）$cloudReadNote",
        )
    }
    // Coverage gate: a night counts as done only when our cloud rows cover
    // at least 90% of this night's samples. Any-single-row (the old rule)
    // misjudged partially written nights as complete after the killed
    // 1000132 round may have landed some rows.
    val covered = samples.count { it.timeSeconds in ownCloudTimes }
    val coverageNote = "云端已有我们行 $covered/样本 ${samples.size}"
    if (covered * 10 >= samples.size * 9) {
        try {
            env.markHeartRateBackfilled(accountId, day)
        } catch (e: Exception) {
        }
        return HeartRateBackfillResult(
            HeartRateBackfillOutcome.IN_CLOUD,
            "$coverageNote（覆盖率>=90%）$cloudReadNote",
        )
    }
    val pending = samples.filter { it.timeSeconds !in ownCloudTimes }
    val rows = pending.map { miVitalRow(it.timeSeconds, it.bpm) }
    val structure = heartRateStructureNote(cloudRows, rows.first(), rows.size)
    if (!HR_PROBE_MODE) {
        // Probe off: no real writer in this build; report and move on.
        return HeartRateBackfillResult(
            HeartRateBackfillOutcome.FAILED,
            "写失败 探针模式已关且无正式写入器 $coverageNote $structure$cloudReadNote",
        )
    }
    probeState.used = true
    val attempts = mutableListOf<String>()
    val sizes = HR_PROBE_BATCH_SIZES.map { minOf(it, rows.size) }.distinct()
    for (size in sizes) {
        val outcome = try {
            val done = withTimeoutOrNull(HR_PROBE_TIMEOUT_MS) {
                env.writeHeartRate(handle, rows.take(size))
                true
            }
            if (done == null) "超时${HR_PROBE_TIMEOUT_MS / 1_000}s" else null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            e.probeLabel()
        }
        if (outcome == null) {
            attempts += "批$size 成功"
            return HeartRateBackfillResult(
                HeartRateBackfillOutcome.PROBE,
                "探针: ${attempts.joinToString(", ")}（已写${size}行，不写剩余${rows.size - size}行、不标记）" +
                    " $coverageNote $structure$cloudReadNote",
            )
        }
        attempts += "批$size $outcome"
    }
    return HeartRateBackfillResult(
        HeartRateBackfillOutcome.FAILED,
        "探针: ${attempts.joinToString(", ")}（全部失败） $coverageNote $structure$cloudReadNote",
    )
}

/**
 * Backfill Pixel Watch sleep (+ heart rate) into Xiaomi cloud for the whole
 * sync window, newest night first. Never touches the normal Mi -> Health
 * Connect sync; a write-back failure never changes the sync outcome.
 */
suspend fun runSleepWriteback(env: SleepWritebackEnv, isScheduled: Boolean): SleepWritebackSummary {
    val maxNew = if (isScheduled) 3 else 5
    val windowDays = try {
        val configured = env.syncRangeDays()
        when {
            configured <= 0 -> 14
            configured > 30 -> 30
            else -> configured
        }
    } catch (e: Exception) {
        14
    }
    fun skipped(reason: String) = SleepWritebackSummary(
        windowDays = windowDays,
        newCount = 0,
        existingCount = 0,
        skippedCount = 0,
        hrCount = 0,
        hrFailedCount = 0,
        remaining = 0,
        skipDetails = emptyList(),
        detail = "",
        autoConfirmed = false,
        skipReason = reason,
    )
    val handle = try {
        env.activeSession()
    } catch (e: Exception) {
        null
    } ?: return skipped("未登录")
    if (handle.healthHost != "hlth.io.mi.com") return skipped("非中国区账号")
    val accountId = handle.accountId
    val sessions = try {
        env.loadArchiveSessions()
    } catch (e: Exception) {
        return skipped("error")
    }
    val todayStart = miSleepCnDayStart(Clock.System.now().epochSeconds)
    val nights = (0 until windowDays).mapNotNull { offset ->
        val day = todayStart - offset * 86_400L
        val daySessions = sessions.filter { miSleepCnDayStart(it.endMs / 1_000) == day }
        if (daySessions.isEmpty()) return@mapNotNull null
        val plan = planMiSleepPilot(day, daySessions) ?: return@mapNotNull null
        plan to daySessions
    }
    val cloud = env.sleepProtocol(handle)
    val ledger = env.pilotLedger(accountId)
    var autoConfirmed = false
    var confirmNote = ""
    var confirmed = try {
        env.isPilotConfirmed(accountId)
    } catch (e: Exception) {
        false
    }
    if (!confirmed) {
        for ((plan, _) in nights) {
            val detail = try {
                cloud.inspectPilotLanded(plan)
            } catch (e: Exception) {
                null
            } ?: continue
            if (!detail.landed) continue
            val method = when {
                detail.fingerprintMatches == detail.fingerprintTotal && detail.fingerprintTotal > 0 ->
                    "按会话指纹匹配"
                com.bettermifitness.sync.health.PIXEL_IMPORT_SOURCE in detail.sids -> "按导入来源行"
                "default" in detail.sids -> "按旧试点记录"
                else -> "按云端已有记录"
            }
            try {
                env.confirmPilot(accountId)
                confirmed = true
                autoConfirmed = true
                confirmNote = "自动确认：$method（${sleepDayLabel(plan.dayStartSeconds)}）"
            } catch (e: Exception) {
                // Confirmation write failed; stay unconfirmed.
            }
            break
        }
    }
    if (!confirmed) return skipped("试点未确认")
    var newCount = 0
    var existingCount = 0
    var skippedCount = 0
    var hrCount = 0
    var hrFailedCount = 0
    var remaining = 0
    val skipDetails = mutableListOf<String>()
    val detailLines = mutableListOf<String>()
    val probeState = HeartRateProbeState()
    if (confirmNote.isNotEmpty()) detailLines += confirmNote
    for ((index, pair) in nights.withIndex()) {
        if (newCount >= maxNew) {
            remaining = nights.size - index
            break
        }
        val (plan, daySessions) = pair
        val label = sleepDayLabel(plan.dayStartSeconds)
        val detail = try {
            cloud.inspectPilotLanded(plan)
        } catch (e: Exception) {
            skippedCount++
            detailLines += "$label:读云端失败"
            continue
        }
        detailLines += diagnoseNight(plan, detail)
        suspend fun backfill() {
            val result = backfillHeartRate(env, handle, accountId, plan, daySessions, probeState)
            detailLines += "$label:心率 ${result.detail}"
            when (result.outcome) {
                HeartRateBackfillOutcome.WROTE -> hrCount++
                HeartRateBackfillOutcome.FAILED -> hrFailedCount++
                else -> Unit
            }
        }
        when {
            detail.landed -> {
                existingCount++
                backfill()
            }
            detail.hasWatchRows -> {
                skippedCount++
                skipDetails += "${label}已有手表睡眠数据 sid=${detail.watchSids.joinToString(",")}"
            }
            detail.hasDaily -> {
                val result = try {
                    cloud.appendKeepingDaily(plan, ledger)
                } catch (e: Exception) {
                    skippedCount++
                    skipDetails += "${label}追加失败"
                    continue
                }
                when (result) {
                    MiSleepAppendResult.VERIFIED -> {
                        newCount++
                        backfill()
                    }
                    MiSleepAppendResult.ALREADY_PRESENT -> {
                        existingCount++
                        backfill()
                    }
                    MiSleepAppendResult.CONFLICT -> {
                        skippedCount++
                        skipDetails += "${label}追加冲突"
                    }
                    MiSleepAppendResult.NO_EXISTING_REPORT -> {
                        skippedCount++
                        skipDetails += "${label}无日报"
                    }
                    MiSleepAppendResult.UNCONFIRMED -> {
                        skippedCount++
                        skipDetails += "${label}追加未确认"
                        continue
                    }
                }
            }
            else -> {
                val result = try {
                    runMiSleepPilot(plan, cloud, ledger)
                } catch (e: Exception) {
                    skippedCount++
                    skipDetails += "${label}整写失败"
                    continue
                }
                when (result) {
                    MiSleepPilotResult.VERIFIED -> {
                        newCount++
                        backfill()
                    }
                    MiSleepPilotResult.ALREADY_PRESENT -> {
                        existingCount++
                        backfill()
                    }
                    MiSleepPilotResult.CONFLICT -> {
                        skippedCount++
                        skipDetails += "${label}整写冲突"
                    }
                    MiSleepPilotResult.UNCONFIRMED -> {
                        skippedCount++
                        skipDetails += "${label}整写未确认"
                        continue
                    }
                }
            }
        }
    }
    return SleepWritebackSummary(
        windowDays = windowDays,
        newCount = newCount,
        existingCount = existingCount,
        skippedCount = skippedCount,
        hrCount = hrCount,
        hrFailedCount = hrFailedCount,
        remaining = remaining,
        skipDetails = skipDetails.take(6),
        detail = detailLines.joinToString("\n"),
        autoConfirmed = autoConfirmed,
        skipReason = null,
    )
}
