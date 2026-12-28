package com.bettermifitness.sync.sync

import com.bettermifitness.sync.health.FITBIT_SOURCE_PACKAGE
import com.bettermifitness.sync.health.MiSleepPilotLedger
import com.bettermifitness.sync.health.MiSleepPilotPlan
import com.bettermifitness.sync.health.MiSleepPilotProtocol
import com.bettermifitness.sync.health.MiSleepRequest
import com.bettermifitness.sync.health.PIXEL_IMPORT_SOURCE
import com.bettermifitness.sync.health.PixelSleepSession
import com.bettermifitness.sync.health.PixelSleepStage
import com.bettermifitness.sync.health.miSleepCnDayStart
import com.bettermifitness.sync.health.planMiSleepPilot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class SleepWritebackTest {
    private val today = miSleepCnDayStart(Clock.System.now().epochSeconds)
    private val accountId = "test-account"

    private fun sessionFor(day: Long): PixelSleepSession {
        val start = (day - 3_600) * 1_000
        val half = (day + 3_600) * 1_000
        val end = (day + 7_200) * 1_000
        return PixelSleepSession(
            FITBIT_SOURCE_PACKAGE, start, end, 28_800, 28_800,
            listOf(PixelSleepStage(start, half, 4), PixelSleepStage(half, end, 5)), end,
        )
    }

    private fun sessionsFor(days: Int): List<PixelSleepSession> =
        (0 until days).map { offset -> sessionFor(today - offset * 86_400L) }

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
        val raw = mutableListOf<JsonObject>()
        val daily = mutableListOf<JsonObject>()
        val hrRows = mutableListOf<JsonObject>()
        val protocol = MiSleepPilotProtocol("test-phone") { request ->
            val route = request.path.substringAfterLast('/')
            if (route.startsWith("up_")) {
                writes += route
                val rows = (request.payload["data_list"] as List<*>).map { it as JsonObject }
                if (route == "up_fitness_data") {
                    for (row in rows) {
                        when ((row["key"] as? JsonPrimitive)?.content) {
                            "sleep" -> raw += row
                            "heart_rate" -> hrRows += row
                        }
                    }
                } else {
                    daily += rows
                }
                buildJsonObject { put("code", 0) }
            } else {
                val isDaily = route == "get_aggregated_fitness_data_by_time"
                val key = request.payload["key"] as? String
                val source = when {
                    isDaily -> daily
                    key == "heart_rate" -> hrRows
                    else -> raw
                }
                buildJsonObject {
                    put("code", 0)
                    put("result", buildJsonObject {
                        putJsonArray("data_list") { source.forEach { add(it) } }
                        put("has_more", false)
                    })
                }
            }
        }
    }

    private data class FakeHandle(
        override val accountId: String,
        override val healthHost: String = "hlth.io.mi.com",
        override val phoneId: String = "test-phone",
    ) : SleepWritebackHandle

    private inner class FakeEnv(
        val server: FakeServer,
        var sessions: List<PixelSleepSession>,
        var rangeDays: Int = 30,
        var confirmed: Boolean = false,
        var active: Boolean = true,
        var host: String = "hlth.io.mi.com",
        var hrSamples: List<HeartRateSample> = emptyList(),
        var failHrWrite: Boolean = false,
        var originCounts: Map<String, Int> = emptyMap(),
        var hrWriteMaxBatch: Int = Int.MAX_VALUE,
        var hrFailAfterWritten: Int = -1,
    ) : SleepWritebackEnv {
        val ledger = MemoryLedger()
        val hrWritten = mutableListOf<JsonObject>()
        val hrBatchAttempts = mutableListOf<Int>()
        val hrBackfilledDays = mutableSetOf<Long>()
        val handle = FakeHandle(accountId, host)
        override suspend fun loadArchiveSessions(): List<PixelSleepSession> = sessions
        override suspend fun activeSession(): SleepWritebackHandle? = if (active) handle else null
        override suspend fun syncRangeDays(): Int = rangeDays
        override suspend fun isPilotConfirmed(accountId: String): Boolean = confirmed
        override suspend fun confirmPilot(accountId: String) {
            confirmed = true
        }
        override fun pilotLedger(accountId: String): MiSleepPilotLedger = ledger
        override suspend fun readHeartRate(startMs: Long, endMs: Long): List<HeartRateSample> =
            hrSamples.filter { it.timeSeconds * 1_000L in startMs until endMs }
        override suspend fun heartRateOriginCounts(startMs: Long, endMs: Long): Map<String, Int> =
            originCounts
        override suspend fun writeHeartRate(handle: SleepWritebackHandle, rows: List<JsonObject>) {
            hrBatchAttempts += rows.size
            check(!failHrWrite) { "Heart rate write was not confirmed (code=-8)" }
            check(rows.size <= hrWriteMaxBatch) { "Heart rate write was not confirmed (code=-8)" }
            check(hrFailAfterWritten < 0 || hrWritten.size < hrFailAfterWritten) {
                "Heart rate write was not confirmed (code=-8)"
            }
            hrWritten += rows
        }
        override suspend fun readCloudHeartRate(
            handle: SleepWritebackHandle,
            startSeconds: Long,
            endSeconds: Long,
        ): List<JsonObject> = server.protocol.readHeartRateRowsInWindow(startSeconds, endSeconds)
        override suspend fun isHeartRateBackfilled(accountId: String, dayStartSeconds: Long): Boolean =
            dayStartSeconds in hrBackfilledDays
        override suspend fun markHeartRateBackfilled(accountId: String, dayStartSeconds: Long) {
            hrBackfilledDays += dayStartSeconds
        }
        override suspend fun clearHeartRateBackfilled(accountId: String, dayStartSeconds: Long) {
            hrBackfilledDays -= dayStartSeconds
        }
        override fun sleepProtocol(handle: SleepWritebackHandle): MiSleepPilotProtocol = server.protocol
    }

    private fun hrSampleFor(day: Long, bpm: Int = 62): HeartRateSample {
        // A sample inside the session window (session ends day + 7200s).
        return HeartRateSample(day + 3_600, bpm)
    }

    @Test fun manualWritesNewestFiveAcrossWholeWindow() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        val env = FakeEnv(server, sessions, confirmed = true, hrSamples = sessions.mapIndexed { i, _ -> hrSampleFor(today - i * 86_400L) })
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(30, summary.windowDays)
        assertEquals(5, summary.newCount)
        assertEquals(0, summary.existingCount)
        assertEquals(0, summary.skippedCount)
        assertEquals(25, summary.remaining)
        assertEquals(null, summary.skipReason)
        // The 5 newest nights were written (raw rows for the 5 newest days).
        val writtenDays = server.raw.map { (it["time"] as JsonPrimitive).long }.toSet()
        for (offset in 0 until 5) {
            val day = today - offset * 86_400L
            val plan = assertNotNull(planMiSleepPilot(day, listOf(sessionFor(day))))
            assertTrue((plan.raw.single()["time"] as JsonPrimitive).long in writtenDays)
        }
        assertEquals(5, server.daily.size)
    }

    @Test fun scheduledCapIsThreeNewNights() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        val env = FakeEnv(server, sessions, confirmed = true)
        val summary = runSleepWriteback(env, isScheduled = true)
        assertEquals(3, summary.newCount)
        assertEquals(27, summary.remaining)
    }

    @Test fun existingAndConflictNightsDoNotConsumeQuota() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // The 3 newest nights are already the pilot's own (import-source rows + daily).
        for (offset in 0 until 3) {
            val day = today - offset * 86_400L
            val plan = assertNotNull(planMiSleepPilot(day, listOf(sessionFor(day))))
            server.raw += plan.raw
            server.daily += plan.daily
        }
        val env = FakeEnv(server, sessions, confirmed = true)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(3, summary.existingCount)
        assertEquals(5, summary.newCount)
        assertEquals(22, summary.remaining)
    }

    @Test fun realWatchNightsSkippedWithoutHeartRate() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // Newest night has a real Watch 5 row (different session, so not landed).
        val watchDay = today
        val watchRow = JsonObject(
            assertNotNull(planMiSleepPilot(watchDay, listOf(sessionFor(watchDay)))).raw.single() +
                mapOf("sid" to JsonPrimitive("900613507"), "time" to JsonPrimitive(watchDay + 3_600)),
        )
        server.raw += watchRow
        val env = FakeEnv(
            server, sessions, confirmed = true,
            hrSamples = sessions.mapIndexed { i, _ -> hrSampleFor(today - i * 86_400L) },
        )
        val summary = runSleepWriteback(env, isScheduled = false)
        assertTrue(summary.skippedCount >= 1)
        assertTrue(summary.skipDetails.any { it.contains("已有手表睡眠数据") && it.contains("900613507") })
        // The watch night was skipped, so no HR was written for it. Probe mode
        // (1000133) tries only the first eligible night; the rest skip.
        val hrDays = env.hrWritten.map { (it["time"] as JsonPrimitive).long }.toSet()
        assertTrue((watchDay + 3_600) !in hrDays)
        assertEquals(0, summary.hrCount)
        assertEquals(1, env.hrWritten.size)
        assertTrue(summary.detail.contains("探针轮跳过"))
    }

    @Test fun phoneOnlyNightWithDailyGoesAppend() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // Newest night: phone import rows + a daily (phone's own report) -> append path.
        val day = today
        val plan = assertNotNull(planMiSleepPilot(day, listOf(sessionFor(day))))
        val phoneRow = JsonObject(plan.raw.single() + ("sid" to JsonPrimitive("google_health_pixel_import")))
        val phoneDaily = JsonObject(plan.daily + ("sid" to JsonPrimitive("hlth.gen_108799103870997")))
        server.raw += phoneRow
        server.daily += phoneDaily
        val env = FakeEnv(server, sessions, confirmed = true, hrSamples = listOf(hrSampleFor(day)))
        val summary = runSleepWriteback(env, isScheduled = false)
        assertTrue(summary.newCount >= 1)
        // The append added the pilot's own import-source row beside the phone row.
        assertTrue(server.raw.any { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE })
        assertTrue(server.raw.any { (it["sid"] as? JsonPrimitive)?.content == "google_health_pixel_import" })
        // The phone daily was kept (append never replaces it).
        assertEquals(1, server.daily.count { (it["sid"] as? JsonPrimitive)?.content == "hlth.gen_108799103870997" })
        // Probe mode: the single sample is probe-written, not counted as a full night.
        assertEquals(0, summary.hrCount)
        assertTrue(summary.detail.contains("探针: 批1 成功"))
    }

    @Test fun unconfirmedStopsRoundAndReportsRemaining() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        val env = FakeEnv(server, sessions, confirmed = false)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals("试点未确认", summary.skipReason)
        assertEquals(0, summary.newCount)
        assertTrue(server.raw.isEmpty())
    }

    @Test fun heartRateOnlyAfterSleepVerifiedAndFailureIsPerNight() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        val env = FakeEnv(
            server, sessions, confirmed = true,
            hrSamples = (0 until 5).map { offset -> hrSampleFor(today - offset * 86_400L) },
            failHrWrite = true,
        )
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(5, summary.newCount)
        assertEquals(0, summary.hrCount)
        // Probe mode: only the first night is probed (and fails); the rest skip.
        assertEquals(1, summary.hrFailedCount)
        assertTrue(env.hrWritten.isEmpty())
        // The failure reason lands in the per-night detail and the summary.
        assertTrue(summary.detail.contains("心率 探针: 批1 code=-8"))
        assertTrue(summary.detail.contains("探针轮跳过"))
        assertTrue(summary.summaryText().contains("心率失败 1 晚"))
        assertEquals(1, summary.toLogWriteback().hrFailedCount)
    }


    @Test fun heartRateProbeTriesEachBatchSizeOnce() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 250 samples in the newest night only; the server rejects batches over 10.
        val samples = (0 until 250).map { HeartRateSample(today - 3_000 + it * 10L, 60) }
        val env = FakeEnv(
            server, sessions, confirmed = true,
            hrSamples = samples, hrWriteMaxBatch = 10,
        )
        val summary = runSleepWriteback(env, isScheduled = false)
        // Probe: 100/50/20 rejected, 10 accepted, then stop. No full night,
        // no flag, remaining rows untouched.
        assertEquals(0, summary.hrCount)
        assertEquals(0, summary.hrFailedCount)
        assertEquals(listOf(100, 50, 20, 10), env.hrBatchAttempts)
        assertEquals(10, env.hrWritten.size)
        assertTrue(summary.detail.contains("探针: 批100 code=-8, 批50 code=-8, 批20 code=-8, 批10 成功"))
        assertTrue(today !in env.hrBackfilledDays)
    }

    @Test fun heartRateFailureReportsStructureAgainstRealCloudRow() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // A real watch heart-rate row already in the cloud for the newest day.
        server.hrRows += buildJsonObject {
            put("key", "heart_rate")
            put("time", today + 3_600)
            put("value", "{\"time\":${today + 3_600},\"bpm\":231,\"timezone\":32,\"extra_field\":1}")
            put("zone_offset", 28_800)
            put("zone_name", "Asia/Shanghai")
            put("sid", "900613507")
            put("tag", "watch_tag")
            put("deleted", false)
        }
        val env = FakeEnv(
            server, sessions, confirmed = true,
            hrSamples = listOf(hrSampleFor(today)), failHrWrite = true,
        )
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, summary.hrFailedCount)
        assertTrue(summary.detail.contains("探针: 批1 code=-8（全部失败）"))
        assertTrue(summary.detail.contains("code=-8"))
        assertTrue(summary.detail.contains("云端真实行 sid=900613507"))
        assertTrue(summary.detail.contains("tag=watch_tag"))
        assertTrue(summary.detail.contains("extra_field"))
        assertTrue(summary.detail.contains("我们顶层["))
        assertTrue(summary.detail.contains("共1行"))
        // No bpm values or timestamps in the diagnostic.
        assertTrue(!summary.detail.contains("231"))
        assertTrue(today !in env.hrBackfilledDays)
    }

    @Test fun heartRatePartialCoverageProbesPendingRowsOnly() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 25 samples; 10 of them already landed as our rows (killed 1000132
        // round). 40% coverage must NOT count as done, and the probe must
        // not resend the landed timestamps.
        val samples = (0 until 25).map { HeartRateSample(today - 3_000 + it * 10L, 60) }
        val landedTimes = samples.take(10).map { it.timeSeconds }.toSet()
        for (t in landedTimes) {
            server.hrRows += buildJsonObject {
                put("key", "heart_rate")
                put("time", t)
                put("value", "{\"time\":$t,\"bpm\":60,\"timezone\":32}")
                put("zone_offset", 28_800)
                put("zone_name", "Asia/Shanghai")
                put("sid", PIXEL_IMPORT_SOURCE)
                put("deleted", false)
            }
        }
        val env = FakeEnv(
            server, sessions, confirmed = true,
            hrSamples = samples, hrWriteMaxBatch = 10,
        )
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, summary.hrCount)
        assertEquals(0, summary.hrFailedCount)
        assertTrue(summary.detail.contains("云端已有我们行 10/样本 25"))
        // Pending is 15 rows: probe tries 15 (rejected), then 10 (accepted).
        assertEquals(listOf(15, 10), env.hrBatchAttempts)
        val writtenTimes = env.hrWritten.map { (it["time"] as JsonPrimitive).long }.toSet()
        assertTrue(writtenTimes.none { it in landedTimes })
        assertTrue(today !in env.hrBackfilledDays)
    }

    @Test fun heartRateCoverageAtNinetyPercentMarksDoneWithoutProbe() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 24 of 25 samples already in the cloud as our rows: >=90% coverage
        // counts as done, marks the flag, and does not consume the probe.
        val samples = (0 until 25).map { HeartRateSample(today - 3_000 + it * 10L, 60) }
        for (sample in samples.take(24)) {
            server.hrRows += buildJsonObject {
                put("key", "heart_rate")
                put("time", sample.timeSeconds)
                put("value", "{\"time\":${sample.timeSeconds},\"bpm\":60,\"timezone\":32}")
                put("zone_offset", 28_800)
                put("zone_name", "Asia/Shanghai")
                put("sid", PIXEL_IMPORT_SOURCE)
                put("deleted", false)
            }
        }
        val env = FakeEnv(server, sessions, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, summary.hrFailedCount)
        assertTrue(env.hrBatchAttempts.isEmpty())
        assertTrue(summary.detail.contains("云端已有我们行 24/样本 25（覆盖率>=90%）"))
        assertTrue(today in env.hrBackfilledDays)
    }

    @Test fun heartRateNoSamplesReportsOriginCounts() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        val env = FakeEnv(
            server, sessions, confirmed = true,
            originCounts = mapOf("com.example.other" to 42),
        )
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(5, summary.newCount)
        assertEquals(0, summary.hrCount)
        assertEquals(0, summary.hrFailedCount)
        assertTrue(summary.detail.contains("心率 样本0（全来源: com.example.other=42）"))
    }

    @Test fun heartRateSecondRunReportsFlaggedSkip() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        val env = FakeEnv(
            server, sessions, confirmed = true,
            hrSamples = (0 until 5).map { offset -> hrSampleFor(today - offset * 86_400L) },
        )
        // Probe mode writes one night's single row without marking it, so a
        // second run sees 100% coverage for that night and marks it done.
        val first = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, first.hrCount)
        assertTrue(first.detail.contains("心率 探针: 批1 成功"))
        // Simulate the probe row landing in the cloud for the newest night.
        server.hrRows += env.hrWritten
        val second = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, second.hrCount)
        assertTrue(second.detail.contains("覆盖率>=90%"))
        val third = runSleepWriteback(env, isScheduled = false)
        assertTrue(third.detail.contains("心率 已标记跳过"))
    }

    @Test fun oldSyncLogJsonWithoutHrFailedCountStillDecodes() {
        val oldJson = """[{"timestampIso":"2026-12-07T11:19:29Z","trigger":"manual","outcome":"success","normalItems":[],"writeback":{"windowDays":30,"newCount":2,"existingCount":19,"skippedCount":9,"hrCount":0,"remaining":0,"skipDetails":[],"detail":"","autoConfirmed":false,"skipReason":null},"summary":"x"}]"""
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val entries = json.decodeFromString<List<SyncLogEntry>>(oldJson)
        assertEquals(1, entries.size)
        assertEquals(0, entries.single().writeback?.hrFailedCount)
    }

    @Test fun autoConfirmFromPilotRowsInWindow() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // An older night (4 days back) is already the pilot's own; newest nights are empty.
        // It must sit inside the main loop's reach: the loop stops after 5 new nights,
        // so a night 10 days back is never inspected and never counted as existing,
        // even though auto-confirm (which scans the whole window) would still find it.
        val day = today - 4 * 86_400L
        val plan = assertNotNull(planMiSleepPilot(day, listOf(sessionFor(day))))
        server.raw += plan.raw
        server.daily += plan.daily
        val env = FakeEnv(server, sessions, confirmed = false)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(null, summary.skipReason)
        assertTrue(summary.autoConfirmed)
        assertEquals(5, summary.newCount)
        assertTrue(summary.existingCount >= 1)
    }

    @Test fun notLoggedInAndNonCnAreSkipped() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        val noSession = FakeEnv(server, sessions, confirmed = true, active = false)
        assertEquals("未登录", runSleepWriteback(noSession, isScheduled = false).skipReason)
        // The fake handle carries the host; a non-CN host must be reported, not treated as logged in.
        val nonCnEnv = FakeEnv(server, sessions, confirmed = true)
        val nonCnHandle = FakeHandle(accountId, "api.io.mi.com")
        val envWithNonCn = object : SleepWritebackEnv by nonCnEnv {
            override suspend fun activeSession(): SleepWritebackHandle = nonCnHandle
        }
        assertEquals("非中国区账号", runSleepWriteback(envWithNonCn, isScheduled = false).skipReason)
        assertEquals(0, server.raw.size)
    }
}
