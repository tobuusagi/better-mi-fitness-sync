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
import com.bettermifitness.sync.health.miSleepRowFingerprint
import com.bettermifitness.sync.health.planMiSleepPilot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class SleepOverwriteTest {
    private val today = miSleepCnDayStart(Clock.System.now().epochSeconds)
    private val accountId = "test-account"

    private fun sessionFor(day: Long, reversed: Boolean = false): PixelSleepSession {
        val start = (day - 3_600) * 1_000
        val half = (day + 3_600) * 1_000
        val end = (day + 7_200) * 1_000
        // Correct: LIGHT then DEEP. Reversed (the old 1000124 write): DEEP then LIGHT.
        val stages = if (reversed) {
            listOf(PixelSleepStage(start, half, 5), PixelSleepStage(half, end, 4))
        } else {
            listOf(PixelSleepStage(start, half, 4), PixelSleepStage(half, end, 5))
        }
        return PixelSleepSession(FITBIT_SOURCE_PACKAGE, start, end, 28_800, 28_800, stages, end)
    }

    private fun planFor(day: Long, reversed: Boolean = false): MiSleepPilotPlan =
        planMiSleepPilot(day, listOf(sessionFor(day, reversed))) ?: error("plan must build")

    private class MemoryLedger : MiSleepPilotLedger {
        val days = mutableSetOf<Long>()
        override suspend fun reserve(dayStartSeconds: Long) = days.add(dayStartSeconds)
        override suspend fun wasReserved(dayStartSeconds: Long) = dayStartSeconds in days
        override suspend fun clearReservation(dayStartSeconds: Long) {
            days.remove(dayStartSeconds)
        }
    }

    /**
     * Fake server. A tombstone post replaces the live row it names when
     * honorTombstones is true (the mechanism under test); when false the
     * tombstone is appended and the old row stays live, so the safety flow
     * must stop at the verify step.
     */
    private class FakeServer(var honorTombstones: Boolean = true) {
        val writes = mutableListOf<String>()
        val raw = mutableListOf<JsonObject>()
        val daily = mutableListOf<JsonObject>()
        val hrRows = mutableListOf<JsonObject>()

        private fun sameIdentity(a: JsonObject, b: JsonObject): Boolean {
            fun field(row: JsonObject, key: String) = (row[key] as? JsonPrimitive)?.content
            fun time(row: JsonObject) = (row["time"] as? JsonPrimitive)?.longOrNull
            return field(a, "key") == field(b, "key") && time(a) == time(b) && field(a, "sid") == field(b, "sid")
        }

        fun applyPost(rows: List<JsonObject>, aggregate: Boolean) {
            for (row in rows) {
                val key = (row["key"] as? JsonPrimitive)?.content
                val target = when {
                    aggregate -> daily
                    key == "heart_rate" -> hrRows
                    else -> raw
                }
                val deleted = (row["deleted"] as? JsonPrimitive)?.content == "true"
                if (deleted && honorTombstones) {
                    val idx = target.indexOfFirst { sameIdentity(it, row) }
                    if (idx >= 0) target[idx] = row else target += row
                } else {
                    target += row
                }
            }
        }

        val protocol = MiSleepPilotProtocol("test-phone") { request ->
            val route = request.path.substringAfterLast('/')
            if (route.startsWith("up_")) {
                writes += route
                val rows = (request.payload["data_list"] as List<*>).map { it as JsonObject }
                applyPost(rows, aggregate = route == "up_aggregated_fitness_data")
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
        var hrSamples: List<HeartRateSample> = emptyList(),
        var active: Boolean = true,
        var host: String = "hlth.io.mi.com",
        var failLiveHrWrite: Boolean = false,
    ) : SleepWritebackEnv {
        val ledger = MemoryLedger()
        val hrWritten = mutableListOf<JsonObject>()
        val hrBackfilledDays = mutableSetOf<Long>()
        val handle = FakeHandle(accountId, host)
        override suspend fun loadArchiveSessions(): List<PixelSleepSession> = emptyList()
        override suspend fun activeSession(): SleepWritebackHandle? = if (active) handle else null
        override suspend fun syncRangeDays(): Int = 30
        override suspend fun isPilotConfirmed(accountId: String): Boolean = true
        override suspend fun confirmPilot(accountId: String) {}
        override fun pilotLedger(accountId: String): MiSleepPilotLedger = ledger
        override suspend fun readHeartRate(startMs: Long, endMs: Long): List<HeartRateSample> =
            hrSamples.filter { it.timeSeconds * 1_000L in startMs until endMs }
        override suspend fun writeHeartRate(handle: SleepWritebackHandle, rows: List<JsonObject>) {
            val live = rows.any { (it["deleted"] as? JsonPrimitive)?.content != "true" }
            check(!(failLiveHrWrite && live)) { "Simulated live heart rate write failure" }
            hrWritten += rows
            server.applyPost(rows, aggregate = false)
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

    private fun liveRows(rows: List<JsonObject>): List<JsonObject> = rows.filter(::isLiveCloudRow)

    private fun seedWrongDay(server: FakeServer, day: Long, hrBpm: Int = 70) {
        val oldPlan = planFor(day, reversed = true)
        server.raw += oldPlan.raw
        server.daily += oldPlan.daily
        server.hrRows += miVitalRow(day + 3_600, hrBpm)
    }

    @Test fun tombstonePayloadKeepsClientFieldsAndSetsDeleted() {
        val original = JsonObject(
            planFor(today).raw.single() +
                ("server_id" to JsonPrimitive("srv-1")) +
                ("deleted" to JsonPrimitive(false)),
        )
        val tombstone = miSleepTombstoneRow(original)
        assertEquals(JsonPrimitive(true), tombstone["deleted"])
        assertEquals(original["key"], tombstone["key"])
        assertEquals(original["time"], tombstone["time"])
        assertEquals(original["value"], tombstone["value"])
        assertEquals(original["sid"], tombstone["sid"])
        assertNull(tombstone["server_id"])
        val dailyTombstone = miSleepTombstoneRow(planFor(today).daily)
        assertEquals(JsonPrimitive(true), dailyTombstone["deleted"])
        assertEquals("daily_report", (dailyTombstone["tag"] as JsonPrimitive).content)
        assertEquals(planFor(today).daily["value"], dailyTombstone["value"])
    }

    @Test fun overwriteReplacesWrongDayAndVerifies() = runBlocking {
        val server = FakeServer()
        val day = today
        seedWrongDay(server, day)
        val env = FakeEnv(server, hrSamples = listOf(HeartRateSample(day + 3_600, 62)))
        val plan = planFor(day)
        val result = runSleepOverwriteDay(env, plan, listOf(sessionFor(day)))
        assertEquals(SleepOverwriteOutcome.VERIFIED, result.outcome)
        assertEquals(1, result.tombstonedSleep)
        assertEquals(1, result.tombstonedDaily)
        assertEquals(1, result.tombstonedHr)
        assertTrue(result.wroteSleep)
        assertEquals(1, result.wroteHr)
        // The old (reversed) rows are gone; only the corrected rows are live.
        val liveRaw = liveRows(server.raw)
        assertEquals(1, liveRaw.size)
        assertEquals(miSleepRowFingerprint(plan.raw.single()), miSleepRowFingerprint(liveRaw.single()))
        assertEquals(PIXEL_IMPORT_SOURCE, (liveRaw.single()["sid"] as JsonPrimitive).content)
        val liveDaily = liveRows(server.daily)
        assertEquals(1, liveDaily.size)
        assertEquals(plan.daily["value"], liveDaily.single()["value"])
        val liveHr = liveRows(server.hrRows)
        assertEquals(1, liveHr.size)
        assertEquals("62", liveHr.single().let {
            kotlinx.serialization.json.Json.parseToJsonElement(
                (it["value"] as JsonPrimitive).content,
            ).jsonObject.getValue("bpm").jsonPrimitive.content
        })
        // Steps ran in order: read -> tombstone -> verify -> write -> heart rate.
        val text = result.steps.joinToString("\n")
        val order = listOf("第 1 步", "第 2 步", "第 3 步", "第 4 步", "第 5 步")
            .map { text.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order.zipWithNext().all { (a, b) -> a < b })
        assertTrue(result.summaryText().contains("覆盖完成"))
    }

    @Test fun overwriteStopsWhenServerIgnoresTombstone() = runBlocking {
        val server = FakeServer(honorTombstones = false)
        val day = today
        seedWrongDay(server, day)
        val env = FakeEnv(server, hrSamples = listOf(HeartRateSample(day + 3_600, 62)))
        val plan = planFor(day)
        val result = runSleepOverwriteDay(env, plan, listOf(sessionFor(day)))
        assertEquals(SleepOverwriteOutcome.VERIFY_FAILED, result.outcome)
        assertTrue(!result.wroteSleep)
        assertEquals(0, result.wroteHr)
        // No new sleep rows were written; the old row is still live.
        assertTrue(server.raw.none { miSleepRowFingerprint(it) == miSleepRowFingerprint(plan.raw.single()) })
        assertEquals(1, liveRows(server.raw).size)
        assertTrue(result.steps.any { it.contains("仍有旧行存活") })
    }

    @Test fun overwriteIsIdempotentOnRetry() = runBlocking {
        val server = FakeServer()
        val day = today
        seedWrongDay(server, day)
        val env = FakeEnv(server, hrSamples = listOf(HeartRateSample(day + 3_600, 62)))
        val plan = planFor(day)
        val first = runSleepOverwriteDay(env, plan, listOf(sessionFor(day)))
        assertEquals(SleepOverwriteOutcome.VERIFIED, first.outcome)
        val rawSize = server.raw.size
        val dailySize = server.daily.size
        val hrSize = server.hrRows.size
        val writes = server.writes.size
        val second = runSleepOverwriteDay(env, plan, listOf(sessionFor(day)))
        assertEquals(SleepOverwriteOutcome.ALREADY_DONE, second.outcome)
        assertTrue(!second.wroteSleep)
        assertEquals(0, second.wroteHr)
        assertEquals(rawSize, server.raw.size)
        assertEquals(dailySize, server.daily.size)
        assertEquals(hrSize, server.hrRows.size)
        assertEquals(writes, server.writes.size)
    }

    @Test fun overwriteWithEmptyDayReportsNoOldData() = runBlocking {
        val server = FakeServer()
        val env = FakeEnv(server, hrSamples = listOf(HeartRateSample(today + 3_600, 62)))
        val result = runSleepOverwriteDay(env, planFor(today), listOf(sessionFor(today)))
        assertEquals(SleepOverwriteOutcome.NO_OLD_DATA, result.outcome)
        assertTrue(server.writes.isEmpty())
        assertTrue(server.raw.isEmpty() && server.daily.isEmpty() && server.hrRows.isEmpty())
    }

    @Test fun overwriteOnlyTouchesTheSelectedDay() = runBlocking {
        val server = FakeServer()
        val dayA = today
        val dayB = today - 86_400L
        seedWrongDay(server, dayA)
        seedWrongDay(server, dayB)
        val oldPlanB = planFor(dayB, reversed = true)
        val env = FakeEnv(server, hrSamples = listOf(HeartRateSample(dayA + 3_600, 62)))
        val result = runSleepOverwriteDay(env, planFor(dayA), listOf(sessionFor(dayA)))
        assertEquals(SleepOverwriteOutcome.VERIFIED, result.outcome)
        // Day B's old rows are untouched and still live.
        val liveB = liveRows(server.raw).filter { (it["time"] as JsonPrimitive).long == dayB + 7_200 }
        assertEquals(1, liveB.size)
        assertEquals(miSleepRowFingerprint(oldPlanB.raw.single()), miSleepRowFingerprint(liveB.single()))
        val liveDailyB = liveRows(server.daily).filter { (it["time"] as JsonPrimitive).long == dayB }
        assertEquals(1, liveDailyB.size)
        assertEquals(oldPlanB.daily["value"], liveDailyB.single()["value"])
        // No tombstone was posted for day B (all tombstoned rows are in day A).
        val tombstonedTimes = server.raw.filter { (it["deleted"] as? JsonPrimitive)?.content == "true" }
            .map { (it["time"] as JsonPrimitive).long }
        assertTrue(tombstonedTimes.all { it in dayA until dayA + 86_400 })
    }

    @Test fun overwriteTombstonesPhoneRowsAndDailyToo() = runBlocking {
        val server = FakeServer()
        val day = today
        val oldPlan = planFor(day, reversed = true)
        server.raw += JsonObject(oldPlan.raw.single() + ("sid" to JsonPrimitive("google_health_pixel_import")))
        server.daily += JsonObject(oldPlan.daily + ("sid" to JsonPrimitive("hlth.gen_108799103870997")))
        server.hrRows += JsonObject(miVitalRow(day + 3_600, 70) + ("sid" to JsonPrimitive("google_health_pixel_import")))
        val env = FakeEnv(server, hrSamples = listOf(HeartRateSample(day + 3_600, 62)))
        val plan = planFor(day)
        val result = runSleepOverwriteDay(env, plan, listOf(sessionFor(day)))
        assertEquals(SleepOverwriteOutcome.VERIFIED, result.outcome)
        assertEquals(1, result.tombstonedSleep)
        assertEquals(1, result.tombstonedDaily)
        assertEquals(1, result.tombstonedHr)
        // No phone row is live any more; the new import-source rows are the only live ones.
        assertTrue(liveRows(server.raw).all { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE })
        assertTrue(liveRows(server.daily).all { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE })
        assertTrue(liveRows(server.hrRows).all { (it["sid"] as? JsonPrimitive)?.content == PIXEL_IMPORT_SOURCE })
        assertEquals(1, liveRows(server.raw).size)
        assertEquals(1, liveRows(server.daily).size)
        assertEquals(1, liveRows(server.hrRows).size)
    }

    @Test fun hrWriteFailureReportsHrFailedButSleepDone() = runBlocking {
        val server = FakeServer()
        val day = today
        seedWrongDay(server, day)
        val env = FakeEnv(
            server,
            hrSamples = listOf(HeartRateSample(day + 3_600, 62)),
            failLiveHrWrite = true,
        )
        val plan = planFor(day)
        val result = runSleepOverwriteDay(env, plan, listOf(sessionFor(day)))
        assertEquals(SleepOverwriteOutcome.HR_FAILED, result.outcome)
        assertTrue(result.wroteSleep)
        assertEquals(0, result.wroteHr)
        // Sleep was overwritten and verified; the new heart-rate row was not written.
        assertEquals(1, liveRows(server.raw).size)
        assertEquals(miSleepRowFingerprint(plan.raw.single()), miSleepRowFingerprint(liveRows(server.raw).single()))
        assertTrue(liveRows(server.hrRows).isEmpty())
        assertTrue(result.steps.any { it.startsWith("第 5 步") })
    }

    @Test fun overwriteSkipsHeartRateWhenNoSamples() = runBlocking {
        val server = FakeServer()
        val day = today
        seedWrongDay(server, day)
        val env = FakeEnv(server, hrSamples = emptyList())
        val plan = planFor(day)
        val result = runSleepOverwriteDay(env, plan, listOf(sessionFor(day)))
        assertEquals(SleepOverwriteOutcome.VERIFIED, result.outcome)
        assertTrue(result.wroteSleep)
        assertEquals(0, result.wroteHr)
        // The old heart-rate row was NOT deleted: there is nothing to replace it with.
        assertEquals(1, liveRows(server.hrRows).size)
        assertEquals(0, result.tombstonedHr)
        assertTrue(result.steps.any { it.contains("跳过心率") })
    }

    @Test fun notLoggedInAndNonCnAreSkipped() = runBlocking {
        val server = FakeServer()
        seedWrongDay(server, today)
        val noSession = FakeEnv(server, hrSamples = listOf(HeartRateSample(today + 3_600, 62)), active = false)
        assertEquals(
            SleepOverwriteOutcome.NOT_LOGGED_IN,
            runSleepOverwriteDay(noSession, planFor(today), listOf(sessionFor(today))).outcome,
        )
        val nonCnEnv = FakeEnv(server, hrSamples = listOf(HeartRateSample(today + 3_600, 62)), host = "api.io.mi.com")
        assertEquals(
            SleepOverwriteOutcome.NOT_CN,
            runSleepOverwriteDay(nonCnEnv, planFor(today), listOf(sessionFor(today))).outcome,
        )
        assertTrue(server.writes.isEmpty())
    }
}
