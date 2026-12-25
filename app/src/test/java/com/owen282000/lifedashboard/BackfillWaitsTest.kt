package com.owen282000.lifedashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

/** The wait between two runs of a backfill (#302): none after a delivery, growing without one, and what the quota needs. */
class BackfillWaitsTest {

    @Test
    fun `after a delivery the next run does not wait, however many runs came before`() {
        var job = BackfillJob.start(days = 1437, types = listOf("STEPS"), now = 1_000L)
        repeat(479) {
            val before = job
            job = job.afterWindow(records = 10, now = 1_000L)
            assertEquals(Duration.ZERO, BackfillWaits.afterStop(job.deliveredSince(before), job.idleRuns))
        }
    }

    @Test
    fun `stopped runs without a delivery wait longer each time, and never go on at once`() {
        val waits = (1 until BackfillJob.MAX_IDLE_RUNS).map { BackfillWaits.afterStop(delivered = false, idleRuns = it).toMinutes() }
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L), waits)
        assertEquals("also when the stop was not counted", 1L, BackfillWaits.afterStop(delivered = false, idleRuns = 0).toMinutes())
    }

    /** Coming back every ten minutes for the 55 reads the day still gives left none for the regular syncs. */
    @Test
    fun `the quota gets ten minutes while the day has reads left, and two hours when it has not`() {
        val job = BackfillJob.start(days = 1437, types = listOf("STEPS"), now = 1_000L).copy(sentSinceQuota = 0)
        fun after(payloads: Int) = BackfillWaits.afterQuota((1..payloads).fold(job) { at, _ -> at.afterWindow(10, 1_000L) }.sentSinceQuota).toMinutes()
        assertEquals("nothing came back at all", 120L, after(0))
        assertEquals("ten minutes of the day's quota", 120L, after(1))
        assertEquals(120L, after(9))
        assertEquals(10L, after(10))
        assertEquals("a full quarter of an hour at 44 reads per window", 10L, after(22))
        assertEquals("chunks of a dense window count too", 1, job.afterChunk(5, emptyMap(), setOf("STEPS"), emptySet(), 2_000L).sentSinceQuota)
    }

    /** Few payloads before the first pause say nothing about the day: other reads may have gone before them. */
    @Test
    fun `the first time the quota stops a job it gets ten minutes, however little went through`() {
        fun wait(job: BackfillJob) = BackfillWaits.afterQuota(job.sentSinceQuota).toMinutes()
        val new = BackfillJob.start(days = 30, types = listOf("STEPS"), now = 1_000L, id = "a")
        assertEquals(10L, wait(new))
        assertEquals(10L, wait(new.afterWindow(10, 1_000L)))
        assertEquals(10L, wait(new.afterChunk(5, emptyMap(), setOf("STEPS"), emptySet(), 1_000L)))

        val of1361 = BackfillJob.decode("""{"id":"a","days":30,"rangeStart":0,"rangeEnd":2592000000,"types":["STEPS"],"nextWindow":3,"recordsSent":40,"updatedAt":1000}""")!!
        assertEquals(3, of1361.nextWindow)
        assertEquals(10L, wait(of1361.afterWindow(10, 1_000L)))

        val paused = new.copy(sentSinceQuota = 0)
        assertEquals("a pause is remembered", 120L, wait(BackfillJob.decode(BackfillJob.encode(paused))!!))
        assertEquals("other types, another number of reads", 10L, wait(paused.restartedFor(listOf("WEIGHT"), 2_000L).afterWindow(10, 2_000L)))
    }

    @Test
    fun `a run ends itself within the minute Android gives an expedited job at the least`() {
        assertTrue(BackfillWaits.RUN_TIME < Duration.ofMinutes(1))
    }

    @Test
    fun `a payload that went through is progress, a stop or a new set of types is not`() {
        val job = BackfillJob.start(days = 30, types = listOf("STEPS"), now = 1_000L).afterWindow(records = 0, now = 1_000L)
        assertFalse(job.deliveredSince(job))
        assertFalse(job.afterIdleRun(2_000L).deliveredSince(job))
        assertFalse(job.restartedFor(listOf("WEIGHT"), 2_000L).afterIdleRun(2_000L).deliveredSince(job))
        assertTrue("an empty window went out too", job.afterWindow(records = 0, now = 2_000L).deliveredSince(job))
        assertTrue(job.afterChunk(5, emptyMap(), setOf("STEPS"), emptySet(), 2_000L).deliveredSince(job))
        assertTrue("after a run that sent nothing", job.afterIdleRun(2_000L).let { it.afterWindow(0, 3_000L).deliveredSince(it) })
    }
}
