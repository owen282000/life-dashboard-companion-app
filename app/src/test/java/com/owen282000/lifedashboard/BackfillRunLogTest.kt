package com.owen282000.lifedashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rows of a backfill in the Logs tab: many short runs may not push the syncs out of its 100 rows (#302). */
class BackfillRunLogTest {

    private fun row(status: String, sent: Int = 10, job: String? = "a", stopCode: Int? = null, done: Int = 1) = BackfillRunRow(
        status = status,
        days = 30,
        allHistory = false,
        windowsDone = done,
        windowCount = 10,
        recordsSent = sent,
        recordsSentByJob = 500,
        job = job,
        stopReason = stopCode?.let { BackgroundRun.stopReasonOf(it).name },
        stopCode = stopCode
    )

    /** The log after [rows] were written in turn, newest first. */
    private fun log(vararg rows: BackfillRunRow): List<BackfillRunRow> = rows.fold(emptyList()) { log, row ->
        val (merged, taken) = BackfillRunLog.merge(row, log.asSequence())
        listOf(merged) + log.drop(taken)
    }

    @Test
    fun `runs that hand over to the next go into the row after them, with what they sent`() {
        val log = log(*Array(30) { row(BackfillRunRow.CONTINUES, sent = 100, done = it) }, row(BackfillRunRow.DONE, sent = 5, done = 31))
        assertEquals(1, log.size)
        assertEquals(BackfillRunRow.DONE, log.single().status)
        assertEquals(3005, log.single().recordsSent)
        assertEquals(31, log.single().runs)
        assertEquals("as far as the last one got", 31, log.single().windowsDone)
    }

    @Test
    fun `a day of quota pauses with runs in between is one row`() {
        val cycle = listOf(row(BackfillRunRow.CONTINUES), row(BackfillRunRow.CONTINUES), row(BackfillRunRow.PAUSED))
        val log = log(*List(144) { cycle }.flatten().toTypedArray())
        assertEquals(listOf(BackfillRunRow.PAUSED), log.map { it.status })
        assertEquals(432, log.single().runs)
        assertEquals(4320, log.single().recordsSent)
    }

    @Test
    fun `another reason, another outcome and another job keep their own row`() {
        val battery = 5
        val timeout = 3
        assertEquals(
            listOf(timeout, battery),
            log(row(BackfillRunRow.STOPPED, stopCode = battery), row(BackfillRunRow.STOPPED, stopCode = battery), row(BackfillRunRow.STOPPED, stopCode = timeout)).map { it.stopCode }
        )
        assertEquals(2, log(row(BackfillRunRow.STOPPED), row(BackfillRunRow.DONE)).size)
        assertEquals(2, log(row(BackfillRunRow.CONTINUES), row(BackfillRunRow.CONTINUES, job = "b")).size)
        val failed = log(row(BackfillRunRow.CONTINUES, sent = 100), row(BackfillRunRow.CONTINUES, sent = 100), row(BackfillRunRow.FAILED, sent = 0))
        assertEquals("a failure leaves what was delivered before it", listOf(0, 200), failed.map { it.recordsSent })
        assertEquals("each failure ended a start of its own", 2, log(row(BackfillRunRow.FAILED), row(BackfillRunRow.FAILED)).size)
    }

    @Test
    fun `a row survives the store, and one from before the job was named merges with nothing`() {
        val row = row(BackfillRunRow.STOPPED, stopCode = 3)
        assertEquals(row, BackfillRunRow.decode(row.encode()))
        assertTrue("\"stop_reason\":\"TIME_LIMIT\"" in row.encode())
        assertFalse("nothing is written for what does not apply", "failure" in row.encode())

        val old = BackfillRunRow.decode(
            """{"backfill":true,"status":"stopped","days":1437,"all_history":true,"windows_done":165,"window_count":479,"records_sent":16487,"records_sent_by_job":197213,"restarted":false}"""
        )!!
        assertNull(old.job)
        assertEquals(2, log(old, row(BackfillRunRow.STOPPED)).size)
        assertNull(BackfillRunRow.decode("not a row"))
        assertNull(BackfillRunRow.decode(null))
    }
}
