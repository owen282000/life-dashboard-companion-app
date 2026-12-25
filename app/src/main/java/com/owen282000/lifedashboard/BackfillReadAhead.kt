package com.owen282000.lifedashboard

import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import java.time.Duration
import java.time.Instant
import kotlin.reflect.KClass

/**
 * How long a backfill may go on using what it read ahead. A record that is written or changed in
 * that time is missed by the windows served from the read, although they say they are complete,
 * and one that is deleted is still sent. That could always happen to a window just sent; this
 * bounds how much longer it can. The regular sync makes up for a deletion, and for a record of the
 * week before its last read ([LookbackWindow]); an older one takes another backfill.
 */
internal val READ_AHEAD_MAX_AGE: Duration = Duration.ofMinutes(1)

/**
 * How many records one read ahead asks for of a type whose records hold samples, see
 * [ReadAheadBuffer]. A record can hold a day of them, so this is no more than a window can.
 */
internal const val FEW_RECORDS = 3

/** One page of a read, oldest record first; [nextToken] is null or empty when the range holds no more. */
data class RecordPage<R>(val records: List<R>, val nextToken: String?)

/**
 * Reads one record type once for many backfill windows (issue #303). Health Connect's quota
 * counts calls, whatever a call returns, so asking for each window apart costs a call per type
 * per window, also for the types that hold nothing. Here a read runs from the window on to the
 * end of the backfill, one page at a time, and each window is served from the pages read: a type
 * without records costs one call, one with records about a call per page, and the later payloads
 * of a dense window cost none. That is per run of the job, and again each time the read is older
 * than [READ_AHEAD_MAX_AGE].
 *
 * A page is oldest first, so every record that starts before the page's last one has been read:
 * that is how far windows can be served before the next page is needed. No window is ever served
 * on less, so an empty answer means Health Connect said so for that window. A read that fails
 * throws, and never looks like an empty one.
 *
 * With [holdsSamples] a page of records says nothing about its size: a day of heart rate can be
 * one record of 86,400 samples, and Health Connect takes seconds for a window of those. A read
 * that takes too long is given up, but Health Connect finishes it first and the next read waits
 * for it. So such a type is only ever asked for [FEW_RECORDS] ahead, or for the window alone, as
 * without reading ahead. The few cover many windows when records are rare and one call when there
 * are none; a window with more of them costs its own read.
 *
 * Holds the records from the asked window on: at most a window and a page of them, or a window and
 * [FEW_RECORDS]. Windows are asked in order; one before the last asked starts over. Free of Health
 * Connect types, so it is tested on the JVM.
 */
class ReadAheadBuffer<R>(
    /** The end of the backfill; nothing after it is read. */
    private val until: Instant,
    /** Whether one record can hold many samples. */
    private val holdsSamples: Boolean,
    private val timeOf: (R) -> Instant,
    private val idOf: (R) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    /** One page of the records from `from` up to `to`; `few` asks for a page of [FEW_RECORDS]. */
    private val readPage: suspend (from: Instant, to: Instant, token: String?, few: Boolean) -> RecordPage<R>
) {
    private val held = LinkedHashMap<String, R>()
    private var heldFrom = Instant.MIN

    /** Every record that starts before this moment, and not before the first window asked, has been read. */
    private var covered = Instant.MIN

    // The read under way: from and up to where, where it goes on, and what was known when it began.
    private var rangeStart = Instant.MIN
    private var rangeEnd = Instant.MIN
    private var token: String? = null
    private var rangeFloor = Instant.MIN
    private var rangeLast = Instant.MIN
    private var few = holdsSamples

    private var startedAt: Long? = null

    /** How many records are in memory. */
    internal val heldCount: Int get() = held.size

    /**
     * The records Health Connect returns for [from] up to [to]; [PagedResult.pageCount] is what
     * this call had to read for it, 0 when all of it was read before.
     */
    suspend fun read(from: Instant, to: Instant): PagedResult<R> {
        val age = startedAt?.let { clock() - it }
        if (from < heldFrom || (age != null && age !in 0..READ_AHEAD_MAX_AGE.toMillis())) startOver()
        if (startedAt == null) startedAt = clock()
        if (from > heldFrom) {
            held.values.removeAll { timeOf(it) < from }
            heldFrom = from
        }
        var pages = 0
        while (covered < to) {
            step(from, to)
            pages++
        }
        return PagedResult(held.values.filter { timeOf(it) < to }, pages)
    }

    private fun startOver() {
        held.clear()
        heldFrom = Instant.MIN
        covered = Instant.MIN
        token = null
        few = holdsSamples
        startedAt = null
    }

    /** Reads one page more: of the read under way, or the first of the next one. */
    private suspend fun step(from: Instant, to: Instant) {
        if (token == null) {
            rangeStart = maxOf(from, covered)
            rangeEnd = if (holdsSamples && !few) to else maxOf(until, to)
            rangeFloor = covered
            rangeLast = Instant.MIN
        }
        val page = readPage(rangeStart, rangeEnd, token, few)
        var last = rangeLast
        page.records.forEach {
            val time = timeOf(it)
            if (time < last) throw UnorderedPageException()
            last = time
        }
        // What starts before the read began was read before, or belongs to no window still to come.
        page.records.forEach { if (timeOf(it) >= rangeFloor) held[idOf(it)] = it }
        rangeLast = last
        token = page.nextToken?.takeIf { it.isNotEmpty() }
        covered = if (token == null) rangeEnd else maxOf(covered, last)
        if (few && covered < to) {
            // More than a few in this window: the rest of it in a read of its own.
            few = false
            token = null
        } else if (holdsSamples && token == null) {
            // Few in this window, so probably few in the next: look further ahead again.
            few = held.size < FEW_RECORDS
        }
    }
}

/** Health Connect returned a page that is not oldest first, so it does not say how far it reaches. */
class UnorderedPageException : IllegalStateException("Health Connect returned records out of order")

/**
 * What one run of a backfill read ahead, per record type. It lives as long as the run
 * and is never stored: a job that resumes, hours later or after an update of the app, asks Health
 * Connect again.
 */
class BackfillReadAhead(val until: Instant) {

    private val buffers = mutableMapOf<KClass<out Record>, ReadAheadBuffer<out Record>>()
    private val perWindow = mutableSetOf<KClass<out Record>>()
    private var access: Set<String>? = null

    /**
     * What a read under [grantedPermissions] may be served from: this, or null when each window has
     * to be read by itself.
     *
     * Everything read under other permissions is forgotten. History access granted or taken back
     * while the backfill runs changes what Health Connect returns, without an error: a type that
     * looked empty before may not be.
     *
     * Without background access the answer also depends on whether the app is in front, which no
     * permission shows. While it is not, Health Connect can return only what this app wrote
     * itself, without an error. Read ahead, that would make every later window look empty, also
     * after the user came back.
     */
    fun under(grantedPermissions: Set<String>): BackfillReadAhead? {
        if (access != grantedPermissions) buffers.clear()
        access = grantedPermissions
        return takeIf { HealthConnectManager.BACKGROUND_PERMISSION in grantedPermissions }
    }

    /** False once [giveUp] was called for the type: every window then reads it for itself. */
    fun serves(type: KClass<out Record>): Boolean = type !in perWindow

    @Suppress("UNCHECKED_CAST")
    fun <T : Record> bufferOf(type: KClass<T>, create: (holdsSamples: Boolean) -> ReadAheadBuffer<T>): ReadAheadBuffer<T> =
        buffers.getOrPut(type) { create(type in HOLDS_SAMPLES) } as ReadAheadBuffer<T>

    fun giveUp(type: KClass<out Record>) {
        perWindow += type
        buffers -= type
    }

    companion object {
        /** The types whose records hold many samples each, up to a day of them in one record. */
        private val HOLDS_SAMPLES: Set<KClass<out Record>> = setOf(
            HeartRateRecord::class, SpeedRecord::class, PowerRecord::class,
            CyclingPedalingCadenceRecord::class, StepsCadenceRecord::class, SkinTemperatureRecord::class
        )
    }
}
