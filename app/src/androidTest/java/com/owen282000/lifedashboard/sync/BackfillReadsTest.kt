package com.owen282000.lifedashboard.sync

import android.os.RemoteException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.response.ReadRecordsResponse
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.owen282000.lifedashboard.AppInFront
import com.owen282000.lifedashboard.BackfillFailure
import com.owen282000.lifedashboard.BackfillJob
import com.owen282000.lifedashboard.BackfillJobStore
import com.owen282000.lifedashboard.BackfillRun
import com.owen282000.lifedashboard.DeletionTracking
import com.owen282000.lifedashboard.HealthConnectManager
import com.owen282000.lifedashboard.HealthDataType
import com.owen282000.lifedashboard.HealthSyncManager
import com.owen282000.lifedashboard.PreferencesManager
import com.owen282000.lifedashboard.SeriesResolution
import com.owen282000.lifedashboard.harness.AppStateRule
import com.owen282000.lifedashboard.harness.Conservation
import com.owen282000.lifedashboard.harness.CountingHealthConnectClient
import com.owen282000.lifedashboard.harness.HcCall
import com.owen282000.lifedashboard.harness.HcCalls
import com.owen282000.lifedashboard.harness.HcFixture
import com.owen282000.lifedashboard.harness.Receiver
import com.owen282000.lifedashboard.harness.TestSetup
import com.owen282000.lifedashboard.harness.Witness
import com.owen282000.lifedashboard.harness.arr
import com.owen282000.lifedashboard.harness.num
import com.owen282000.lifedashboard.harness.obj
import com.owen282000.lifedashboard.harness.str
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * What a backfill costs in Health Connect's read quota (issue #303), and that the calls it saves
 * change nothing in what arrives: every window is compared with what Health Connect itself
 * returns for exactly that window.
 */
@RunWith(AndroidJUnit4::class)
class BackfillReadsTest {

    private val receiver = Receiver()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(receiver).around(AppStateRule()).around(Witness.Rule(receiver))

    private val context = TestSetup.context
    private val fixture = HcFixture(context)

    private val end: Instant = Instant.ofEpochSecond(Instant.now().epochSecond)
    private fun before(hours: Long, minutes: Long = 0): Instant = end.minus(Duration.ofHours(hours)).minus(Duration.ofMinutes(minutes))

    /** The calls that cost quota: every readRecords page and every aggregate. */
    private fun quotaCalls(): Int = HcCalls.snapshot().filterKeys { it in costsQuota }.values.sum()

    /**
     * [windows] 72-hour windows in the shape of the issue: 13 types with records, distance over
     * its cap of 200 in every window. A night and a run cross a window bound, and records lie
     * exactly on one.
     */
    private fun seed(windows: Int): Int {
        val records = mutableListOf<Record>()
        for (w in 0 until windows) {
            val from = 72L * (w + 1)
            for (i in 0 until 230) {
                val at = before(from).plusSeconds(18L * 60 * i)
                records += fixture.distance(40.0 + i, at, at.plusSeconds(300))
            }
            for (h in 0 until 72L) {
                val at = before(from - h)
                records += fixture.steps(100 + h, at, at.plusSeconds(900))
                records += fixture.activeCalories(5.0 + h, at, at.plusSeconds(900))
                records += fixture.calorieMinute(at)
                records += fixture.heartRate(List(6) { at.plusSeconds(60L * it) to 60L + h % 40 })
            }
            for (d in 0 until 3L) {
                val day = from - 24 * d
                records += fixture.weight(80.0 + d, before(day - 7))
                records += fixture.bodyFat(20.0 + d, before(day - 7))
                records += fixture.restingHeartRate(50 + d, before(day - 8))
                records += fixture.floorsClimbed(3.0, before(day - 9), before(day - 9).plusSeconds(120))
                records += fixture.elevationGained(9.0, before(day - 9), before(day - 9).plusSeconds(120))
                // The first night of a window starts four hours before its bound.
                val night = if (d == 0L) before(day + 4) else before(day - 2)
                records += fixture.sleep(night, night.plusSeconds(8 * 3600), listOf(Triple(night, night.plusSeconds(3600), SleepSessionRecord.STAGE_TYPE_DEEP)))
            }
            // One run across the bound, on every other window.
            if (w % 2 == 1) {
                records += fixture.run(before(from, 20), before(from).plusSeconds(1200))
                records += fixture.speed(List(5) { before(from, 10).plusSeconds(60L * it) to 3.0 })
            }
        }
        fixture.insertInBatches(records, 1000)
        return records.size
    }

    /** The ids Health Connect returns for [type] between [from] and [to], asked for exactly that range. */
    private fun idsIn(type: HealthDataType, from: Instant, to: Instant): Set<String> = runBlocking {
        val ids = mutableSetOf<String>()
        var token: String? = null
        do {
            val page = fixture.client.readRecords(ReadRecordsRequest(type.recordClass, TimeRangeFilter.between(from, to), pageToken = token))
            ids += page.records.map { it.metadata.id }
            token = page.pageToken
        } while (!token.isNullOrEmpty())
        ids
    }

    private fun recordIds(payload: JsonObject, type: HealthDataType): List<String> =
        payload.arr(DeletionTracking.payloadKey(type)).orEmpty().map { (it as JsonObject).str("uuid")!!.substringBefore('#') }.distinct()

    /** Every window of [job] in [posts] holds exactly the records and the daily totals Health Connect has for it. */
    private fun assertWindowsMatchHealthConnect(job: BackfillJob, posts: List<JsonObject>, withRecords: Set<HealthDataType>) = runBlocking {
        val byWindow = posts.groupBy { it.str("window_start")!! }
        assertEquals("every window arrived", job.windowCount, byWindow.size)
        val plain = HealthConnectManager(context)
        val zone = ZoneId.systemDefault()
        for (index in 0 until job.windowCount) {
            val (from, to) = job.window(index)
            val chunks = byWindow.getValue(from.toString())
            assertTrue("window $index ends where it always did", chunks.all { it.str("window_end") == to.toString() })
            assertEquals("window $index is complete on its last payload only", List(chunks.size - 1) { "false" } + "true", chunks.map { it.num("window_complete") })
            assertEquals(
                "window $index names every enabled type as read",
                job.types.map { it.lowercase() }.toSet(),
                chunks.first().obj("_diagnostics")!!.keys
            )
            for (type in HealthDataType.entries.filter { it.name in job.types }) {
                val delivered = chunks.flatMap { recordIds(it, type) }
                assertEquals("window $index has no $type twice", delivered.distinct().size, delivered.size)
                val expected = if (type in withRecords) idsIn(type, from, to) else emptySet()
                assertEquals("window $index, $type", expected, delivered.toSet())
            }
            val totals = plain.readDailyTotalsBetween(
                from.atZone(zone).toLocalDate().atStartOfDay(),
                to.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(),
                HealthDataType.entries.filter { it.name in job.types }.toSet()
            )
            val expected = JsonArray(totals.map { it.toJson() })
            chunks.forEach { assertEquals("window $index, daily totals", expected, it.arr("daily_totals")) }
        }
    }

    /**
     * The reporter's job in small: all 41 types on, 13 with records, distance over its cap in
     * every window. Red before the fix: 10 windows cost 434 calls, 43 each and one per workout.
     */
    @Test
    fun aLongBackfillDoesNotReadEveryTypeForEveryWindow() = runBlocking {
        val types = HealthDataType.entries.toSet()
        TestSetup.health(receiver, types)
        val windows = 10
        val seeded = seed(windows)
        val job = BackfillJobStore.startOrContinue(context, days = windows * 3, now = end.toEpochMilli())

        HcCalls.reset()
        val started = System.currentTimeMillis()
        val run = TestSetup.syncManager().runBackfill(job)
        val took = System.currentTimeMillis() - started
        val calls = HcCalls.snapshot()
        val byType = HcCalls.readsByType()
        val total = quotaCalls()
        val bytes = receiver.exchanges.map { it.body.size }
        Witness.save("cost.txt", "backfill of $windows windows, $seeded records: $total quota calls $calls in $took ms, ${bytes.size} payloads, largest ${bytes.max()} bytes; pages by type $byType")

        assertTrue("$run", run is BackfillRun.Done)
        val withRecords = setOf(
            HealthDataType.DISTANCE, HealthDataType.STEPS, HealthDataType.ACTIVE_CALORIES, HealthDataType.TOTAL_CALORIES,
            HealthDataType.HEART_RATE, HealthDataType.WEIGHT, HealthDataType.BODY_FAT, HealthDataType.RESTING_HEART_RATE,
            HealthDataType.FLOORS_CLIMBED, HealthDataType.ELEVATION_GAINED, HealthDataType.SLEEP, HealthDataType.EXERCISE, HealthDataType.SPEED
        )
        assertWindowsMatchHealthConnect(job, receiver.exchanges.map { Conservation.parse(it.text) }, withRecords)
        assertTrue("$windows windows cost $total calls: $calls, $byType", total <= 80)
    }

    /** [payload] without what differs between any two runs, and without the pages a type was read in. */
    private fun comparable(payload: JsonObject): JsonObject = JsonObject(
        payload.filterKeys { it != "timestamp" && it != "sequence" }.mapValues { (key, value) ->
            if (key != "_diagnostics") value
            else JsonObject((value as JsonObject).mapValues { (_, diagnostics) -> JsonObject((diagnostics as JsonObject) - "page_count") })
        }
    )

    /**
     * The same backfill twice over the same data: once as it runs, once against a Health Connect
     * that refuses every range longer than a window, which leaves a read per type per window as
     * before. Every payload is the same, with buckets and record metadata on.
     */
    @Test
    fun thePayloadsAreTheOnesAReadPerWindowGives() = runBlocking {
        TestSetup.health(receiver, HealthDataType.entries.toSet())
        PreferencesManager(context).apply {
            setIncludeRecordMetadata(true)
            setSeriesResolutions(mapOf(HealthDataType.STEPS to SeriesResolution.HOURLY, HealthDataType.HEART_RATE to SeriesResolution.FIFTEEN_MINUTES))
        }
        seed(windows = 4)
        val job = BackfillJobStore.startOrContinue(context, days = 12, now = end.toEpochMilli())
        val apart = object : CountingHealthConnectClient(HealthConnectClient.getOrCreate(context)) {
            override suspend fun <T : Record> readRecords(request: ReadRecordsRequest<T>): ReadRecordsResponse<T> {
                val from = checkNotNull(request.timeRangeFilter.startTime)
                if (Duration.between(from, request.timeRangeFilter.endTime) > Duration.ofDays(3)) throw RemoteException("too long")
                return super.readRecords(request)
            }
        }

        assertTrue(manager(apart).runBackfill(job) is BackfillRun.Done)
        val expected = posts().map(::comparable)
        BackfillJobStore.startOrContinue(context, days = 12, now = end.toEpochMilli())
        val mark = receiver.exchanges.size
        assertTrue(TestSetup.syncManager().runBackfill(job) is BackfillRun.Done)
        val actual = receiver.since(mark).map { comparable(Conservation.parse(it.text)) }

        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEachIndexed { index, (before, after) ->
            assertEquals("payload $index has the same keys", before.keys, after.keys)
            before.keys.forEach { assertEquals("payload $index, $it", before[it], after[it]) }
        }
    }

    /** More records than Health Connect returns at once, 5000 for steps and 1000 for heart rate, so the tokens are its own. */
    @Test
    fun everyRecordArrivesOnceAcrossHealthConnectsPages() = runBlocking {
        TestSetup.health(receiver, setOf(HealthDataType.STEPS, HealthDataType.HEART_RATE))
        val records = List(5_100) { val at = before(144).plusSeconds(90L * it); fixture.steps(10L + it % 50, at, at.plusSeconds(60)) } +
            List(1_100) { fixture.heartRate(listOf(before(144).plusSeconds(180L * it) to 60L)) }
        val ids = fixture.insertInBatches(records, 1000)
        HcCalls.reset()
        BackfillJobStore.startOrContinue(context, days = 6, now = end.toEpochMilli())
        val run = TestSetup.backfill(days = 6)

        assertTrue("$run", run is BackfillRun.Done)
        // A heart rate sample is named after its record and its time; these records hold one each.
        val arrived = posts().flatMap { Conservation.records(it) }.map { it.second!!.substringBefore('#') }
        assertEquals("every record once", ids.sorted(), arrived.sorted())
        // Heart rate: a few to look ahead, the first window in two pages, the second window.
        assertEquals(mapOf("StepsRecord" to 2, "HeartRateRecord" to 4), HcCalls.readsByType())
    }

    /** A Health Connect that answers [refusal] for a call, before it is made; null lets it through. */
    private inner class Refusing(private val refusal: (HcCall) -> Exception?) : CountingHealthConnectClient(HealthConnectClient.getOrCreate(context)) {
        override suspend fun before(call: HcCall) {
            super.before(call)
            refusal(call)?.let { throw it }
        }
    }

    private fun manager(client: HealthConnectClient) = HealthSyncManager(context, HealthConnectManager(context) { client })
    private fun posts() = receiver.exchanges.map { Conservation.parse(it.text) }
    private val costsQuota = setOf(HcCall.READ_RECORDS, HcCall.AGGREGATE, HcCall.AGGREGATE_GROUPED)
    private fun quotaRefusal() = RemoteException("API call quota exceeded, availableQuota: 0.17 requested: 1")

    /**
     * The quota runs out wherever it likes, also on the daily totals of a window whose records
     * were all read ahead: that window is not sent, and the next run goes on with it. No window
     * goes out without its totals, and every record arrives once.
     */
    @Test
    fun aQuotaThatRunsOutHalfwayLosesNothing() = runBlocking {
        TestSetup.health(receiver, setOf(HealthDataType.STEPS, HealthDataType.HEART_RATE, HealthDataType.WEIGHT))
        val ids = (0 until 45L).flatMap { d ->
            listOf(fixture.steps(100 + d, before(24 * d + 5), before(24 * d + 4)), fixture.heartRate(listOf(before(24 * d + 3) to 60L)), fixture.weight(80.0, before(24 * d + 2)))
        }.let { fixture.insert(*it.toTypedArray()) }.toSet()
        // Every run gets two calls more than the one before, so each stops at another place.
        var allowed = 0
        var runs = 0
        do {
            runs++
            allowed += 2
            var left = allowed
            val client = Refusing { call -> if (call in costsQuota && --left < 0) quotaRefusal() else null }
            val run = manager(client).runBackfill(BackfillJobStore.startOrContinue(context, days = 45))
            assertTrue("$run", run is BackfillRun.Done || run is BackfillRun.QuotaUsedUp)
        } while (run !is BackfillRun.Done && runs < 20)

        assertTrue("the quota stopped it a few times: $runs runs", runs > 2)
        val delivered = posts()
        assertEquals("every record once", ids.sorted(), delivered.flatMap { Conservation.records(it) }.map { it.second!!.substringBefore('#') }.sorted())
        assertEquals("15 windows, each sent once and complete", List(15) { "true" }, delivered.map { it.num("window_complete") })
        assertTrue("each with its daily totals", delivered.all { !it.arr("daily_totals").isNullOrEmpty() })
    }

    /**
     * A type that cannot be read is not an empty type: the backfill stops at that window and says
     * so. Heart rate variability and mindfulness kept their error to themselves, so a window that
     * lacked them went out as complete.
     */
    @Test
    fun aTypeThatCannotBeReadIsNeverSkippedAsEmpty() = runBlocking {
        for (type in listOf(HealthDataType.HEART_RATE_VARIABILITY, HealthDataType.MINDFULNESS, HealthDataType.BLOOD_GLUCOSE, HealthDataType.POWER)) {
            TestSetup.health(receiver, setOf(HealthDataType.STEPS, type))
            BackfillJobStore.clear(context)
            val mark = receiver.exchanges.size
            val client = object : CountingHealthConnectClient(HealthConnectClient.getOrCreate(context)) {
                override suspend fun <T : Record> readRecords(request: ReadRecordsRequest<T>): ReadRecordsResponse<T> {
                    if (request.recordType == type.recordClass) throw SecurityException("Caller doesn't have permission to read $type")
                    return super.readRecords(request)
                }
            }
            val run = TestSetup.backfill(days = 9, manager = manager(client))
            assertEquals("$type", BackfillFailure.NotReturned(0, 3, listOf(DeletionTracking.payloadKey(type))), (run as BackfillRun.Failed).failure)
            assertEquals("$type", listOf("false"), receiver.since(mark).map { Conservation.parse(it.text).num("window_complete") })
        }
    }

    /**
     * A Health Connect that cannot serve a long range, for a malformed record in it or its size,
     * costs no data: the type is read per window, as it was before.
     */
    @Test
    fun aLongReadThatFailsFallsBackToOnePerWindow() = runBlocking {
        TestSetup.health(receiver, setOf(HealthDataType.STEPS, HealthDataType.WEIGHT))
        val ids = (0 until 12L).flatMap { d -> listOf(fixture.steps(100 + d, before(24 * d + 5), before(24 * d + 4)), fixture.weight(80.0, before(24 * d + 2))) }
            .let { fixture.insert(*it.toTypedArray()) }.toSet()
        val client = object : CountingHealthConnectClient(HealthConnectClient.getOrCreate(context)) {
            override suspend fun <T : Record> readRecords(request: ReadRecordsRequest<T>): ReadRecordsResponse<T> {
                val answer = super.readRecords(request)
                if (answer.records.size > 3) throw IllegalArgumentException("startTime must be before endTime")
                return answer
            }
        }
        HcCalls.reset()
        val job = BackfillJobStore.startOrContinue(context, days = 12, now = end.toEpochMilli())
        val run = manager(client).runBackfill(job)

        assertTrue("$run", run is BackfillRun.Done)
        Conservation.assertExactlyOnce(ids, posts())
        assertEquals("one long read per type, then one per window", mapOf("StepsRecord" to 5, "WeightRecord" to 5), HcCalls.readsByType())
        assertWindowsMatchHealthConnect(job, posts(), setOf(HealthDataType.STEPS, HealthDataType.WEIGHT))
    }

    /**
     * Without background access, the app out of front at first. The suite counts as in front, so
     * the client answers the way Health Connect can then: nothing, and no error. That says nothing
     * about any window, so none goes out until the user is back, and then all of them do (#307).
     */
    @Test
    fun whatHealthConnectHidesFromTheBackgroundIsNotTakenForEmpty() = runBlocking {
        TestSetup.health(receiver, setOf(HealthDataType.STEPS, HealthDataType.HEART_RATE))
        val steps = fixture.insert(*Array(12) { d -> fixture.steps(100L + d, before(24L * d + 5), before(24L * d + 4)) })
        val real = HealthConnectClient.getOrCreate(context)
        val client = object : CountingHealthConnectClient(real) {
            override val permissionController = object : PermissionController by real.permissionController {
                override suspend fun getGrantedPermissions(): Set<String> =
                    real.permissionController.getGrantedPermissions() - HealthConnectManager.BACKGROUND_PERMISSION
            }

            override suspend fun <T : Record> readRecords(request: ReadRecordsRequest<T>): ReadRecordsResponse<T> =
                super.readRecords(
                    if (AppInFront.visit != null) request
                    else ReadRecordsRequest(request.recordType, TimeRangeFilter.between(Instant.EPOCH, Instant.EPOCH.plusSeconds(1)))
                )
        }
        BackfillJobStore.startOrContinue(context, days = 12, now = end.toEpochMilli())
        val away = TestSetup.backfill(days = 12, manager = manager(client))
        assertTrue("$away", away is BackfillRun.NeedsApp)
        assertEquals("nothing went out", 0, receiver.exchanges.size)

        AppInFront.entered(this@BackfillReadsTest)
        try {
            val run = TestSetup.backfill(days = 12, manager = manager(client))
            assertTrue("$run", run is BackfillRun.Done)
        } finally {
            AppInFront.left(this@BackfillReadsTest)
        }
        Conservation.assertExactlyOnce(steps.toSet(), posts())
    }

    /**
     * History access granted while the backfill runs: Health Connect gives no error without it,
     * just nothing, so what was read before the grant says nothing about the windows after it.
     */
    @Test
    fun accessThatChangesDuringTheRunIsReadAgain() = runBlocking {
        TestSetup.health(receiver, setOf(HealthDataType.STEPS, HealthDataType.HEART_RATE))
        val steps = fixture.insert(*Array(12) { d -> fixture.steps(100L + d, before(24L * d + 5), before(24L * d + 4)) })
        val real = HealthConnectClient.getOrCreate(context)
        var history = false
        val client = object : CountingHealthConnectClient(real) {
            override val permissionController = object : PermissionController by real.permissionController {
                override suspend fun getGrantedPermissions(): Set<String> =
                    real.permissionController.getGrantedPermissions().let { if (history) it else it - HealthConnectManager.HISTORY_PERMISSION }
            }

            override suspend fun <T : Record> readRecords(request: ReadRecordsRequest<T>): ReadRecordsResponse<T> =
                super.readRecords(
                    if (history) request
                    else ReadRecordsRequest(request.recordType, TimeRangeFilter.between(Instant.EPOCH, Instant.EPOCH.plusSeconds(1)))
                )
        }
        BackfillJobStore.startOrContinue(context, days = 12, now = end.toEpochMilli())
        val run = TestSetup.backfill(days = 12, manager = manager(client)) { done, _ -> if (done == 1) history = true }

        assertTrue("$run", run is BackfillRun.Done)
        // Three days per window, oldest first, so the first window held the last three of the array.
        Conservation.assertExactlyOnce(steps.take(9).toSet(), posts())
    }
}
