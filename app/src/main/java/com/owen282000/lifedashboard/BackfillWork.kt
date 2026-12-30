package com.owen282000.lifedashboard

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.res.Resources
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The stored [BackfillJob]: one in the app's preferences, a few numbers and no health data.
 * Written with commit(), so a payload that went through is on disk before the next one is read
 * and a process that dies right after it does not send it again.
 */
object BackfillJobStore {

    private const val PREFS_NAME = "life_dashboard_prefs"
    private const val KEY_JOB = "backfill_job"
    private val lock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): BackfillJob? = synchronized(lock) {
        BackfillJob.decode(prefs(context).getString(KEY_JOB, null))
    }

    /** The enabled types as a job keeps them. */
    fun enabledTypes(context: Context): List<String> =
        BackfillJob.typeNames(PreferencesManager(context).getHealthEnabledDataTypes())

    /**
     * Stores the job a start of [days] runs, see [BackfillJob.startOrContinue], and returns it.
     * [earliest] is the oldest record, needed by a new backfill of all history only.
     */
    fun startOrContinue(context: Context, days: Int, now: Long = System.currentTimeMillis(), earliest: Long? = null): BackfillJob = synchronized(lock) {
        val job = BackfillJob.startOrContinue(load(context), days, enabledTypes(context), now, earliest)
        prefs(context).edit(commit = true) { putString(KEY_JOB, BackfillJob.encode(job)) }
        job
    }

    /**
     * Saves [job] when it is still the stored one. A run that was cancelled can finish its
     * payload after the cancel cleared the store; that must not bring the job back.
     */
    fun saveIfCurrent(context: Context, job: BackfillJob): Boolean = synchronized(lock) {
        if (load(context)?.id != job.id) return false
        prefs(context).edit(commit = true) { putString(KEY_JOB, BackfillJob.encode(job)) }
        true
    }

    /** Clears the job when [id] is still the stored one: a finished job, or a cancelled one with any id (null). */
    fun clear(context: Context, id: String? = null) = synchronized(lock) {
        if (id != null && load(context)?.id != id) return
        prefs(context).edit(commit = true) { remove(KEY_JOB) }
    }
}

/**
 * The backfill as unique WorkManager work (P2-14). It used to run in the screen's coroutine, so
 * it died with the screen or the process and a rerun started at the first window again. Now the
 * job is in [BackfillJobStore] and [BackfillWorker] runs it, in as many runs as it takes; each
 * continues after the last payload that went through.
 *
 * Every run is a request of its own (#302). A run that did not finish the job puts the next one in
 * its own place, after the wait [BackfillWaits] gives, whether it ended by itself or Android
 * stopped it. The same request run again would keep WorkManager's count of attempts, which makes
 * the wait double for the whole life of the job, and would never be expedited again either.
 *
 * Putting it in its place (REPLACE) cancels the run that asks for it, which is why that is the
 * last thing a run does, and why it ends in a retry: should the process die before the new
 * request is stored, the old one is still there and WorkManager runs that. There is one request
 * at any moment, so never two backfills at once; chaining the next run behind this one (APPEND)
 * would leave both when Android stops this one after it asked.
 *
 * Expedited when it need not wait, because the user asked for it, and falling back to ordinary
 * work when the app's expedited quota is used up. Expedited work cannot have a delay, so a run
 * after a wait is ordinary work. Not a long-running foreground service: that needs a
 * foreground service type with its own permission and Play declaration, and a stop costs one
 * payload at most now. Reading Health Connect while the app is not in front needs the background
 * permission that Grant asks for, as every scheduled sync does. Without it the job only runs while
 * the app is on screen, and waits in between for [goOnInFront] (#307).
 */
object BackfillWork {

    const val WORK_NAME = "health_backfill_work"

    internal const val KEY_DONE = "done"
    internal const val KEY_TOTAL = "total"
    internal const val KEY_WAITING = "waiting"
    internal const val KEY_RESTARTED = "restarted"
    internal const val KEY_RECORDS = "records"
    internal const val KEY_FAILURE = "failure"
    internal const val KEY_DETAIL = "detail"

    /** On every request since each run has its own; one without it was left by a version up to 1.36.1. */
    private const val TAG_ONE_RUN = "lifedashboard.backfill.one_run"

    /** On a run that follows another, as opposed to one the user just started. */
    private const val TAG_CONTINUES = "lifedashboard.backfill.continues"

    /** On a run that waits for the app to come to the front, see [goOnInFront]. */
    private const val TAG_NEEDS_APP = "lifedashboard.backfill.needs_app"

    /** WorkManager's own backoff, for a run whose process died before it could ask for the next one. */
    private const val BACKOFF_MINUTES = 1L

    /** How long the next run may take to start before the screen calls the backfill paused. */
    private const val HANDOVER_MILLIS = 10_000L

    /**
     * Held while the stored job and its work change together, so a run that asks for the next one
     * and a Stop from the screen cannot pass each other: the job would be gone and its work back.
     */
    private val lock = Any()

    /**
     * Starts a backfill of [days], or continues the stopped one of that length and types.
     *
     * A backfill that is queued or running is kept, and the answer says so. The exception is
     * work that is still winding down after Stop: Stop cleared the stored job at once, while the
     * worker only notices its cancellation a moment later, and a start in that moment must not
     * be swallowed. That work is replaced; the old worker can no longer save anything, since the
     * stored job is not its own.
     */
    suspend fun start(context: Context, days: Int): BackfillStart = withContext(Dispatchers.IO) {
        val workManager = WorkManager.getInstance(context)
        val active = workManager.getWorkInfosForUniqueWork(WORK_NAME).get().any { !it.state.isFinished }
        if (active && BackfillJobStore.load(context) != null) return@withContext BackfillStart.ALREADY_RUNNING
        val now = System.currentTimeMillis()
        // All history starts at the oldest record, looked up now; a stopped one continues where it stood.
        val continuing = BackfillJob.continues(BackfillJobStore.load(context), days, BackfillJobStore.enabledTypes(context), now)
        val earliest = if (days == BackfillJob.ALL_HISTORY && !continuing) {
            earliestRecord(context) ?: return@withContext BackfillStart.NO_RECORDS
        } else {
            null
        }
        synchronized(lock) {
            BackfillJobStore.startOrContinue(context, days, now, earliest)
            workManager.enqueueUniqueWork(WORK_NAME, if (active) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request(Duration.ZERO))
        }
        // Screen Time has no history beyond its week; its next sync sends the slots of all seven days again.
        PreferencesManager(context).setScreenTimeSlotsDeliveredDay(null)
        BackfillStart.STARTED
    }

    private fun request(wait: Duration, continues: Boolean = false, needsApp: Boolean = false): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<BackfillWorker>()
            // Without a network every delivery fails; waiting for one is what the user wants.
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .apply {
                if (wait.isZero) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) else setInitialDelay(wait)
                if (continues) addTag(TAG_CONTINUES)
                if (needsApp) addTag(TAG_NEEDS_APP)
            }
            .addTag(TAG_ONE_RUN)
            .build()

    /**
     * Puts the next run of the job [jobId] in the place of the work [workId], after [wait]. Does
     * nothing when the job was stopped or another one started since, or when [workId] was replaced
     * already: a run that is still winding down must not push aside the one that follows it.
     *
     * With [needsApp] it waits for the app to be in front, and not at all when it is there again by
     * now. That is looked up under the lock [goOnInFront] takes too, so an app that comes to the
     * front meanwhile is seen here or finds the request there.
     */
    internal fun continueAs(context: Context, workId: UUID, jobId: String, wait: Duration, needsApp: Boolean = false) = synchronized(lock) {
        if (BackfillJobStore.load(context)?.id != jobId) return@synchronized
        val workManager = WorkManager.getInstance(context)
        if (workManager.getWorkInfosForUniqueWork(WORK_NAME).get().none { it.id == workId && !it.state.isFinished }) return@synchronized
        val inFront = needsApp && AppInFront.visit != null
        val next = request(if (inFront) Duration.ZERO else wait, continues = true, needsApp = needsApp && !inFront)
        workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, next)
    }

    /** Called each time the app comes to the front: a job that waited for that goes on at once. */
    fun goOnInFront(context: Context) = inBackground("backfill-in-front") { goOnWaitingForApp(context.applicationContext) }

    internal fun goOnWaitingForApp(context: Context) = synchronized(lock) {
        val job = BackfillJobStore.load(context) ?: return@synchronized
        val waiting = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK_NAME).get()
            .firstOrNull { it.state == WorkInfo.State.ENQUEUED && TAG_NEEDS_APP in it.tags } ?: return@synchronized
        continueAs(context, waiting.id, job.id, Duration.ZERO)
    }

    /** Looks at the stored job and its work off the main thread; a failure there must not take the app down. */
    private fun inBackground(name: String, look: () -> Unit) {
        thread(name = name) {
            try {
                look()
            } catch (e: Exception) {
                Log.w("BackfillWork", "$name failed", e)
            }
        }
    }

    /**
     * Called when the app starts. A job left by a version up to 1.36.1 can stand in the backoff of
     * its one request, up to five hours; it goes on after the wait its own idle runs give instead.
     * A request of this version only gets there when the process died, and is left alone: should the
     * backfill itself crash the app, a new one at every start would run it again without end.
     */
    fun reviveAtAppStart(context: Context) = inBackground("backfill-revive") { revive(context.applicationContext) }

    internal fun revive(context: Context) {
        val job = BackfillJobStore.load(context) ?: return
        val waiting = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK_NAME).get()
            .firstOrNull { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 && TAG_ONE_RUN !in it.tags } ?: return
        continueAs(context, waiting.id, job.id, BackfillWaits.afterStop(delivered = job.idleRuns == 0, job.idleRuns))
    }

    /**
     * The oldest record of the enabled types in epoch milliseconds, or null when there is none:
     * where a backfill of all history starts, and what tells the dialog which lengths are longer
     * than the history there is. See [HealthConnectManager.earliestRecordTime].
     */
    suspend fun earliestRecord(context: Context): Long? = withContext(Dispatchers.IO) {
        HealthConnectManager(context)
            .earliestRecordTime(PreferencesManager(context).getHealthEnabledDataTypes(), BackfillJob.ALL_HISTORY_NOT_BEFORE)
            ?.toEpochMilli()
    }

    /** Stops the backfill and forgets the job. What was sent stays with the receiver. */
    fun cancel(context: Context) = synchronized<Unit>(lock) {
        BackfillJobStore.clear(context)
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    /** The job a start of its own length would continue with the types enabled now, for the dialog; null when there is none. */
    fun stopped(context: Context, now: Long = System.currentTimeMillis()): BackfillJob? =
        BackfillJobStore.load(context)?.takeIf { BackfillJob.continues(it, it.days, BackfillJobStore.enabledTypes(context), now) }

    /**
     * The backfill's state, from its work; it keeps coming after the screen was left and opened
     * again. One run follows another in a single write to WorkManager's database, so nothing in
     * between reads as finished or gone. A next run that starts at once goes on as running, and is
     * only called paused when Android takes longer than [HANDOVER_MILLIS] to start it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun status(context: Context): Flow<BackfillStatus> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK_NAME)
            .transformLatest { infos ->
                val info = infos.firstOrNull { !it.state.isFinished } ?: infos.lastOrNull()
                val status = statusOf(info, context)
                emit(status)
                if (info != null && TAG_CONTINUES in info.tags && status is BackfillStatus.Running && !info.isRunning && !status.paused) {
                    delay(HANDOVER_MILLIS)
                    emit(status.copy(paused = true))
                }
            }
            // Not made distinct: after Stop and a new start, the new work can report exactly what
            // the stopped one last did, and the screen, which ignored the stopped one, needs it.
            .flowOn(Dispatchers.IO)

    private val WorkInfo.isRunning: Boolean get() = state == WorkInfo.State.RUNNING

    private fun statusOf(info: WorkInfo?, context: Context): BackfillStatus {
        info ?: return BackfillStatus.Idle
        return when (info.state) {
            WorkInfo.State.SUCCEEDED -> BackfillStatus.Finished(info.outputData.getInt(KEY_RECORDS, 0), null)
            WorkInfo.State.FAILED -> BackfillStatus.Finished(null, failureOf(info.outputData))
            WorkInfo.State.CANCELLED -> BackfillStatus.Idle
            WorkInfo.State.RUNNING -> {
                val progress = info.progress
                val job = BackfillJobStore.load(context)
                BackfillStatus.Running(
                    done = progress.getInt(KEY_DONE, job?.nextWindow ?: 0),
                    total = progress.getInt(KEY_TOTAL, job?.windowCount ?: 1),
                    waiting = progress.getBoolean(KEY_WAITING, false),
                    restarted = progress.getBoolean(KEY_RESTARTED, false)
                )
            }
            // Queued: not started yet, or waiting before the job goes on.
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> {
                val job = BackfillJobStore.load(context)
                BackfillStatus.Running(
                    done = job?.nextWindow ?: 0,
                    total = job?.windowCount ?: 1,
                    paused = info.runAttemptCount > 0 || info.initialDelayMillis > 0
                )
            }
        }
    }

    internal fun progressData(done: Int, total: Int, waiting: Boolean, restarted: Boolean): Data =
        workDataOf(KEY_DONE to done, KEY_TOTAL to total, KEY_WAITING to waiting, KEY_RESTARTED to restarted)

    internal fun failureData(failure: BackfillFailure, done: Int, total: Int): Data =
        workDataOf(KEY_FAILURE to failure.code, KEY_DONE to done, KEY_TOTAL to total, KEY_DETAIL to BackfillFailure.detailOf(failure))

    /** The failure a failed run's output carries; an output without one is an unexpected stop. */
    private fun failureOf(data: Data): BackfillFailure =
        BackfillFailure.of(data.getString(KEY_FAILURE), data.getInt(KEY_DONE, 0), data.getInt(KEY_TOTAL, 0), data.getString(KEY_DETAIL))
            ?: BackfillFailure.Unexpected("")
}

/** The backfill's words for the user: its failures, on screen and in the Logs tab, and its rows there. */
object BackfillTexts {

    /** A backfill length as the dialog and its notes name it: 30 days, 6 months, 2 years, All history. */
    fun length(res: Resources, days: Int): String = when {
        days == BackfillJob.ALL_HISTORY -> res.getString(R.string.health_backfill_length_all)
        days % 365 == 0 -> res.getQuantityString(R.plurals.health_backfill_length_years, days / 365, days / 365)
        days > 90 && days % 30 == 0 -> res.getQuantityString(R.plurals.health_backfill_length_months, days / 30, days / 30)
        else -> res.getQuantityString(R.plurals.health_backfill_length_days, days, days)
    }

    fun failure(res: Resources, failure: BackfillFailure): String = when (failure) {
        BackfillFailure.NoWebhook -> res.getString(R.string.health_backfill_needs_webhook)
        BackfillFailure.NoTypes -> res.getString(R.string.health_backfill_failed_no_types)
        is BackfillFailure.Read -> res.getString(R.string.health_backfill_failed_read, failure.detail)
        is BackfillFailure.Delivery -> res.getString(R.string.health_backfill_failed_delivery, failure.done, failure.total)
        is BackfillFailure.NotReturned ->
            res.getString(R.string.health_backfill_failed_not_returned, failure.done, failure.total, failure.types.joinToString(listSeparator()))
        is BackfillFailure.TooManyChunks -> res.getString(
            R.string.health_backfill_failed_too_many_chunks,
            failure.done,
            failure.total,
            MAX_PASSES_PER_BACKFILL_WINDOW
        )
        is BackfillFailure.NoProgress -> res.getString(R.string.health_backfill_failed_no_progress, failure.done + 1, failure.total)
        is BackfillFailure.Unexpected -> res.getString(R.string.health_backfill_failed_unexpected, failure.detail)
    }
}

/**
 * Runs the stored [BackfillJob] from where it stands, under the sync lock like every sync. Each
 * payload that went through is saved before the next is read, so whatever stops this worker
 * (Android, the quota, a failed delivery, the process dying) costs at most the payload in
 * flight. A run that had its time, that Android stopped (a cancellation, rethrown), that the quota
 * stopped or that the app left alone asks for the next one, see [BackfillWork]; a failure ends the work and keeps the
 * job. Runs that deliver nothing are counted, and the job gives up after
 * [BackfillJob.MAX_IDLE_RUNS].
 */
class BackfillWorker @JvmOverloads constructor(
    appContext: Context,
    workerParams: WorkerParameters,
    /** The defaults are what WorkManager builds it with; the instrumented suite passes a wrapped client or a shorter time. */
    private val syncManager: HealthSyncManager = HealthSyncManager(appContext),
    private val runTime: Duration = BackfillWaits.RUN_TIME
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val endAt = SystemClock.elapsedRealtime() + runTime.toMillis()
        // Cancelled and cleared between being queued and running: nothing to do.
        val job = BackfillJobStore.load(applicationContext) ?: return@withContext Result.success()
        if (job.isFinished) {
            BackfillJobStore.clear(applicationContext, job.id)
            return@withContext Result.success(workDataOf(BackfillWork.KEY_RECORDS to job.recordsSent))
        }
        var at = job.nextWindow to job.windowCount
        var restarted = false
        setProgress(BackfillWork.progressData(at.first, at.second, waiting = false, restarted = false))
        val run = try {
            syncManager.runBackfill(
                job,
                onWaiting = { waiting -> setProgressAsync(BackfillWork.progressData(at.first, at.second, waiting, restarted)) },
                onProgress = { done, total ->
                    at = done to total
                    setProgressAsync(BackfillWork.progressData(done, total, waiting = false, restarted = restarted))
                },
                onRestarted = {
                    restarted = true
                    at = 0 to at.second
                    setProgressAsync(BackfillWork.progressData(0, at.second, waiting = false, restarted = true))
                },
                timeUp = { SystemClock.elapsedRealtime() >= endAt },
                stopCode = ::stopCode
            )
        } catch (e: CancellationException) {
            BackfillJobStore.load(applicationContext)?.let { stored ->
                goOn(job, BackfillWaits.afterStop(stored.deliveredSince(job), stored.idleRuns))
            }
            throw e
        } catch (e: Exception) {
            val failure = BackfillFailure.Unexpected(e.message ?: e.javaClass.simpleName)
            return@withContext Result.failure(BackfillWork.failureData(failure, at.first, at.second))
        }
        when (run) {
            is BackfillRun.Done -> Result.success(workDataOf(BackfillWork.KEY_RECORDS to run.job.recordsSent))
            is BackfillRun.TimeUp -> goOn(job, Duration.ZERO)
            is BackfillRun.QuotaUsedUp -> goOn(job, run.wait)
            is BackfillRun.NeedsApp -> goOn(job, BackfillWaits.APP_WAIT, needsApp = true)
            is BackfillRun.Failed -> Result.failure(BackfillWork.failureData(run.failure, run.job.nextWindow, run.job.windowCount))
        }
    }

    /** Asks for the next run of [job] after [wait]. The retry only counts when that did not come through. */
    private fun goOn(job: BackfillJob, wait: Duration, needsApp: Boolean = false): Result {
        BackfillWork.continueAs(applicationContext, id, job.id, wait, needsApp)
        return Result.retry()
    }

    /**
     * Only asked for below Android 12, where WorkManager runs expedited work as a foreground
     * service and has to show a notification for it. From Android 12 on expedited work is a
     * job of JobScheduler and this is not called.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val context = applicationContext
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.health_backfill_title), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_sync)
            .setContentTitle(context.getString(R.string.health_backfill_title))
            .setOngoing(true)
            .setSilent(true)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val CHANNEL_ID = "backfill"
        const val NOTIFICATION_ID = 4101
    }
}
