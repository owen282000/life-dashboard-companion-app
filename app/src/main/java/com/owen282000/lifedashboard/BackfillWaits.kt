package com.owen282000.lifedashboard

import java.time.Duration

/**
 * How long a backfill rests between two runs, counted by the app itself.
 *
 * WorkManager's own backoff cannot do it: the attempts of one request are never reset for one-time
 * work (WorkerWrapper.trySetRunning, 2.12.0), so a job that runs on one request waits 1, 2, 4 up
 * to 300 minutes, however much each run delivered (#302). [BackfillWork] therefore gives every
 * run a request of its own.
 *
 * Free of Android types, so the rules are tested on the JVM.
 */
object BackfillWaits {

    /**
     * After this long a run hands over to a new one, after the payload it is at. JobScheduler lets
     * an expedited job in the background run for a minute at the very least and three by default,
     * and counts a job that ran past that against the app, also one that then ended by itself:
     * more than ten in a day puts the app in the restricted bucket, its syncs included. A run that
     * ends itself also finishes the payload it is at, where a stopped one throws away its reads.
     * Either way the next run reads ahead anew ([BackfillReadAhead]), about one call per type.
     */
    val RUN_TIME: Duration = Duration.ofSeconds(45)

    /**
     * Health Connect refills its read quota evenly. In the background that is 1000 reads per 15
     * minutes and 8000 per 24 hours (RateLimiter, Android 16; a device can change them), shared
     * with the regular syncs. This wait is for the first: it brings back about 667 of its reads.
     */
    val QUOTA_WAIT: Duration = Duration.ofMinutes(10)

    /**
     * The wait when it is the reads of the 24 hours that ran out. Those come back at 333 an hour,
     * and a backfill that returned every ten minutes would take them all, so that hardly any
     * regular sync could read its types. Nothing is lost by waiting longer: they add up meanwhile.
     */
    val DAILY_QUOTA_WAIT: Duration = Duration.ofHours(2)

    /**
     * Health Connect does not say which of the two ran out, but it shows in how many calls it took
     * since the pause before: ten minutes bring back about 667 as long as there are reads left for
     * the day, and about 55 when there are not. Not told by the payloads, because what one costs
     * differs too much: one call, or one for every type on a phone that is not read ahead (#303).
     */
    const val CALLS_WITHIN_DAILY_QUOTA = 200

    /**
     * The wait after Health Connect refused a call, with [calls] made since it last did. The
     * first time (null) there is no pause to measure from, so it gets the short wait.
     */
    fun afterQuota(calls: Int?): Duration =
        if (calls == null || calls >= CALLS_WITHIN_DAILY_QUOTA) QUOTA_WAIT else DAILY_QUOTA_WAIT

    /**
     * How long a job waits for the app to be opened, when it can only read then (#307). Opening the
     * app ends the wait at once. This is for the permission being granted outside the app, so it
     * need not come round often: each time it finds nothing changed, a run has started for nothing.
     */
    val APP_WAIT: Duration = Duration.ofDays(1)

    /**
     * The wait after Android stopped a run: none when it [delivered] a payload, otherwise a minute
     * that doubles with [idleRuns], the runs in a row that did not, this one included.
     */
    fun afterStop(delivered: Boolean, idleRuns: Int): Duration =
        if (delivered) Duration.ZERO else Duration.ofMinutes(1L shl (idleRuns - 1).coerceIn(0, BackfillJob.MAX_IDLE_RUNS))
}
