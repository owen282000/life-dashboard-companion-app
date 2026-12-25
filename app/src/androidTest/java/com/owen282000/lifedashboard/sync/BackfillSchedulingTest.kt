package com.owen282000.lifedashboard.sync

import android.os.RemoteException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.StepsRecord
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.testing.TestListenableWorkerBuilder
import com.owen282000.lifedashboard.BACKFILL_RUN_DATA_TYPE
import com.owen282000.lifedashboard.BackfillFailure
import com.owen282000.lifedashboard.BackfillJobStore
import com.owen282000.lifedashboard.BackfillRun
import com.owen282000.lifedashboard.BackfillStart
import com.owen282000.lifedashboard.BackfillStatus
import com.owen282000.lifedashboard.BackfillWaits
import com.owen282000.lifedashboard.BackfillWork
import com.owen282000.lifedashboard.BackfillWorker
import com.owen282000.lifedashboard.HealthConnectManager
import com.owen282000.lifedashboard.HealthDataType.STEPS
import com.owen282000.lifedashboard.HealthSyncManager
import com.owen282000.lifedashboard.LifeDashboardApplication
import com.owen282000.lifedashboard.LogType
import com.owen282000.lifedashboard.R
import com.owen282000.lifedashboard.WebhookLog
import com.owen282000.lifedashboard.appPreferences
import com.owen282000.lifedashboard.harness.AppStateRule
import com.owen282000.lifedashboard.harness.Await
import com.owen282000.lifedashboard.harness.Conservation
import com.owen282000.lifedashboard.harness.CountingHealthConnectClient
import com.owen282000.lifedashboard.harness.HcCall
import com.owen282000.lifedashboard.harness.HcFixture
import com.owen282000.lifedashboard.harness.Receiver
import com.owen282000.lifedashboard.harness.TestSetup
import com.owen282000.lifedashboard.harness.Witness
import com.owen282000.lifedashboard.harness.Work
import com.owen282000.lifedashboard.harness.WorkGate
import com.owen282000.lifedashboard.harness.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * What comes after a backfill run that did not finish the job (#302), with the real worker in the
 * test WorkManager. Up to 1.36.1 the whole job ran on one request, whose attempts WorkManager
 * counts for as long as it lives: the wait before the next run doubled up to five hours, however
 * much each run delivered.
 */
@RunWith(AndroidJUnit4::class)
class BackfillSchedulingTest {

    private val receiver = Receiver()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(receiver).around(AppStateRule()).around(Witness.Rule(receiver))

    private val context = TestSetup.context
    private val name = BackfillWork.WORK_NAME

    @Before
    fun oneTypeWithoutRecords() {
        TestSetup.health(receiver, setOf(STEPS))
        HcFixture(context).assertNoForeignRecords(StepsRecord::class)
        WorkGate.open = true
    }

    private fun start(days: Int = 90) = assertEquals(BackfillStart.STARTED, runBlocking { BackfillWork.start(context, days) })

    private fun unfinished(): List<WorkInfo> = Work.infos(name).filter { !it.state.isFinished }

    /** Lets the queued run start, its wait and its need for a network taken as met. */
    private fun run(work: WorkInfo) {
        if (work.initialDelayMillis > 0) Work.driver.setInitialDelayMet(work.id)
        Work.driver.setAllConstraintsMet(work.id)
    }

    /** Runs the queued work until [payloads] more went through, and stops it at the one after, as Android does. */
    private fun runAndStop(payloads: Int, reason: Int = WorkInfo.STOP_REASON_TIMEOUT): WorkInfo {
        val work = Work.awaitEnqueued(name)
        val mark = receiver.exchanges.size
        receiver.answerThenStall(TestSetup.HEALTH_PATH, answered = payloads)
        run(work)
        receiver.awaitRequests(mark + payloads + 1)
        Work.driver.stopRunningWorkWithReason(work.id, reason)
        // The worker unwinds on its own thread, and asking for the next run is the last thing it
        // does. A version that keeps the one request never asks, which is for the test to say.
        runCatching { Await.until("the next run to be asked for", 5_000) { unfinished().singleOrNull()?.id != work.id } }
        return Work.awaitEnqueued(name)
    }

    private fun idleRuns() = BackfillJobStore.load(context)?.idleRuns

    private fun rows(): List<WebhookLog> =
        context.appPreferences().getWebhookLogs(LogType.HEALTH_CONNECT).filter { it.dataType == BACKFILL_RUN_DATA_TYPE }

    private fun WorkInfo.waitMinutes() = Duration.ofMillis((nextScheduleTimeMillis - System.currentTimeMillis()).coerceAtLeast(0)).toMillis() / 60_000.0

    /**
     * The report itself: seven runs that Android stops, each after a delivery. Red on 1.36.1,
     * where the seventh leaves an attempt count of 7 and a wait of half an hour and more.
     */
    @Test
    fun stoppedRunsThatDeliveredDoNotMakeTheNextOneWait() {
        start()
        val waits = (1..7).map { run ->
            val next = runAndStop(payloads = 2)
            assertEquals("run $run delivered", run * 2, BackfillJobStore.load(context)?.nextWindow)
            assertEquals("one request at a time", 1, unfinished().size)
            next.runAttemptCount to next.waitMinutes()
        }
        assertEquals("attempts behind the next run: $waits", List(7) { 0 }, waits.map { it.first })
        assertTrue("minutes until the next run: $waits", waits.all { it.second < 1 })

        // And the job still ends, with every window delivered.
        receiver.respond(TestSetup.HEALTH_PATH, 200)
        val last = Work.awaitEnqueued(name)
        run(last)
        assertEquals(WorkInfo.State.SUCCEEDED, Work.awaitState(last.id, WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED).state)
        assertNull(BackfillJobStore.load(context))
        val delivered = receiver.exchanges.filter { it.responseCode == 200 }.map { Conservation.parse(it.text).str("window_start") }
        assertEquals("every window once or, where it was stopped, twice", 30, delivered.distinct().size)
    }

    /** Runs that send nothing wait longer each time, and the sixth in a row ends the job as it did. */
    @Test
    fun stoppedRunsThatDeliverNothingStillBackOffAndGiveUp() {
        start()
        val waits = (1..5).map { runAndStop(payloads = 0).initialDelayMillis / 60_000 }
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L), waits)

        // One payload puts the count back, and the wait with it.
        assertEquals(0L, runAndStop(payloads = 1).initialDelayMillis)
        assertEquals(1L, runAndStop(payloads = 0).initialDelayMillis / 60_000)
        repeat(4) { runAndStop(payloads = 0) }
        val sixth = runAndStop(payloads = 0)
        assertEquals(6, idleRuns())
        run(sixth)
        assertEquals(WorkInfo.State.FAILED, Work.awaitState(sixth.id, WorkInfo.State.FAILED).state)
        assertEquals(emptyList<WorkInfo>(), unfinished())
        assertEquals("the job is kept, to be continued", 1, BackfillJobStore.load(context)?.nextWindow)
        val status = runBlocking { firstStatus() }
        assertEquals(BackfillStatus.Finished(null, BackfillFailure.NoProgress(1, 30)), status)
    }

    /**
     * Health Connect's quota stops the runs here. The first time, and after enough calls since the
     * time before, the next one waits ten minutes; after a few, two hours, so the regular syncs
     * get to read. Calls of a run that handed over in between count as well.
     * The daily totals run into it, the one call that every window still makes (#303).
     */
    @Test
    fun aQuotaStopWaitsForWhatTheQuotaNeeds() {
        context.appPreferences().setIncludeDailyTotals(true)
        val totals = AtomicInteger()
        val quota = AtomicInteger(1)
        val client = object : CountingHealthConnectClient(HealthConnectClient.getOrCreate(context)) {
            override suspend fun before(call: HcCall) {
                super.before(call)
                if (call == HcCall.AGGREGATE_GROUPED && totals.incrementAndGet() > quota.get()) {
                    throw RemoteException("API call quota exceeded, availableQuota: 0.17 requested: 1")
                }
            }
        }
        var runTime = BackfillWaits.RUN_TIME
        WorkGate.build = { appContext, params -> BackfillWorker(appContext, params, HealthSyncManager(appContext, HealthConnectManager(appContext) { client }), runTime) }
        fun runIntoTheQuota(allowed: Int): WorkInfo {
            totals.set(0)
            quota.set(allowed)
            val work = Work.awaitEnqueued(name)
            run(work)
            return Work.awaitEnqueued(name, besides = work.id)
        }

        start()
        var row: String? = null
        fun assertPaused(next: WorkInfo, minutes: Long, windows: Int, runs: Int) {
            assertEquals("a window per call for its totals", windows, BackfillJobStore.load(context)?.nextWindow)
            assertEquals(minutes, next.initialDelayMillis / 60_000)
            assertEquals(0, next.runAttemptCount)
            assertEquals("shown as paused", BackfillStatus.Running(windows, 30, paused = true), runBlocking { firstStatus() })
            assertTrue(rows().single().rawPayload.orEmpty(), "\"runs\":$runs" in rows().single().rawPayload.orEmpty())
            assertEquals("the one row they share stays the same row", row ?: rows().single().id, rows().single().id)
            row = rows().single().id
        }
        assertPaused(runIntoTheQuota(allowed = 1), minutes = 10, windows = 1, runs = 1)

        // Thirteen calls: the totals and the steps by a run whose time is up, then the steps and
        // ten times the totals, the last one refused. Together with these just enough.
        fun callsBefore(calls: Int) =
            BackfillJobStore.saveIfCurrent(context, BackfillJobStore.load(context)!!.also { assertEquals(0, it.callsSinceQuota) }.copy(callsSinceQuota = calls))
        callsBefore(BackfillWaits.CALLS_WITHIN_DAILY_QUOTA - 13)
        runTime = Duration.ZERO
        assertEquals("handed over", 0L, runIntoTheQuota(allowed = 9).initialDelayMillis)
        runTime = BackfillWaits.RUN_TIME
        assertPaused(runIntoTheQuota(allowed = 9), minutes = 10, windows = 11, runs = 3)
        // One window: its totals and the steps, and the refused call. One too few.
        callsBefore(BackfillWaits.CALLS_WITHIN_DAILY_QUOTA - 4)
        assertPaused(runIntoTheQuota(allowed = 1), minutes = 120, windows = 12, runs = 4)

        val waits = (1..5).map { runIntoTheQuota(allowed = 0).initialDelayMillis / 60_000 }
        assertEquals("nothing sent", List(5) { 120L }, waits)
        val sixth = Work.awaitEnqueued(name)
        totals.set(0)
        run(sixth)
        assertEquals(WorkInfo.State.FAILED, Work.awaitState(sixth.id, WorkInfo.State.FAILED).state)
    }

    /** The worker ends its run when its time is up, and the next request goes on from there at once. */
    @Test
    fun aWorkerWhoseTimeIsUpHandsOverToTheNext() {
        WorkGate.build = { appContext, params -> BackfillWorker(appContext, params, runTime = Duration.ZERO) }
        start(days = 30)
        repeat(3) { i ->
            val work = Work.awaitEnqueued(name)
            run(work)
            val next = Work.awaitEnqueued(name, besides = work.id)
            assertEquals("a payload per run", i + 1, BackfillJobStore.load(context)?.nextWindow)
            assertEquals(0 to 0L, next.runAttemptCount to next.initialDelayMillis)
        }
        assertEquals(3, receiver.exchanges.size)

        // This one is not in WorkManager, so it cannot be replaced: its own answer is what is left when the next
        // request was not stored, and that has to keep the work alive.
        val answer = runBlocking {
            TestListenableWorkerBuilder<BackfillWorker>(context).setWorkerFactory(WorkGate).build().doWork()
        }
        assertEquals(ListenableWorker.Result.retry(), answer)
        assertEquals(4, BackfillJobStore.load(context)?.nextWindow)
    }

    /** A run whose time is up ends after the payload it is at, and all of them together leave one row. */
    @Test
    fun runsThatHandOverContinueWhereTheyWereAndShareOneRow() = runBlocking {
        val job = BackfillJobStore.startOrContinue(context, days = 30)
        repeat(9) { i ->
            val run = TestSetup.syncManager().runBackfill(BackfillJobStore.load(context)!!, timeUp = { true }) as BackfillRun.TimeUp
            assertEquals(i + 1, run.job.nextWindow)
            assertEquals("true as well when Stop comes before the next run", context.getString(R.string.health_backfill_log_stopped, i + 2, 10), rows().single().note)
        }
        val done = TestSetup.syncManager().runBackfill(BackfillJobStore.load(context)!!, timeUp = { true })
        assertTrue("the last window finishes the job, time or no time", done is BackfillRun.Done)
        assertEquals("each window once", 10, receiver.exchanges.map { Conservation.parse(it.text).str("window_start") }.distinct().size)
        assertEquals(10, receiver.exchanges.size)
        val row = rows().single().rawPayload.orEmpty()
        assertTrue(row, "\"job\":\"${job.id}\"" in row && "\"status\":\"done\"" in row)
    }

    /** The row says why Android stopped the run, in its payload and in the words the Logs tab has for it. */
    @Test
    fun theRowSaysWhyAndroidStoppedTheRun() {
        // A record in the first window, since 1.36.1 kept no row of a run that sent none.
        val at = Instant.now().minus(Duration.ofDays(28))
        HcFixture(context).run { insert(steps(100, at, at.plusSeconds(600))) }
        start(days = 30)
        runAndStop(payloads = 1, reason = WorkInfo.STOP_REASON_DEVICE_STATE)
        val row = rows().single()
        assertEquals(1, row.recordCount)
        assertTrue(row.rawPayload.orEmpty(), "\"stop_reason\":\"BATTERY\",\"stop_code\":4" in row.rawPayload.orEmpty())
        assertTrue(row.note.orEmpty(), context.getString(R.string.ld_logs_runs_reason_battery) in row.note.orEmpty())
        assertTrue("a stop is not a failure", row.success)
    }

    /** Below Android 12 there is never a reason, so what tells a stop by the user from one by Android is the job. */
    @Test
    fun aStopByTheUserIsNotPutDownToAndroid() = runBlocking {
        suspend fun stoppedRow(byUser: Boolean): String {
            BackfillJobStore.clear(context)
            val before = rows().map { it.id }
            receiver.answerThenStall(TestSetup.HEALTH_PATH, answered = 1)
            val mark = receiver.exchanges.size
            val job = BackfillJobStore.startOrContinue(context, days = 30)
            val run = launch(Dispatchers.IO) { TestSetup.syncManager().runBackfill(job, stopCode = { WorkInfo.STOP_REASON_UNKNOWN }) }
            receiver.awaitRequests(mark + 2)
            if (byUser) BackfillWork.cancel(context)
            run.cancelAndJoin()
            return rows().single { it.id !in before }.rawPayload.orEmpty()
        }
        stoppedRow(byUser = true).let { assertFalse(it, "stop_reason" in it || "stop_code" in it) }
        stoppedRow(byUser = false).let { assertTrue(it, "\"stop_reason\":\"OTHER\"" in it) }
    }

    /** Stop ends it for good, a start while it runs does nothing, and a start right after Stop is a new job. */
    @Test
    fun stopAndStartAgainNeverLeaveTwoJobsOrBringOneBack() {
        /** Starts a backfill and has its first run under way: one window went through, the next is on its way. */
        fun startAndRun(): Pair<WorkInfo, String> {
            start()
            val work = Work.awaitEnqueued(name)
            val mark = receiver.exchanges.size
            receiver.answerThenStall(TestSetup.HEALTH_PATH, answered = 1)
            run(work)
            receiver.awaitRequests(mark + 2)
            return work to BackfillJobStore.load(context)!!.id
        }

        val (first, firstJob) = startAndRun()
        assertEquals(BackfillStart.ALREADY_RUNNING, runBlocking { BackfillWork.start(context, 90) })
        assertEquals(listOf(first.id), unfinished().map { it.id })

        BackfillWork.cancel(context)
        // Its row is the proof that the run noticed; what it asks for after that is asked here once more, in step.
        Await.until("the stopped run to have unwound") { rows().size == 1 }
        BackfillWork.continueAs(context, first.id, firstJob, Duration.ZERO)
        assertEquals("a stopped run brings nothing back", emptyList<WorkInfo>(), unfinished())
        assertNull(BackfillJobStore.load(context))

        // Again, and now a new start before the stopped run has unwound.
        val (second, secondJob) = startAndRun()
        BackfillWork.cancel(context)
        start()
        Await.until("the second run to have unwound") { rows().size == 2 }
        BackfillWork.continueAs(context, second.id, secondJob, Duration.ZERO)
        val next = unfinished().single()
        assertNotEquals(second.id, next.id)
        val job = BackfillJobStore.load(context)!!
        assertNotEquals(secondJob, job.id)
        assertEquals("the stopped run changed nothing in it", 0 to 0, job.nextWindow to job.idleRuns)

        // Nor can a run that was replaced push its successor aside, were it to know the new job.
        BackfillWork.continueAs(context, second.id, job.id, Duration.ZERO)
        assertEquals(next.id, unfinished().single().id)
        // And a job stopped while its next run is queued stays stopped, from the moment Stop clears it.
        BackfillJobStore.clear(context)
        BackfillWork.continueAs(context, next.id, job.id, Duration.ZERO)
        assertEquals("nothing new for a job that is gone", next.id, unfinished().single().id)
        BackfillWork.cancel(context)
        BackfillWork.continueAs(context, next.id, job.id, Duration.ZERO)
        assertEquals(emptyList<WorkInfo>(), unfinished())
    }

    /** What the screen follows while one run hands over to the next: running, never finished or gone. */
    @Test
    fun theStatusNeverReadsAsFinishedBetweenRuns() = runBlocking {
        start()
        Work.awaitEnqueued(name)
        val seen = CopyOnWriteArrayList<BackfillStatus>()
        val collector = launch(Dispatchers.IO) { BackfillWork.status(context).collect { seen += it } }
        repeat(4) { runAndStop(payloads = 1) }
        // WorkManager first puts the stopped request back, which reads as paused until the next one replaces it.
        Await.until("the screen to go on as running after the fourth window") {
            (seen.lastOrNull() as? BackfillStatus.Running)?.let { it.done == 4 && !it.paused } == true
        }
        assertEquals(emptyList<BackfillStatus>(), seen.filter { it !is BackfillStatus.Running })

        // Android does not start the next run: then it is paused after all.
        Await.until("the backfill to read as paused", 15_000) { (seen.last() as BackfillStatus.Running).paused }
        collector.cancel()
    }

    /** Has [work] run once and end in WorkManager's own backoff, as a run does whose process died. */
    private fun leaveInBackoff(work: WorkInfo) {
        WorkGate.build = { appContext, params ->
            object : Worker(appContext, params) {
                override fun doWork(): ListenableWorker.Result = Result.retry()
            }
        }
        run(work)
        Await.until("the request to wait for its retry") { Work.info(work.id)?.let { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 } == true }
        WorkGate.build = null
        WorkGate.open = false
    }

    /** The update finds a job in the backoff of the one request that 1.36.1 kept: the app's start puts it back to work. */
    @Test
    fun aJobInTheOldBackoffIsPutBackToWorkAtTheAppsStart() {
        BackfillJobStore.startOrContinue(context, days = 90)
        val asBefore = OneTimeWorkRequestBuilder<BackfillWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, asBefore)
        val old = Work.awaitEnqueued(name)
        leaveInBackoff(old)

        InstrumentationRegistry.getInstrumentation().runOnMainSync { (context.applicationContext as LifeDashboardApplication).onCreate() }
        val fresh = Work.awaitEnqueued(name, besides = old.id)
        assertEquals(0 to 0L, fresh.runAttemptCount to fresh.initialDelayMillis)
        assertEquals(1, unfinished().size)
    }

    /**
     * A request of this version in WorkManager's backoff had its process die. It keeps that
     * backoff: a backfill that crashes the app would otherwise do it again at every start.
     */
    @Test
    fun aRunThatDiedKeepsItsBackoffAtTheAppsStart() {
        start()
        val died = Work.awaitEnqueued(name)
        leaveInBackoff(died)
        BackfillWork.revive(context)
        assertEquals(died.id to 1, unfinished().single().let { it.id to it.runAttemptCount })
    }

    private suspend fun firstStatus(): BackfillStatus {
        var first: BackfillStatus? = null
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { BackfillWork.status(context).collect { if (first == null) first = it } }
        Await.until("a status") { first != null }
        job.cancel()
        return first!!
    }
}
