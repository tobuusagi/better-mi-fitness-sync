package com.bettermifitness.sync.sync

import com.bettermifitness.sync.health.MiSleepPilotPlan
import com.bettermifitness.sync.health.PIXEL_IMPORT_SOURCE
import com.bettermifitness.sync.health.PixelSleepSession
import com.bettermifitness.sync.health.miSleepRowFingerprint
import com.bettermifitness.sync.health.valueObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

enum class SleepOverwriteOutcome {
    VERIFIED,
    ALREADY_DONE,
    NO_OLD_DATA,
    NOT_LOGGED_IN,
    NOT_CN,
    READ_FAILED,
    TOMBSTONE_FAILED,
    VERIFY_FAILED,
    WRITE_FAILED,
    HR_FAILED,
}

data class SleepOverwriteResult(
    val dayStartSeconds: Long,
    val outcome: SleepOverwriteOutcome,
    val steps: List<String>,
    val tombstonedSleep: Int,
    val tombstonedDaily: Int,
    val tombstonedHr: Int,
    val wroteSleep: Boolean,
    val wroteHr: Int,
) {
    fun summaryText(): String {
        val head = when (outcome) {
            SleepOverwriteOutcome.VERIFIED ->
                "覆盖完成：${sleepDayLabel(dayStartSeconds)} 已重写并回查确认。"
            SleepOverwriteOutcome.ALREADY_DONE ->
                "无需覆盖：${sleepDayLabel(dayStartSeconds)} 已是新数据。"
            SleepOverwriteOutcome.NO_OLD_DATA ->
                "覆盖不适用：${sleepDayLabel(dayStartSeconds)} 云端没有旧数据，空日子请用「回写一晚」。"
            SleepOverwriteOutcome.NOT_LOGGED_IN -> "覆盖未运行：未登录。"
            SleepOverwriteOutcome.NOT_CN -> "覆盖未运行：非中国区账号。"
            SleepOverwriteOutcome.READ_FAILED -> "覆盖已停止：读云端失败，未写任何数据。"
            SleepOverwriteOutcome.TOMBSTONE_FAILED -> "覆盖已停止：墓碑未确认，未写新数据。"
            SleepOverwriteOutcome.VERIFY_FAILED -> "覆盖已停止：旧行删后仍存活，未写新数据。"
            SleepOverwriteOutcome.WRITE_FAILED -> "覆盖已停止：新数据未确认。"
            SleepOverwriteOutcome.HR_FAILED ->
                "睡眠已覆盖，心率未写好：${sleepDayLabel(dayStartSeconds)}。"
        }
        return (listOf(head) + steps).joinToString("\n")
    }
}

/**
 * Client-known row fields only. Server-managed metadata is never echoed back
 * (same rule as replaceDailyForTest).
 */
private val TOMBSTONE_FIELDS = setOf("key", "time", "value", "zone_offset", "zone_name", "sid", "tag")

/**
 * Re-post a cloud row with deleted=true. The tombstone mechanism is
 * UNVERIFIED against the real server (no delete API exists; this is the only
 * plausible mechanism): it must be proven on a real day (2026-12-07) before
 * anyone trusts it. The safety flow around it (read -> tombstone -> re-read
 * to confirm the old rows are gone -> write -> re-read) is what makes a
 * failed tombstone visible instead of silent.
 */
internal fun miSleepTombstoneRow(row: JsonObject): JsonObject =
    JsonObject(row.filterKeys { it in TOMBSTONE_FIELDS } + ("deleted" to JsonPrimitive(true)))

/** A row counts as live unless the server says deleted=true (string or boolean). */
internal fun isLiveCloudRow(row: JsonObject): Boolean =
    (row["deleted"] as? JsonPrimitive)?.content != "true"

/** Row identity for the verify step: key + time + sid. Value is not part of it. */
private fun cloudRowIdentity(row: JsonObject): Triple<String?, Long?, String?> =
    Triple(
        (row["key"] as? JsonPrimitive)?.content,
        (row["time"] as? JsonPrimitive)?.longOrNull,
        (row["sid"] as? JsonPrimitive)?.content,
    )

private fun heartRateBpm(row: JsonObject): Int? =
    (row.valueObject()?.get("bpm") as? JsonPrimitive)?.intOrNull

/**
 * Overwrite one explicitly chosen day: replace Xiaomi Cloud's sleep raw rows,
 * daily report and heart-rate rows for that day with the Pixel data from
 * Health Connect (sid always the import source). Only the chosen day is touched, one day at
 * a time, user-initiated; never bulk.
 *
 * Safety flow (fei approved 2026-12-07): read the day's cloud rows ->
 * tombstone the old rows -> re-read to confirm they are gone -> write the
 * new rows -> re-read to confirm. Any step that fails stops the run and
 * reports which step; nothing is written after a failed step. The flow is
 * idempotent: a retry only posts rows that are still missing.
 */
suspend fun runSleepOverwriteDay(
    env: SleepWritebackEnv,
    plan: MiSleepPilotPlan,
    sessions: List<PixelSleepSession>,
): SleepOverwriteResult {
    val day = plan.dayStartSeconds
    val label = sleepDayLabel(day)
    val steps = mutableListOf<String>()
    var tombstonedSleep = 0
    var tombstonedDaily = 0
    var tombstonedHr = 0
    var wroteSleep = false
    var wroteHr = 0
    fun done(outcome: SleepOverwriteOutcome): SleepOverwriteResult =
        SleepOverwriteResult(day, outcome, steps.toList(), tombstonedSleep, tombstonedDaily, tombstonedHr, wroteSleep, wroteHr)

    val handle = try {
        env.activeSession()
    } catch (e: Exception) {
        null
    } ?: return done(SleepOverwriteOutcome.NOT_LOGGED_IN)
    if (handle.healthHost != "hlth.io.mi.com") return done(SleepOverwriteOutcome.NOT_CN)
    val accountId = handle.accountId
    val cloud = env.sleepProtocol(handle)

    // The night spans midnight; heart-rate rows live in the session window, not the day window.
    val startMs = sessions.minOfOrNull { it.startMs }
    val endMs = sessions.maxOfOrNull { it.endMs }
    if (startMs == null || endMs == null) {
        steps += "第 1 步 · 没有本机睡眠会话，无法覆盖。"
        return done(SleepOverwriteOutcome.NO_OLD_DATA)
    }
    val startSeconds = startMs / 1_000
    val endSeconds = endMs / 1_000

    // ---- Step 1: read the day's cloud rows and classify them. ----
    val raw: List<JsonObject>
    val daily: List<JsonObject>
    val hrRows: List<JsonObject>
    try {
        raw = cloud.readSleepRows(plan)
        daily = cloud.readDailyRows(plan)
        hrRows = cloud.readHeartRateRowsInWindow(startSeconds, endSeconds)
    } catch (e: Exception) {
        steps += "第 1 步 · 读云端失败：${e.message}，已停止。"
        return done(SleepOverwriteOutcome.READ_FAILED)
    }
    val planFingerprints = plan.raw.map { miSleepRowFingerprint(it) }.toSet()
    val planDailyValue = plan.daily.valueObject()
    val liveRaw = raw.filter(::isLiveCloudRow)
    val liveDaily = daily.filter(::isLiveCloudRow)
    val liveHr = hrRows.filter(::isLiveCloudRow)
    // A live row is "the new data" only when it is the plan's own import-source row.
    val newRawFingerprints = liveRaw
        .filter { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE }
        .map { miSleepRowFingerprint(it) }.toSet()
    val sleepDone = planFingerprints.all { it in newRawFingerprints } &&
        liveDaily.any { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE && it.valueObject() == planDailyValue }
    val liveOldSleep = liveRaw.filter { row ->
        (row["sid"] as? JsonPrimitive)?.content != PIXEL_IMPORT_SOURCE ||
            miSleepRowFingerprint(row) !in planFingerprints
    }
    val liveOldDaily = liveDaily.filter { row ->
        (row["sid"] as? JsonPrimitive)?.content != PIXEL_IMPORT_SOURCE ||
            row.valueObject() != planDailyValue
    }
    // New heart-rate samples for this night (same filter as the normal backfill).
    // A failed or empty read means heart rate is skipped, never deleted.
    val newHrSamples: Map<Long, Int> = try {
        env.readHeartRate(startMs, endMs)
            .filter { it.bpm in 20..250 }
            .sortedBy { it.timeSeconds }
            .distinctBy { it.timeSeconds }
            .associate { it.timeSeconds to it.bpm }
    } catch (e: Exception) {
        steps += "第 1 步 · 读心率失败，本次跳过心率：${e.message}。"
        emptyMap()
    }
    val hrSamplesAvailable = newHrSamples.isNotEmpty()
    val liveOldHr = if (!hrSamplesAvailable) {
        emptyList()
    } else {
        liveHr.filter { row ->
            val sid = (row["sid"] as? JsonPrimitive)?.content
            val time = (row["time"] as? JsonPrimitive)?.longOrNull
            val bpm = heartRateBpm(row)
            val expectedBpm = time?.let { newHrSamples[it] }
            sid != PIXEL_IMPORT_SOURCE || expectedBpm != bpm
        }
    }
    val hrDone = !hrSamplesAvailable || newHrSamples.all { (time, bpm) ->
        liveHr.any { row ->
            (row["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE &&
                (row["time"] as? JsonPrimitive)?.longOrNull == time &&
                heartRateBpm(row) == bpm
        }
    }
    val hasAnyRows = raw.isNotEmpty() || daily.isNotEmpty() || hrRows.isNotEmpty()
    steps += "第 1 步 · 读云端：睡眠原始行 ${raw.size} 条（旧 ${liveOldSleep.size} 条）、" +
        "日报 ${daily.size} 份（旧 ${liveOldDaily.size} 份）、心率行 ${hrRows.size} 条（旧 ${liveOldHr.size} 条）。" +
        if (hrSamplesAvailable) "" else "本次无心率样本，跳过心率。"
    if (!hasAnyRows) {
        steps += "第 1 步 · 云端没有该日的任何记录，覆盖不适用。"
        return done(SleepOverwriteOutcome.NO_OLD_DATA)
    }
    val nothingOld = liveOldSleep.isEmpty() && liveOldDaily.isEmpty() && liveOldHr.isEmpty()
    if (nothingOld && sleepDone && hrDone) {
        steps += "第 1 步 · 该日已是新数据（睡眠与心率均已就绪），无需覆盖。"
        return done(SleepOverwriteOutcome.ALREADY_DONE)
    }

    // Reserve the day like the normal write paths do. An existing reservation
    // does NOT block an explicit per-day overwrite: the user chose this day,
    // and the tombstone + re-read verification below is the guard, not the ledger.
    val ledger = env.pilotLedger(accountId)
    val reserveNote: String = try {
        if (ledger.reserve(day)) "已为 $label 预留写位。" else "$label 已有预留记录，用户已确认覆盖，继续。"
    } catch (e: Exception) {
        "预留记录失败（${e.message}），继续按重读核对推进。"
    }
    steps += reserveNote

    // ---- Step 2: tombstone the old rows. ----
    if (liveOldSleep.isNotEmpty() || liveOldDaily.isNotEmpty() || liveOldHr.isNotEmpty()) {
        try {
            if (liveOldSleep.isNotEmpty()) {
                cloud.postRows(liveOldSleep.map(::miSleepTombstoneRow), aggregate = false)
                tombstonedSleep = liveOldSleep.size
            }
            if (liveOldDaily.isNotEmpty()) {
                cloud.postRows(liveOldDaily.map(::miSleepTombstoneRow), aggregate = true)
                tombstonedDaily = liveOldDaily.size
            }
            if (liveOldHr.isNotEmpty()) {
                // The old heart-rate rows are about to go; the local flag must
                // not keep claiming they are present if this post lands.
                try {
                    env.clearHeartRateBackfilled(accountId, day)
                } catch (e: Exception) {
                    steps += "第 2 步 · 清心率已写标记失败（${e.message}），继续。"
                }
                env.writeHeartRate(handle, liveOldHr.map(::miSleepTombstoneRow))
                tombstonedHr = liveOldHr.size
            }
        } catch (e: Exception) {
            steps += "第 2 步 · 墓碑发送失败：${e.message}，已停止，未写新数据。"
            return done(SleepOverwriteOutcome.TOMBSTONE_FAILED)
        }
        steps += "第 2 步 · 发墓碑：睡眠原始行 $tombstonedSleep 条、日报 $tombstonedDaily 份、心率行 $tombstonedHr 条。"
    } else {
        steps += "第 2 步 · 没有需要删的旧行，跳过墓碑。"
    }

    // ---- Step 3: re-read to confirm the old rows are gone. ----
    if (tombstonedSleep > 0 || tombstonedDaily > 0 || tombstonedHr > 0) {
        val rawAfter: List<JsonObject>
        val dailyAfter: List<JsonObject>
        val hrAfter: List<JsonObject>
        try {
            rawAfter = cloud.readSleepRows(plan)
            dailyAfter = cloud.readDailyRows(plan)
            hrAfter = cloud.readHeartRateRowsInWindow(startSeconds, endSeconds)
        } catch (e: Exception) {
            steps += "第 3 步 · 重读云端失败：${e.message}，已停止，未写新数据。"
            return done(SleepOverwriteOutcome.VERIFY_FAILED)
        }
        fun stillLive(before: List<JsonObject>, after: List<JsonObject>): List<JsonObject> {
            val liveAfter = after.filter(::isLiveCloudRow).map(::cloudRowIdentity).toSet()
            return before.filter { cloudRowIdentity(it) in liveAfter }
        }
        val sleepStillLive = stillLive(liveOldSleep, rawAfter)
        val dailyStillLive = stillLive(liveOldDaily, dailyAfter)
        val hrStillLive = stillLive(liveOldHr, hrAfter)
        if (sleepStillLive.isNotEmpty() || dailyStillLive.isNotEmpty() || hrStillLive.isNotEmpty()) {
            steps += "第 3 步 · 仍有旧行存活：睡眠原始行 ${sleepStillLive.size} 条、" +
                "日报 ${dailyStillLive.size} 份、心率行 ${hrStillLive.size} 条。" +
                "墓碑可能未被服务端接受，已停止，未写新数据。"
            return done(SleepOverwriteOutcome.VERIFY_FAILED)
        }
        steps += "第 3 步 · 重读确认：旧行已失效（睡眠原始行 $tombstonedSleep 条、日报 $tombstonedDaily 份、心率行 $tombstonedHr 条）。"
    } else {
        steps += "第 3 步 · 本次没有发墓碑，无需重读确认。"
    }

    // ---- Step 4: write the new sleep rows (only the ones still missing). ----
    if (!sleepDone) {
        val rawNow: List<JsonObject>
        val dailyNow: List<JsonObject>
        try {
            rawNow = cloud.readSleepRows(plan)
            dailyNow = cloud.readDailyRows(plan)
        } catch (e: Exception) {
            steps += "第 4 步 · 写前重读失败：${e.message}，已停止。"
            return done(SleepOverwriteOutcome.WRITE_FAILED)
        }
        val liveRawNow = rawNow.filter(::isLiveCloudRow)
        val liveDailyNow = dailyNow.filter(::isLiveCloudRow)
        val presentFingerprints = liveRawNow
            .filter { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE }
            .map { miSleepRowFingerprint(it) }.toSet()
        val missingRaw = plan.raw.filter { miSleepRowFingerprint(it) !in presentFingerprints }
        val dailyPresent = liveDailyNow.any { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE && it.valueObject() == planDailyValue }
        try {
            if (missingRaw.isNotEmpty()) cloud.postRows(missingRaw, aggregate = false)
            if (!dailyPresent) cloud.postRows(listOf(plan.daily), aggregate = true)
        } catch (e: Exception) {
            steps += "第 4 步 · 写新数据失败：${e.message}，已停止。"
            return done(SleepOverwriteOutcome.WRITE_FAILED)
        }
        val rawVerify: List<JsonObject>
        val dailyVerify: List<JsonObject>
        try {
            rawVerify = cloud.readSleepRows(plan)
            dailyVerify = cloud.readDailyRows(plan)
        } catch (e: Exception) {
            steps += "第 4 步 · 写后重读失败：${e.message}，已停止。"
            return done(SleepOverwriteOutcome.WRITE_FAILED)
        }
        val liveRawVerify = rawVerify.filter(::isLiveCloudRow)
        val liveDailyVerify = dailyVerify.filter(::isLiveCloudRow)
        val verifiedFingerprints = liveRawVerify
            .filter { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE }
            .map { miSleepRowFingerprint(it) }.toSet()
        val dailyVerified = liveDailyVerify.any { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE && it.valueObject() == planDailyValue }
        if (!planFingerprints.all { it in verifiedFingerprints } || !dailyVerified) {
            steps += "第 4 步 · 写后回查未确认新数据，已停止。"
            return done(SleepOverwriteOutcome.WRITE_FAILED)
        }
        wroteSleep = true
        steps += "第 4 步 · 写新数据并回查确认：睡眠原始行 ${missingRaw.size} 条、日报 ${if (dailyPresent) 0 else 1} 份。"
    } else {
        steps += "第 4 步 · 睡眠已是新数据，跳过写睡眠。"
    }

    // ---- Step 5: write the new heart-rate rows (only the samples still missing). ----
    if (hrSamplesAvailable && !hrDone) {
        val hrNow: List<JsonObject>
        try {
            hrNow = cloud.readHeartRateRowsInWindow(startSeconds, endSeconds)
        } catch (e: Exception) {
            steps += "第 5 步 · 写心率前重读失败：${e.message}。睡眠已覆盖，心率未写。"
            return done(SleepOverwriteOutcome.HR_FAILED)
        }
        val liveHrNow = hrNow.filter(::isLiveCloudRow)
        val missingSamples = newHrSamples.filter { (time, bpm) ->
            liveHrNow.none { row ->
                (row["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE &&
                    (row["time"] as? JsonPrimitive)?.longOrNull == time &&
                    heartRateBpm(row) == bpm
            }
        }
        if (missingSamples.isEmpty()) {
            steps += "第 5 步 · 心率已在云端，跳过写心率。"
        } else {
            val hrRowsToWrite = missingSamples.entries.sortedBy { it.key }.map { (time, bpm) -> miVitalRow(time, bpm) }
            try {
                env.writeHeartRate(handle, hrRowsToWrite)
            } catch (e: Exception) {
                steps += "第 5 步 · 写心率失败：${e.message}。睡眠已覆盖，心率未写。"
                return done(SleepOverwriteOutcome.HR_FAILED)
            }
            val hrVerify: List<JsonObject>
            try {
                hrVerify = cloud.readHeartRateRowsInWindow(startSeconds, endSeconds)
            } catch (e: Exception) {
                steps += "第 5 步 · 写心率后重读失败：${e.message}。睡眠已覆盖，心率未确认。"
                return done(SleepOverwriteOutcome.HR_FAILED)
            }
            val liveHrVerify = hrVerify.filter(::isLiveCloudRow)
            val hrVerified = newHrSamples.all { (time, bpm) ->
                liveHrVerify.any { row ->
                    (row["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE &&
                        (row["time"] as? JsonPrimitive)?.longOrNull == time &&
                        heartRateBpm(row) == bpm
                }
            }
            if (!hrVerified) {
                steps += "第 5 步 · 写心率后回查未确认。睡眠已覆盖，心率未确认。"
                return done(SleepOverwriteOutcome.HR_FAILED)
            }
            wroteHr = hrRowsToWrite.size
            try {
                env.markHeartRateBackfilled(accountId, day)
            } catch (e: Exception) {
                steps += "第 5 步 · 标心率已写失败（${e.message}），心率数据本身已确认。"
            }
            steps += "第 5 步 · 写心率并回查确认：$wroteHr 条。"
        }
    } else if (!hrSamplesAvailable) {
        steps += "第 5 步 · 本次无心率样本，跳过心率。"
    } else {
        steps += "第 5 步 · 心率已是新数据，跳过写心率。"
    }
    steps += "完成：$label 已覆盖重写并回查确认。"
    return done(SleepOverwriteOutcome.VERIFIED)
}
