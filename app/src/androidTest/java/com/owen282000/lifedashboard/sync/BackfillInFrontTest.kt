package com.owen282000.lifedashboard.sync

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.response.ReadRecordsResponse
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import com.owen282000.lifedashboard.AppInFront
import com.owen282000.lifedashboard.BACKFILL_RUN_DATA_TYPE
import com.owen282000.lifedashboard.BackfillJobStore
import com.owen282000.lifedashboard.BackfillRun
import com.owen282000.lifedashboard.BackfillStart
import com.owen282000.lifedashboard.BackfillWaits
import com.owen282000.lifedashboard.BackfillWork
import com.owen282000.lifedashboard.BackfillWorker
import com.owen282000.lifedashboard.HealthConnectManager
import com.owen282000.lifedashboard.HealthDataType.STEPS
import com.owen282000.lifedashboard.HealthSyncManager
import com.owen282000.lifedashboard.LogType
import com.owen282000.lifedashboard.R
import com.owen282000.lifedashboard.appPreferences
import com.owen282000.lifedashboard.harness.AppStateRule
import com.owen282000.lifedashboard.harness.Conservation
import com.owen282000.lifedashboard.harness.CountingHealthConnectClient
import com.owen282000.lifedashboard.harness.HcCall
import com.owen282000.lifedashboard.harness.HcFixture
import com.owen282000.lifedashboard.harness.HcFixture.Companion.ago
import com.owen282000.lifedashboard.harness.Receiver
import com.owen282000.lifedashboard.harness.TestSetup
import com.owen282000.lifedashboard.harness.Witness
import com.owen282000.lifedashboard.harness.Work
import com.owen282000.lifedashboard.harness.WorkGate
import com.owen282000.lifedashboard.harness.num
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.time.Instant

/**
 * A backfill without the permission to read in the background (#307). Under instrumentation the
 * app always counts as in front for Health Connect, so [Blind] stands in for what it does to an
 * app that is not (HealthConnectServiceImpl). An aggregate is refused. A read is refused as well,
 * or on Android 14 as it came out returns none of the other apps' records and no error.
 */
@RunWith(AndroidJUnit4::class)
class BackfillInFrontTest {

    private val receiver = Receiver()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(receiver).around(AppStateRule()).around(Witness.Rule(receiver))

    private val context = TestSetup.context
    private val prefs get() = context.appPreferences()
    private val screen = Any()
    private lateinit var ids: Set<String>

    private inner class Blind(real: HealthConnectClient) : CountingHealthConnectClient(real) {
        var mayReadInBackground = false
        var refusesReads = false

        /** Called before each read of records, with how many came before it. */
        var onRead: (Int) -> Unit = {}
        private var reads = 0

        private val blind get() = !mayReadInBackground && AppInFront.visit == null

        override val permissionController: PermissionController
            get() = object : PermissionController by super.permissionController {
                override suspend fun getGrantedPermissions(): Set<String> =
                    super@Blind.permissionController.getGrantedPermissions().let {
                        if (mayReadInBackground) it else it - HealthConnectManager.BACKGROUND_PERMISSION
                    }
            }

        override suspend fun before(call: HcCall) {
            super.before(call)
            if (call == HcCall.AGGREGATE_GROUPED && blind) throw SecurityException("must be in foreground to call aggregate method")
        }

        override suspend fun <T : Record> readRecords(request: ReadRecordsRequest<T>): ReadRecordsResponse<T> {
            onRead(reads++)
            if (!blind) return super.readRecords(request)
            if (refusesReads) throw SecurityException("Caller does not have permission to read data from other applications.")
            return super.readRecords(ReadRecordsRequest(request.recordType, TimeRangeFilter.between(Instant.EPOCH, Instant.EPOCH.plusMillis(1))))
        }
    }

    private val client by lazy { Blind(HealthConnectClient.getOrCreate(context)) }
    private val manager get() = HealthSyncManager(context, HealthConnectManager(context) { client })

    @Before
    fun stepsInEveryWindow() {
        TestSetup.health(receiver, setOf(STEPS))
        HcFixture(context).run {
            assertNoForeignRecords(StepsRecord::class)
            val day = 24 * 60L
            ids = insert(*Array(9) { i -> steps(100L + i, ago(i * day + 70), ago(i * day + 60)) }).toSet()
        }
    }

    @After
    fun leave() = AppInFront.left(screen)

    private fun posts() = receiver.exchanges.map { Conservation.parse(it.text) }

    private fun rows() = prefs.getWebhookLogs(LogType.HEALTH_CONNECT).filter { it.dataType == BACKFILL_RUN_DATA_TYPE }

    private fun assertEverythingArrivedOnceAndNoWindowWasEmpty() {
        Conservation.assertExactlyOnce(ids, posts())
        assertEquals("each window once", 3, posts().size)
        posts().forEach { assertEquals("true", it.num("window_complete")) }
        assertNull(BackfillJobStore.load(context))
    }

    /** The bug itself: the app leaves while a window is read, and what came back went out as a complete window. */
    @Test
    fun aWindowReadWhileTheAppLeftIsNotSent() = runBlocking {
        AppInFront.entered(screen)
        client.onRead = { if (it == 1) AppInFront.left(screen) }
        val run = TestSetup.backfill(9, manager)

        assertTrue("$run", run is BackfillRun.NeedsApp)
        assertEquals("the first window went out, the second did not", 1, posts().size)
        assertEquals(1 to 0, BackfillJobStore.load(context)!!.let { it.nextWindow to it.idleRuns })
        assertEquals(context.getString(R.string.health_backfill_log_needs_app, 2, 3), rows().single().note)
        assertTrue("waiting for the app is not a failure", rows().single().success)

        AppInFront.entered(screen)
        assertTrue(TestSetup.backfill(9, manager) is BackfillRun.Done)
        assertEverythingArrivedOnceAndNoWindowWasEmpty()
    }

    /** The same on a Health Connect that refuses the read, where the backfill used to end with an error. */
    @Test
    fun aReadRefusedWhileTheAppLeftIsAPauseToo() = runBlocking {
        client.refusesReads = true
        AppInFront.entered(screen)
        client.onRead = { if (it == 1) AppInFront.left(screen) }
        assertTrue(TestSetup.backfill(9, manager) is BackfillRun.NeedsApp)
        assertEquals(1, posts().size)

        AppInFront.entered(screen)
        assertTrue(TestSetup.backfill(9, manager) is BackfillRun.Done)
        assertEverythingArrivedOnceAndNoWindowWasEmpty()
    }

    /** Away and back during one read: it may have been answered in between, so it is read again. */
    @Test
    fun aWindowReadAcrossTwoVisitsIsReadAgain() = runBlocking {
        AppInFront.entered(screen)
        client.onRead = {
            if (it == 1) {
                AppInFront.left(screen)
                AppInFront.entered(screen)
            }
        }
        assertTrue(TestSetup.backfill(9, manager) is BackfillRun.NeedsApp)
        assertEquals(1, posts().size)
        assertTrue(TestSetup.backfill(9, manager) is BackfillRun.Done)
        assertEverythingArrivedOnceAndNoWindowWasEmpty()
    }

    /** Not in front at all: nothing is asked and nothing sent, however often, and it never gives up on the user. */
    @Test
    fun awayFromTheScreenNothingIsReadOrSent() = runBlocking {
        prefs.setIncludeDailyTotals(true)
        var reads = 0
        client.onRead = { reads++ }
        repeat(8) { assertTrue(TestSetup.backfill(9, manager) is BackfillRun.NeedsApp) }
        assertEquals(0 to 0, reads to posts().size)
        assertEquals(0, BackfillJobStore.load(context)?.idleRuns)
        assertEquals("a run that sent nothing leaves no row", 0, rows().size)
    }

    /** The refusal of the daily totals, which come first, is a pause as well and not a failure or a window without totals. */
    @Test
    fun totalsRefusedWhileTheAppLeftPauseTheBackfill() = runBlocking {
        prefs.setIncludeDailyTotals(true)
        AppInFront.entered(screen)
        client.onRead = { if (it == 0) AppInFront.left(screen) }
        assertTrue(TestSetup.backfill(9, manager) is BackfillRun.NeedsApp)
        assertEquals(0, posts().size)
    }

    /** With the permission nothing changes: it goes on while the app is away. */
    @Test
    fun withBackgroundAccessItGoesOnWhileTheAppIsAway() = runBlocking {
        client.mayReadInBackground = true
        assertTrue(TestSetup.backfill(9, manager) is BackfillRun.Done)
        assertEverythingArrivedOnceAndNoWindowWasEmpty()
    }

    /** The whole way through WorkManager: paused until the app is opened, and then at once. */
    @Test
    fun theWorkWaitsForTheAppAndGoesOnWhenItIsOpened() {
        WorkGate.build = { appContext, params -> BackfillWorker(appContext, params, manager) }
        AppInFront.entered(screen)
        client.onRead = { if (it == 1) AppInFront.left(screen) }
        assertEquals(BackfillStart.STARTED, runBlocking { BackfillWork.start(context, 9) })
        val first = Work.awaitEnqueued(BackfillWork.WORK_NAME)
        Work.driver.setAllConstraintsMet(first.id)

        val waiting = Work.awaitEnqueued(BackfillWork.WORK_NAME, besides = first.id)
        assertEquals(BackfillWaits.APP_WAIT.toMillis(), waiting.initialDelayMillis)
        assertEquals(1, posts().size)

        AppInFront.entered(screen)
        val next = Work.awaitEnqueued(BackfillWork.WORK_NAME, besides = waiting.id)
        assertEquals("at once", 0L, next.initialDelayMillis)
        Work.driver.setAllConstraintsMet(next.id)
        assertEquals(WorkInfo.State.SUCCEEDED, Work.awaitState(next.id, WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED).state)
        assertEverythingArrivedOnceAndNoWindowWasEmpty()
    }

    /** Back before the run asked for the next one: there is no opening left to wait for, so it does not wait. */
    @Test
    fun anAppThatIsBackAlreadyIsNotWaitedFor() {
        assertEquals(BackfillStart.STARTED, runBlocking { BackfillWork.start(context, 9) })
        val work = Work.awaitEnqueued(BackfillWork.WORK_NAME)
        val job = BackfillJobStore.load(context)!!
        AppInFront.entered(screen)
        BackfillWork.continueAs(context, work.id, job.id, BackfillWaits.APP_WAIT, needsApp = true)
        assertEquals(0L, Work.awaitEnqueued(BackfillWork.WORK_NAME, besides = work.id).initialDelayMillis)
    }

    /** Opening the app leaves a backfill that waits for something else alone: the quota's wait stays as it is. */
    @Test
    fun openingTheAppDoesNotCutTheQuotasWaitShort() {
        assertEquals(BackfillStart.STARTED, runBlocking { BackfillWork.start(context, 9) })
        val work = Work.awaitEnqueued(BackfillWork.WORK_NAME)
        BackfillWork.continueAs(context, work.id, BackfillJobStore.load(context)!!.id, BackfillWaits.QUOTA_WAIT)
        val waiting = Work.awaitEnqueued(BackfillWork.WORK_NAME, besides = work.id)
        BackfillWork.goOnWaitingForApp(context)
        assertEquals(waiting.id, Work.awaitEnqueued(BackfillWork.WORK_NAME).id)
    }
}
