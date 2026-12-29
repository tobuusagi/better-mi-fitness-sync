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
        val dayHrBackfilledDays = mutableSetOf<Long>()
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
            // Landed rows reach the fake cloud, like the real server: the
            // full-day stage (and later rounds) must see them and dedup.
            server.hrRows += rows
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
        override suspend fun isDayHeartRateBackfilled(accountId: String, dayStartSeconds: Long): Boolean =
            dayStartSeconds in dayHrBackfilledDays
        override suspend fun markDayHeartRateBackfilled(accountId: String, dayStartSeconds: Long) {
            dayHrBackfilledDays += dayStartSeconds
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
        // The sleep stage skipped the watch night: hrCount counts only
        // the next five nights (the manual quota), one sample each. The
        // full-day stage is separate: it writes every day's sample
        // (25 days WROTE; the 5 sleep-written days read back as covered),
        // including the watch day's, because day occupancy is judged
        // from cloud heart-rate rows, not sleep rows.
        assertEquals(5, summary.hrCount)
        assertEquals(25, summary.dayHrCount)
        assertEquals(30, env.hrWritten.size)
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
        // The single sample is one minute bucket: written and counted.
        assertEquals(1, summary.hrCount)
        assertTrue(summary.detail.contains("已写1条（抽稀后共1条，批50）"))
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
        // Every night fails its own write; the round still completes.
        assertEquals(5, summary.hrFailedCount)
        assertTrue(env.hrWritten.isEmpty())
        // The failure reason lands in the per-night detail and the summary.
        assertTrue(summary.detail.contains("心率 写失败"))
        assertTrue(summary.detail.contains("code=-8"))
        assertTrue(summary.summaryText().contains("心率失败 5 晚"))
        assertEquals(5, summary.toLogWriteback().hrFailedCount)
    }


    @Test fun heartRateThinsToOneRowPerMinuteBucket() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 250 samples at 10s intervals in the newest night: 42 minute buckets.
        val samples = (0 until 250).map { HeartRateSample(today - 3_000 + it * 10L, 60) }
        val env = FakeEnv(server, sessions, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, summary.hrCount)
        assertEquals(0, summary.hrFailedCount)
        // One batch holding the first sample of each minute bucket.
        val expected = samples.groupBy { it.timeSeconds / 60 }.values.map { it.first().timeSeconds }
        assertEquals(42, expected.size)
        assertEquals(listOf(42), env.hrBatchAttempts)
        assertEquals(expected, env.hrWritten.map { (it["time"] as JsonPrimitive).long })
        assertTrue(summary.detail.contains("已写42条（抽稀后共42条，批50）"))
        assertTrue(today in env.hrBackfilledDays)
    }

    @Test fun heartRateWritesInBatchesOfFifty() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 130 samples at 70s intervals: 130 distinct minute buckets.
        val samples = (0 until 130).map { HeartRateSample(today - 3_000 + it * 70L, 60) }
        val env = FakeEnv(server, sessions, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, summary.hrCount)
        assertEquals(0, summary.hrFailedCount)
        assertEquals(listOf(50, 50, 30), env.hrBatchAttempts)
        assertEquals(130, env.hrWritten.size)
        assertTrue(summary.detail.contains("已写130条（抽稀后共130条，批50）"))
        assertTrue(today in env.hrBackfilledDays)
    }

    @Test fun heartRateBatchFailureLeavesNightUnmarkedAndNextRunResumes() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 130 targets; the server starts rejecting once 60 rows are in, so
        // the third batch (50/50/30) fails after 100 rows landed.
        val samples = (0 until 130).map { HeartRateSample(today - 3_000 + it * 70L, 60) }
        val env = FakeEnv(
            server, sessions, confirmed = true,
            hrSamples = samples, hrFailAfterWritten = 60,
        )
        val first = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, first.hrCount)
        assertEquals(1, first.hrFailedCount)
        assertEquals(100, env.hrWritten.size)
        assertTrue(first.detail.contains("已写100/130条"))
        assertTrue(today !in env.hrBackfilledDays)
        // The landed rows are already in the fake cloud (writeHeartRate
        // lands them); the day stage's extra attempt also failed, counted
        // separately. The next round writes only the 30 missing buckets
        // and then marks the night.
        assertEquals(1, first.dayHrFailedCount)
        env.hrFailAfterWritten = -1
        val second = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, second.hrCount)
        assertEquals(0, second.hrFailedCount)
        // Attempts: run 1 sleep 50/50/30(fail) + day stage 30(fail);
        // run 2 sleep 30 (success), day stage fully covered, no attempt.
        assertEquals(listOf(50, 50, 30, 30, 30), env.hrBatchAttempts)
        assertEquals(130, env.hrWritten.size)
        assertTrue(second.detail.contains("云端已有我们行 100/目标 130 分钟"))
        assertTrue(second.detail.contains("已写30条（抽稀后共130条，批50）"))
        assertTrue(today in env.hrBackfilledDays)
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
        assertTrue(summary.detail.contains("心率 写失败"))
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

    @Test fun heartRatePartialCoverageWritesPendingBucketsOnly() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 25 samples in distinct minute buckets (70s apart); 10 buckets
        // already landed as our rows (killed 1000132 round). 40% coverage
        // must NOT count as done, and the landed buckets must not resend.
        val samples = (0 until 25).map { HeartRateSample(today - 3_000 + it * 70L, 60) }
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
        val env = FakeEnv(server, sessions, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, summary.hrCount)
        assertEquals(0, summary.hrFailedCount)
        assertTrue(summary.detail.contains("云端已有我们行 10/目标 25 分钟"))
        // Only the 15 missing buckets are written, in one batch.
        assertEquals(listOf(15), env.hrBatchAttempts)
        val writtenTimes = env.hrWritten.map { (it["time"] as JsonPrimitive).long }.toSet()
        assertTrue(writtenTimes.none { it in landedTimes })
        assertEquals(15, writtenTimes.size)
        assertTrue(today in env.hrBackfilledDays)
    }

    @Test fun heartRateCoverageAtNinetyPercentByBucketMarksDone() = runBlocking {
        val server = FakeServer()
        val sessions = sessionsFor(30)
        // 24 of 25 minute buckets already hold one of our cloud rows, but
        // at a different second inside the bucket (+5s): bucket coverage
        // >=90% counts as done and marks the flag without any write.
        val samples = (0 until 25).map { HeartRateSample(today - 3_000 + it * 70L, 60) }
        for (sample in samples.take(24)) {
            val t = sample.timeSeconds + 5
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
        val env = FakeEnv(server, sessions, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, summary.hrFailedCount)
        assertTrue(env.hrBatchAttempts.isEmpty())
        assertTrue(summary.detail.contains("云端已有我们行 24/目标 25 分钟（覆盖率>=90%）"))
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
        // The first run writes each night's single bucket and marks it;
        // the second run reports the flag skip for those nights.
        val first = runSleepWriteback(env, isScheduled = false)
        assertEquals(5, first.hrCount)
        assertTrue(first.detail.contains("心率 已写1条（抽稀后共1条，批50）"))
        val second = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, second.hrCount)
        assertTrue(second.detail.contains("心率 已标记跳过"))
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

    private fun cloudHrRow(time: Long, sid: String): JsonObject = buildJsonObject {
        put("key", "heart_rate")
        put("time", time)
        put("value", "{\"time\":$time,\"bpm\":60,\"timezone\":32}")
        put("zone_offset", 28_800)
        put("zone_name", "Asia/Shanghai")
        put("sid", sid)
        put("deleted", false)
    }

    @Test fun dayStageWritesDayWithoutSleepSession() = runBlocking {
        val server = FakeServer()
        // Sessions today and two days ago; yesterday has none. Yesterday
        // still gets its full-day heart rate from the day stage.
        val gapDay = today - 86_400L
        val sessions = listOf(sessionFor(today), sessionFor(today - 2 * 86_400L))
        val samples = (0 until 3).map { HeartRateSample(gapDay + 36_000 + it * 70L, 61) }
        val env = FakeEnv(server, sessions, rangeDays = 3, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, summary.dayHrCount)
        assertEquals(0, summary.dayHrFailedCount)
        assertEquals(3, summary.dayHrDays)
        assertEquals(samples.map { it.timeSeconds }, env.hrWritten.map { (it["time"] as JsonPrimitive).long })
        assertTrue(gapDay in env.dayHrBackfilledDays)
        assertTrue(summary.detail.contains("全天心率 已写3条（目标3分钟，手表占0分钟跳过，云端已有0分钟"))
        // The sleep stage never saw the gap day's samples (outside any
        // session window and no session that day).
        assertEquals(0, summary.hrCount)
    }

    @Test fun dayStageSkipsWatchOccupiedMinutes() = runBlocking {
        val server = FakeServer()
        val day = today - 86_400L
        val sessions = sessionsFor(3)
        // 10 targets 70s apart on the gap day; a Watch 5 already holds
        // the first 4 minute buckets in the cloud.
        val samples = (0 until 10).map { HeartRateSample(day + 36_000 + it * 70L, 61) }
        for (sample in samples.take(4)) {
            server.hrRows += cloudHrRow(sample.timeSeconds, "900613507")
        }
        val env = FakeEnv(server, sessions, rangeDays = 3, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, summary.dayHrCount)
        val writtenTimes = env.hrWritten.map { (it["time"] as JsonPrimitive).long }
        assertEquals(samples.drop(4).map { it.timeSeconds }, writtenTimes)
        assertTrue(summary.detail.contains("手表占4分钟跳过"))
        assertTrue(day in env.dayHrBackfilledDays)
    }

    @Test fun dayStageGenRowsDoNotOccupyMinutes() = runBlocking {
        val server = FakeServer()
        val day = today - 86_400L
        val sessions = sessionsFor(3)
        // Phone (hlth.gen_) rows sit in the same buckets as all targets;
        // they carry no per-minute heart-rate series, so the day stage
        // still writes every target and notes the gen rows separately.
        val samples = (0 until 3).map { HeartRateSample(day + 36_000 + it * 70L, 61) }
        for (sample in samples) {
            server.hrRows += cloudHrRow(sample.timeSeconds, "hlth.gen_108799103870997")
        }
        val env = FakeEnv(server, sessions, rangeDays = 3, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, summary.dayHrCount)
        assertEquals(samples.map { it.timeSeconds }, env.hrWritten.map { (it["time"] as JsonPrimitive).long })
        assertTrue(summary.detail.contains("gen行占3分钟（不算占用）"))
        assertTrue(day in env.dayHrBackfilledDays)
    }

    @Test fun dayAndSleepFlagsAreIndependent() = runBlocking {
        val server = FakeServer()
        val day = today - 86_400L
        val sessions = sessionsFor(3)
        val samples = listOf(hrSampleFor(day), HeartRateSample(day + 36_000, 61))
        val env = FakeEnv(server, sessions, rangeDays = 3, confirmed = true, hrSamples = samples)
        // Sleep flag pre-set for the gap day: the sleep stage skips, the
        // day stage still writes both of the day's buckets.
        env.hrBackfilledDays += day
        val summary = runSleepWriteback(env, isScheduled = false)
        assertTrue(summary.detail.contains("心率 已标记跳过"))
        assertEquals(1, summary.dayHrCount)
        assertTrue(day in env.dayHrBackfilledDays)
        // Second run: the day flag now skips the day stage too.
        val writtenBefore = env.hrWritten.size
        val second = runSleepWriteback(env, isScheduled = false)
        assertTrue(second.detail.contains("全天心率 已标记跳过"))
        assertEquals(writtenBefore, env.hrWritten.size)
    }

    @Test fun dayCoverageDenominatorExcludesWatchBuckets() = runBlocking {
        val server = FakeServer()
        val day = today - 86_400L
        val sessions = sessionsFor(3)
        // 10 targets: a watch holds 5 buckets, our rows hold the other
        // 5. Against the full 10 that is 50%, but the denominator
        // excludes watch buckets, so coverage is 100% and the day
        // completes with no write.
        val samples = (0 until 10).map { HeartRateSample(day + 36_000 + it * 70L, 61) }
        for (sample in samples.take(5)) {
            server.hrRows += cloudHrRow(sample.timeSeconds, "900613507")
        }
        for (sample in samples.drop(5)) {
            server.hrRows += cloudHrRow(sample.timeSeconds, PIXEL_IMPORT_SOURCE)
        }
        val env = FakeEnv(server, sessions, rangeDays = 3, confirmed = true, hrSamples = samples)
        val summary = runSleepWriteback(env, isScheduled = false)
        assertEquals(0, summary.dayHrCount)
        assertEquals(0, summary.dayHrFailedCount)
        assertTrue(env.hrWritten.isEmpty())
        assertTrue(summary.detail.contains("全天心率 目标10分钟，手表占5分钟跳过，云端已有5分钟（覆盖率>=90%）"))
        assertTrue(day in env.dayHrBackfilledDays)
    }

    @Test fun dayBatchFailureDoesNotMarkAndNextRunResumes() = runBlocking {
        val server = FakeServer()
        val gapDay = today - 86_400L
        val sessions = listOf(sessionFor(today), sessionFor(today - 2 * 86_400L))
        val samples = (0 until 3).map { HeartRateSample(gapDay + 36_000 + it * 70L, 61) }
        val env = FakeEnv(
            server, sessions, rangeDays = 3, confirmed = true,
            hrSamples = samples, failHrWrite = true,
        )
        val first = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, first.dayHrFailedCount)
        assertEquals(0, first.dayHrCount)
        assertTrue(first.detail.contains("全天心率 写失败"))
        assertTrue(gapDay !in env.dayHrBackfilledDays)
        env.failHrWrite = false
        val second = runSleepWriteback(env, isScheduled = false)
        assertEquals(1, second.dayHrCount)
        assertEquals(0, second.dayHrFailedCount)
        assertEquals(samples.map { it.timeSeconds }, env.hrWritten.map { (it["time"] as JsonPrimitive).long })
        assertTrue(gapDay in env.dayHrBackfilledDays)
    }
}
