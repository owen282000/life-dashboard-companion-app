package com.owen282000.lifedashboard

import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** What one run of a backfill keeps of its reads (issue #303), and when it may not use them. */
class BackfillReadAheadTest {

    private val background = HealthConnectManager.BACKGROUND_PERMISSION
    private val history = HealthConnectManager.HISTORY_PERMISSION
    private val ahead = BackfillReadAhead(until = Instant.EPOCH)

    private fun <T : Record> buffer() =
        ReadAheadBuffer<T>(Instant.EPOCH, false, { Instant.EPOCH }, { "" }) { _, _, _, _ -> RecordPage(emptyList(), null) }

    @Test
    fun `without background access each window is read by itself`() {
        assertNull(ahead.under(emptySet()))
        assertNull(ahead.under(setOf(history)))
        assertSame(ahead, ahead.under(setOf(history, background)))
        assertNull("taken back during the run", ahead.under(setOf(history)))
    }

    @Test
    fun `what was read under other permissions is not used again`() {
        ahead.under(setOf(background))
        val first = ahead.bufferOf(StepsRecord::class) { buffer() }
        ahead.under(setOf(background))
        assertSame("the same permissions", first, ahead.bufferOf(StepsRecord::class) { buffer() })
        ahead.under(setOf(background, history))
        assertNotSame("history access granted", first, ahead.bufferOf(StepsRecord::class) { buffer() })
    }

    @Test
    fun `a type given up is read per window for the rest of the run`() {
        ahead.under(setOf(background))
        assertTrue(ahead.serves(StepsRecord::class))
        ahead.giveUp(StepsRecord::class)
        assertFalse(ahead.serves(StepsRecord::class))
        assertTrue("only that type", ahead.serves(HeartRateRecord::class))
        ahead.under(setOf(background, history))
        assertFalse("also under other permissions", ahead.serves(StepsRecord::class))
    }

    /** Found by what the record class holds, so a new type with samples cannot be forgotten. */
    @Test
    fun `every type whose records hold samples is read as one`() {
        HealthDataType.entries.forEach { type ->
            var holdsSamples: Boolean? = null
            ahead.bufferOf(type.recordClass) {
                holdsSamples = it
                buffer()
            }
            assertEquals("$type", type.recordClass.java.methods.any { it.name == "getSamples" || it.name == "getDeltas" }, holdsSamples)
        }
    }
}
