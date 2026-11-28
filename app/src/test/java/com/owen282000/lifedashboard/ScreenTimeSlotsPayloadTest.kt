package com.owen282000.lifedashboard

import android.app.usage.UsageEvents
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * `slots` in the Screen Time payload: use per quarter of an hour, per app. The Before bed card
 * reads this shape as it is, so the keys, the offset in `start` and the decimals are pinned here.
 */
class ScreenTimeSlotsPayloadTest {

    private val amsterdam = "Europe/Amsterdam"
    private val today = LocalDate.parse("2026-11-19")

    private fun slot(start: String, vararg apps: Pair<String, Long>) =
        ScreenTimeSlot(Instant.parse(start), apps.sumOf { it.second }, apps.map { SlotAppUsage(it.first, it.second) })

    private fun day(date: LocalDate, vararg slots: ScreenTimeSlot) = ScreenTimeData(
        date = date,
        totalScreenTimeMs = 196 * 60_000L,
        apps = listOf(AppUsageData("com.google.android.youtube", "YouTube", 120 * 60_000L, Instant.parse("2026-11-19T22:27:00Z"))),
        slots = slots.toList()
    )

    private fun days(list: List<ScreenTimeData>, slotsFrom: LocalDate?, timezone: String = amsterdam): List<JsonObject> =
        Json.parseToJsonElement(
            ScreenTimeSyncManager.buildJsonPayload(list, "1.35.0", "Google Pixel 8", 1, timezone = timezone, slotsFrom = slotsFrom)
        ).jsonObject.getValue("screen_time").jsonArray.map { it.jsonObject }

    @Test
    fun `a slot is a start with its offset, minutes with one decimal and its apps`() {
        val evening = day(today, slot("2026-11-19T22:15:00Z", "com.google.android.youtube" to 546_000L, "com.whatsapp" to 198_000L))
        val body = ScreenTimeSyncManager.buildJsonPayload(listOf(evening), "1.35.0", "Google Pixel 8", 1, timezone = amsterdam, slotsFrom = today)

        assertTrue(
            body,
            body.contains(
                """"slot_minutes":15,"slots":[{"start":"2026-11-19T23:15:00+01:00","minutes":12.4,""" +
                    """"apps":[{"package":"com.google.android.youtube","minutes":9.1},{"package":"com.whatsapp","minutes":3.3}]}]"""
            )
        )
        // The day itself is as it was.
        val json = days(listOf(evening), today).single()
        assertEquals(196L, json.getValue("total_screen_time_minutes").jsonPrimitive.long)
        assertEquals(120L, json.getValue("apps").jsonArray.single().jsonObject.getValue("minutes").jsonPrimitive.long)
    }

    @Test
    fun `the first sync sends the slots of all seven days, later ones of today and yesterday`() {
        val week = (0L..6L).map { day(today.minusDays(it), slot("2026-11-19T22:15:00Z", "com.whatsapp" to 60_000L)) }

        assertEquals(today.minusDays(6), ScreenTimeSyncManager.slotsFrom(today, lastDelivered = null))
        val first = days(week, ScreenTimeSyncManager.slotsFrom(today, lastDelivered = null))
        assertEquals(7, first.count { it.containsKey("slots") && it.containsKey("slot_minutes") })

        // An ordinary sync: the last one delivered today's slots, or yesterday's.
        for (delivered in listOf(today, today.minusDays(1))) {
            assertEquals(today.minusDays(1), ScreenTimeSyncManager.slotsFrom(today, delivered))
        }
        val later = days(week, ScreenTimeSyncManager.slotsFrom(today, today))
        assertEquals(listOf("2026-11-19", "2026-11-18"), slotDates(later))
        assertFalse(later[2].containsKey("slot_minutes"))
        assertEquals(7, later.size)
    }

    private fun slotDates(days: List<JsonObject>) = days.filter { it.containsKey("slots") }.map { it.getValue("date").jsonPrimitive.content }

    @Test
    fun `after days without a delivery the slots go out from the last day that was delivered`() {
        val week = (0L..6L).map { day(today.minusDays(it), slot("2026-11-19T22:15:00Z", "com.whatsapp" to 60_000L)) }

        // A gap of four days: the day delivered last may not have been over then, so five days.
        val fourDays = days(week, ScreenTimeSyncManager.slotsFrom(today, today.minusDays(4)))
        assertEquals(listOf("2026-11-19", "2026-11-18", "2026-11-17", "2026-11-16", "2026-11-15"), slotDates(fourDays))

        // A gap of ten days: no further back than the week a payload holds.
        assertEquals(today.minusDays(6), ScreenTimeSyncManager.slotsFrom(today, today.minusDays(10)))
        assertEquals(7, slotDates(days(week, ScreenTimeSyncManager.slotsFrom(today, today.minusDays(10)))).size)
        assertEquals(7, slotDates(days(week, ScreenTimeSyncManager.slotsFrom(today, today.minusDays(6)))).size)
    }

    @Test
    fun `a delivered day in the future, after the clock was set back, sends the usual two`() {
        assertEquals(today.minusDays(1), ScreenTimeSyncManager.slotsFrom(today, today.plusDays(3)))
    }

    @Test
    fun `a payload built without a first day for slots carries none`() {
        val json = days(listOf(day(today, slot("2026-11-19T22:15:00Z", "com.whatsapp" to 60_000L))), slotsFrom = null).single()
        assertFalse(json.containsKey("slots"))
        assertFalse(json.containsKey("slot_minutes"))
    }

    @Test
    fun `a covered day without slots says so with an empty list`() {
        val json = days(listOf(day(today)), today).single()
        assertTrue(json.getValue("slots").jsonArray.isEmpty())
        assertEquals(15L, json.getValue("slot_minutes").jsonPrimitive.long)
    }

    @Test
    fun `short use keeps its decimal, a few seconds are left out, and a slot holds at most its length`() {
        val json = days(
            listOf(
                day(
                    today,
                    slot("2026-11-19T21:00:00Z", "com.whatsapp" to 20_000L, "com.example.glance" to 2_000L),
                    slot("2026-11-19T21:15:00Z", "com.example.glance" to 2_000L),
                    // Two apps side by side for the whole quarter.
                    slot("2026-11-19T21:30:00Z", "com.example.video" to 900_000L, "com.example.notes" to 900_000L)
                )
            ),
            today
        ).single().getValue("slots").jsonArray.map { it.jsonObject }

        assertEquals(2, json.size)
        assertEquals(0.4, json[0].getValue("minutes").jsonPrimitive.double, 0.0)
        assertEquals(listOf("com.whatsapp"), json[0].getValue("apps").jsonArray.map { it.jsonObject.getValue("package").jsonPrimitive.content })
        assertEquals(15.0, json[1].getValue("minutes").jsonPrimitive.double, 0.0)
        assertEquals(2, json[1].getValue("apps").jsonArray.size)
    }

    @Test
    fun `the hour that happens twice when the clock goes back is two sets of slots`() {
        // 25 October 2026, Europe/Amsterdam: 03:00 summer time becomes 02:00 winter time. The
        // day of the 24th runs from 04:00 to 04:00 and is 25 hours long.
        val zone = ZoneId.of(amsterdam)
        val dayStart = LocalDateTime.parse("2026-10-24T04:00:00").atZone(zone).toInstant().toEpochMilli()
        val dayEnd = LocalDateTime.parse("2026-10-25T04:00:00").atZone(zone).toInstant().toEpochMilli()
        assertEquals(25 * 60 * 60_000L, dayEnd - dayStart)

        val resumed = Instant.parse("2026-10-25T00:50:00Z").toEpochMilli() // 02:50 summer time
        val paused = Instant.parse("2026-10-25T01:20:00Z").toEpochMilli() // 02:20 winter time, half an hour later
        val cut = ScreenTimeSessions.slots(
            listOf(
                UsageEventSnapshot("com.example.video", "Main", UsageEvents.Event.ACTIVITY_RESUMED, resumed),
                UsageEventSnapshot("com.example.video", "Main", UsageEvents.Event.ACTIVITY_PAUSED, paused)
            ),
            dayStart, dayEnd, dayEnd
        )
        val data = day(
            LocalDate.parse("2026-10-24"),
            *cut.map { s -> ScreenTimeSlot(Instant.ofEpochMilli(s.startMs), s.foregroundMs.values.sum(), s.foregroundMs.map { SlotAppUsage(it.key, it.value) }) }.toTypedArray()
        )
        val slots = days(listOf(data), data.date).single().getValue("slots").jsonArray.map { it.jsonObject }

        assertEquals(
            listOf("2026-10-25T02:45:00+02:00", "2026-10-25T02:00:00+01:00", "2026-10-25T02:15:00+01:00"),
            slots.map { it.getValue("start").jsonPrimitive.content }
        )
        assertEquals(listOf(10.0, 15.0, 5.0), slots.map { it.getValue("minutes").jsonPrimitive.double })
    }

    @Test
    fun `the clock going forward leaves the missing hour without slots`() {
        // 29 March 2026: 02:00 becomes 03:00, so 01:45 winter time is followed by 03:00 summer time.
        val zone = ZoneId.of(amsterdam)
        val dayStart = LocalDateTime.parse("2026-03-28T04:00:00").atZone(zone).toInstant().toEpochMilli()
        val dayEnd = LocalDateTime.parse("2026-03-29T04:00:00").atZone(zone).toInstant().toEpochMilli()
        val cut = ScreenTimeSessions.slots(
            listOf(
                UsageEventSnapshot("com.example.video", "Main", UsageEvents.Event.ACTIVITY_RESUMED, Instant.parse("2026-03-29T00:50:00Z").toEpochMilli()),
                UsageEventSnapshot("com.example.video", "Main", UsageEvents.Event.ACTIVITY_PAUSED, Instant.parse("2026-03-29T01:10:00Z").toEpochMilli())
            ),
            dayStart, dayEnd, dayEnd
        )
        val data = day(
            LocalDate.parse("2026-03-28"),
            *cut.map { s -> ScreenTimeSlot(Instant.ofEpochMilli(s.startMs), s.foregroundMs.values.sum(), emptyList()) }.toTypedArray()
        )
        assertEquals(
            listOf("2026-03-29T01:45:00+01:00", "2026-03-29T03:00:00+02:00"),
            days(listOf(data), data.date).single().getValue("slots").jsonArray.map { it.jsonObject.getValue("start").jsonPrimitive.content }
        )
    }
}
