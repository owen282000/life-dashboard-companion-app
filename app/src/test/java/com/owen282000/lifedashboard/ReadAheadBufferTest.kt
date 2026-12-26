package com.owen282000.lifedashboard

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.util.Random

/**
 * Reading ahead for a backfill (issue #303): every window gets exactly what a read of that window
 * alone returns, for fewer calls, and a failed read never passes for an empty one.
 */
class ReadAheadBufferTest {

    private data class Rec(val id: String, val start: Instant, val end: Instant = start)

    private val base = Instant.parse("2023-01-01T07:15:02Z")
    private fun at(hours: Long) = base.plus(Duration.ofHours(hours))
    private fun window(index: Int) = at(72L * index) to at(72L * (index + 1))

    /**
     * Health Connect as far as a read goes: records by start time, ties by id, in pages with a
     * token, all counted. [overlapping] also returns a record that began before the range and
     * runs into it, which a Health Connect might do and the platform's does not.
     */
    private inner class Source(var records: List<Rec>, val pageSize: Int, val overlapping: Boolean = false) {
        var calls = 0
        var fail: (() -> Exception?)? = null
        val asked = mutableListOf<Pair<Instant, Instant>>()

        fun inRange(from: Instant, to: Instant) = records
            .filter { it.start < to && (it.start >= from || (overlapping && it.end > from)) }
            .sortedWith(compareBy({ it.start }, { it.id }))

        fun page(from: Instant, to: Instant, token: String?, few: Boolean): RecordPage<Rec> {
            calls++
            asked += from to to
            fail?.invoke()?.let { throw it }
            val skip = token?.toInt() ?: 0
            val all = inRange(from, to)
            val page = all.drop(skip).take(if (few) FEW_RECORDS else pageSize)
            return RecordPage(page, (skip + page.size).takeIf { it < all.size }?.toString())
        }
    }

    private var clock = 0L

    private fun buffer(source: Source, until: Instant, holdsSamples: Boolean = false) =
        ReadAheadBuffer(until, holdsSamples, { it.start }, { it.id }, { clock }) { from, to, token, few -> source.page(from, to, token, few) }

    private fun ids(records: List<Rec>) = records.map { it.id }

    @Test
    fun `a type without records costs one call for the whole job, with samples or without`() = runBlocking {
        listOf(false, true).forEach { holdsSamples ->
            val source = Source(emptyList(), pageSize = 5000)
            val buffer = buffer(source, until = at(72 * 479), holdsSamples = holdsSamples)
            repeat(479) { assertTrue(window(it).let { (from, to) -> buffer.read(from, to) }.records.isEmpty()) }
            assertEquals("samples $holdsSamples", 1, source.calls)
        }
    }

    @Test
    fun `a type with records costs a call per page, and nothing for a window asked again`() = runBlocking {
        val source = Source(List(23_000) { Rec("%05d".format(it), base.plus(Duration.ofMinutes(90L * it))) }, pageSize = 5000)
        val windows = 479
        val buffer = buffer(source, until = at(72L * windows))
        repeat(windows) {
            val (from, to) = window(it)
            val first = buffer.read(from, to)
            assertEquals(ids(source.inRange(from, to)), ids(first.records))
            val again = buffer.read(from, to)
            assertEquals("a second payload of the window", ids(first.records), ids(again.records))
            assertEquals("reads nothing", 0, again.pageCount)
        }
        assertEquals(5, source.calls)
    }

    @Test
    fun `every window gets what a read of that window alone returns`() = runBlocking {
        val random = Random(303)
        repeat(200) { round ->
            val windows = 1 + random.nextInt(12)
            val until = at(72L * windows)
            // Clustered, with ties and records exactly on a bound, and long ones across bounds.
            val records = List(random.nextInt(300)) {
                val start = when (random.nextInt(4)) {
                    0 -> at(72L * random.nextInt(windows + 1))
                    1 -> at(random.nextInt(72).toLong())
                    else -> base.plusMillis((random.nextDouble() * 72 * windows * 3_600_000).toLong())
                }
                Rec("%03d".format(it), start, start.plus(Duration.ofHours(random.nextInt(100).toLong())))
            }
            val source = Source(records, pageSize = 1 + random.nextInt(40))
            val holdsSamples = random.nextBoolean()
            val buffer = buffer(source, until, holdsSamples)
            repeat(windows) {
                val (from, to) = window(it)
                assertEquals("round $round, window $it, samples $holdsSamples", ids(source.inRange(from, to)), ids(buffer.read(from, to).records))
            }
        }
    }

    @Test
    fun `where a read also returns what runs into its range, no record is lost`() = runBlocking {
        val night = Rec("night", at(-4), at(4))
        val across = Rec("across", at(70), at(80))
        val source = Source(listOf(night, across, Rec("late", at(100))), pageSize = 2, overlapping = true)
        listOf(false, true).forEach { holdsSamples ->
            val buffer = buffer(source, until = at(72 * 3), holdsSamples = holdsSamples)
            assertEquals(listOf("night", "across"), ids(buffer.read(at(0), at(72)).records))
            assertEquals(listOf("late"), ids(buffer.read(at(72), at(144)).records))
            assertEquals(emptyList<String>(), ids(buffer.read(at(144), at(216)).records))
        }
    }

    @Test
    fun `it holds a window and a page at most, and stops reading once the window is served`() = runBlocking {
        val source = Source(List(100_000) { Rec("%06d".format(it), base.plusSeconds(60L * it)) }, pageSize = 1000)
        val buffer = buffer(source, until = at(72 * 23))
        assertEquals("five pages of 1000 for a window of 4320", 5, buffer.read(at(0), at(72)).pageCount)
        repeat(23) { index ->
            window(index).let { (from, to) -> assertEquals(4320, buffer.read(from, to).records.size) }
            assertTrue("window $index: ${buffer.heldCount} held", buffer.heldCount in 4320..5320)
        }
    }

    /**
     * Records that hold an hour of heart rate at one a second, on a Health Connect that takes as
     * long as the samples in a page: a window alone comes back in time, two do not. A read that is
     * given up still runs to its end there, and the next one waits for it, so it fails too.
     */
    @Test
    fun `a type with dense samples is never asked for more than Health Connect returns in time`() = runBlocking {
        val windows = 20
        val perRecord = 3600
        val limit = 10_000L
        val source = Source(List(72 * windows) { Rec("%05d".format(it), at(it.toLong())) }, pageSize = 1000)
        var busyUntil = 0L
        val buffer = ReadAheadBuffer(at(72L * windows), true, { it.start }, { it.id }, { clock }) { from, to, token, few ->
            val page = source.page(from, to, token, few)
            val done = maxOf(clock, busyUntil) + page.records.size * perRecord * 6_000L / 259_200
            busyUntil = done
            if (done - clock > limit) {
                clock += limit
                throw java.io.IOException("did not answer within 10 s")
            }
            clock = done
            page
        }
        repeat(windows) { index ->
            val (from, to) = window(index)
            assertEquals("window $index", ids(source.inRange(from, to)), ids(buffer.read(from, to).records))
            assertTrue("window $index: ${buffer.heldCount} held", buffer.heldCount <= 72 + FEW_RECORDS)
        }
    }

    @Test
    fun `a type with samples costs a call per window when there are many, and less when there are few`() = runBlocking {
        fun calls(perWindow: (Int) -> Int): Int {
            val windows = 480
            val source = Source((0 until windows).flatMap { w -> List(perWindow(w)) { Rec("$w-$it", at(72L * w + 1 + it)) } }, pageSize = 1000)
            val buffer = buffer(source, until = at(72L * windows), holdsSamples = true)
            runBlocking { repeat(windows) { window(it).let { (from, to) -> assertEquals(ids(source.inRange(from, to)), ids(buffer.read(from, to).records)) } } }
            return source.calls
        }
        assertEquals("72 in every window: one to find out, then one per window", 481, calls { 72 })
        assertEquals("three in every window", 481, calls { 3 })
        assertEquals("one in every other window", 80, calls { it % 2 })
        assertTrue("two in every window", calls { 2 } <= 321)
        assertEquals("five in every tenth window: far ahead again after each", 120, calls { if (it % 10 == 0) 5 else 0 })
    }

    @Test
    fun `a gap is found with one read, however long`() = runBlocking {
        val source = Source(listOf(Rec("a", at(1)), Rec("b", at(72 * 400 + 5))), pageSize = 1000)
        val buffer = buffer(source, until = at(72 * 479), holdsSamples = true)
        val seen = (0 until 479).flatMap { index -> window(index).let { (from, to) -> ids(buffer.read(from, to).records) } }
        assertEquals(listOf("a", "b"), seen)
        assertTrue("${source.calls} calls", source.calls <= 8)
    }

    @Test
    fun `a read that fails throws, keeps what was read, and goes on where it stopped`() = runBlocking {
        val source = Source(List(40) { Rec("%02d".format(it), at(6L * it)) }, pageSize = 10)
        val buffer = buffer(source, until = at(72 * 4))
        assertEquals(12, buffer.read(at(0), at(72)).records.size)
        source.fail = { java.io.IOException("API call quota exceeded") }
        assertTrue(runCatching { buffer.read(at(72), at(144)) }.exceptionOrNull() is java.io.IOException)
        source.fail = null
        assertEquals(ids(source.inRange(at(72), at(144))), ids(buffer.read(at(72), at(144)).records))
    }

    @Test
    fun `a type that could not be looked up is not an empty type`() = runBlocking {
        val source = Source(emptyList(), pageSize = 1000).apply { fail = { SecurityException("no permission") } }
        val buffer = buffer(source, until = at(72 * 4), holdsSamples = true)
        repeat(2) { assertTrue(runCatching { buffer.read(at(0), at(72)) }.exceptionOrNull() is SecurityException) }
    }

    @Test
    fun `a record written into a later window is seen once the read is too old`() = runBlocking {
        val source = Source(emptyList(), pageSize = 1000)
        val buffer = buffer(source, until = at(72 * 4))
        buffer.read(at(0), at(72))
        source.records = listOf(Rec("backdated", at(80)), Rec("later", at(150)))
        clock += READ_AHEAD_MAX_AGE.toMillis() + 1
        assertEquals(listOf("backdated"), ids(buffer.read(at(72), at(144)).records))
        clock -= 5_000
        assertEquals("a clock set back is no reason to trust the read", listOf("later"), ids(buffer.read(at(144), at(216)).records))
        assertEquals(3, source.calls)
    }

    @Test
    fun `a page out of order is refused`() = runBlocking {
        val buffer = ReadAheadBuffer<Rec>(at(720), false, { it.start }, { it.id }, { clock }) { _, _, _, _ ->
            RecordPage(listOf(Rec("b", at(5)), Rec("a", at(1))), null)
        }
        assertTrue(runCatching { buffer.read(at(0), at(72)) }.exceptionOrNull() is UnorderedPageException)
    }
}
