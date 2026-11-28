package com.owen282000.lifedashboard

import android.app.usage.UsageEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Screen time session pairing. A user reported per-app minutes far above Digital Wellbeing
 * (a weather app at 905 minutes on a day with 4 hours of real use); these tests pin the rules
 * that keep a missed pause, overlapping activities or system packages from inflating totals.
 */
class ScreenTimeSessionsTest {

    private val dayStart = 1_800_000_000_000L
    private val minute = 60_000L
    private val dayEnd = dayStart + 24 * 60 * minute
    private val now = dayEnd + 60 * minute

    private fun ev(type: Int, min: Long, pkg: String = "com.example.weather", cls: String? = "Main") =
        UsageEventSnapshot(pkg, cls, type, dayStart + min * minute)

    private fun aggregate(vararg events: UsageEventSnapshot, excluded: Set<String> = emptySet()) =
        ScreenTimeSessions.aggregate(events.toList(), dayStart, dayEnd, now, excluded)

    @Test
    fun resumeAndPauseCountTheTimeBetween() {
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 25)
        )
        assertEquals(15 * minute, result.getValue("com.example.weather").foregroundMs)
        assertEquals(dayStart + 25 * minute, result.getValue("com.example.weather").lastUsedMs)
    }

    @Test
    fun screenOffEndsASessionWhosePauseWasNeverRecorded() {
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 14, pkg = "android", cls = null),
            ev(UsageEvents.Event.SCREEN_INTERACTIVE, 600, pkg = "android", cls = null)
        )
        assertEquals(4 * minute, result.getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun keyguardAndShutdownAlsoEndOpenSessions() {
        val keyguard = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.KEYGUARD_SHOWN, 3, pkg = "android", cls = null)
        )
        assertEquals(3 * minute, keyguard.getValue("com.example.weather").foregroundMs)

        val shutdown = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.DEVICE_SHUTDOWN, 7, pkg = "android", cls = null),
            ev(UsageEvents.Event.DEVICE_STARTUP, 9, pkg = "android", cls = null)
        )
        assertEquals(7 * minute, shutdown.getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun stoppedWithoutPausedClosesTheSession() {
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 5)
        )
        assertEquals(5 * minute, result.getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun stoppedAfterPausedDoesNotCountTwice() {
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 5),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 6)
        )
        assertEquals(5 * minute, result.getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun activitiesOfOnePackageFormOneSession() {
        // Main opens Detail: Main pauses, Detail resumes, later Detail pauses and Main resumes,
        // and finally Main leaves. The package was in the foreground the whole 20 minutes.
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, cls = "Main"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 5, cls = "Main"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 5, cls = "Detail"),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 5, cls = "Main"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 15, cls = "Detail"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 15, cls = "Main"),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 15, cls = "Detail"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 20, cls = "Main")
        )
        assertEquals(20 * minute, result.getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun overlappingActivitiesDoNotOverwriteOrLoseTheSession() {
        // Detail resumes before Main pauses (reversed order): the package stays open until the
        // last resumed activity leaves.
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, cls = "Main"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10, cls = "Detail"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 10, cls = "Main"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 30, cls = "Detail")
        )
        assertEquals(30 * minute, result.getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun pauseWithoutResumeIsIgnored() {
        val result = aggregate(ev(UsageEvents.Event.ACTIVITY_PAUSED, 30))
        assertNull(result["com.example.weather"])
    }

    @Test
    fun sessionOpenAtEndOfEventsCountsUpToNowButNeverPastDayEnd() {
        val pastDay = aggregate(ev(UsageEvents.Event.ACTIVITY_RESUMED, 23 * 60 + 30))
        assertEquals(30 * minute, pastDay.getValue("com.example.weather").foregroundMs)

        val today = ScreenTimeSessions.aggregate(
            listOf(ev(UsageEvents.Event.ACTIVITY_RESUMED, 100)),
            dayStart, dayEnd, nowMs = dayStart + 112 * minute
        )
        assertEquals(12 * minute, today.getValue("com.example.weather").foregroundMs)
    }

    /** What ScreenTimeManager hands over for the day at [start]: the events UsageStatsManager returns for its query. */
    private fun readDay(timeline: List<UsageEventSnapshot>, start: Long) =
        ScreenTimeSessions.aggregate(
            timeline.filter { it.timestampMs >= ScreenTimeSessions.queryStartMs(start) && it.timestampMs < start + 24 * 60 * minute },
            start, start + 24 * 60 * minute, now
        )

    @Test
    fun aSessionAcrossMidnightCountsOnBothDays() {
        // 23:50 to 00:05: the query for the new day starts before midnight and finds the resume.
        val timeline = listOf(ev(UsageEvents.Event.ACTIVITY_RESUMED, -10), ev(UsageEvents.Event.ACTIVITY_PAUSED, 5))

        val today = readDay(timeline, dayStart).getValue("com.example.weather")
        assertEquals(5 * minute, today.foregroundMs)
        assertEquals(dayStart + 5 * minute, today.lastUsedMs)
        assertEquals(10 * minute, readDay(timeline, dayStart - 24 * 60 * minute).getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun aSessionStillOpenFromBeforeMidnightIsLastUsedAtTheStartOfTheDay() {
        val result = readDay(listOf(ev(UsageEvents.Event.ACTIVITY_RESUMED, -30)), dayStart).getValue("com.example.weather")
        assertEquals(24 * 60 * minute, result.foregroundMs)
        assertEquals(dayStart, result.lastUsedMs)
    }

    @Test
    fun aSessionThatEndedBeforeMidnightIsNotCounted() {
        val timeline = listOf(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, -40),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, -20),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, -15, pkg = "b"),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, -5, pkg = "android", cls = null),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 30, pkg = "b")
        )
        assertEquals(emptyMap<String, PackageForeground>(), readDay(timeline, dayStart))
    }

    @Test
    fun aResumeBeforeTheCarryOverIsNotRead() {
        // A pause without its resume: on a phone without screen-off events an evening's missed
        // pause must not open the whole next day.
        val carryOver = ScreenTimeSessions.CARRY_OVER_MS / minute
        val timeline = listOf(ev(UsageEvents.Event.ACTIVITY_RESUMED, -carryOver - 1), ev(UsageEvents.Event.ACTIVITY_PAUSED, 10 * 60))
        assertNull(readDay(timeline, dayStart)["com.example.weather"])
    }

    @Test
    fun excludedPackagesNeverAppearWhileDeviceEventsStillApply() {
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = ScreenTimeSessions.SYSTEM_UI_PACKAGE),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = "com.example.launcher"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 1),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 4, pkg = "android", cls = null),
            excluded = setOf(ScreenTimeSessions.SYSTEM_UI_PACKAGE, "com.example.launcher")
        )
        assertFalse(ScreenTimeSessions.SYSTEM_UI_PACKAGE in result)
        assertFalse("com.example.launcher" in result)
        assertEquals(3 * minute, result.getValue("com.example.weather").foregroundMs)
    }

    @Test
    fun independentPackagesAreCountedSeparately() {
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = "a"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 10, pkg = "a"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10, pkg = "b"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 25, pkg = "b"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 25, pkg = "a"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 27, pkg = "a")
        )
        assertEquals(12 * minute, result.getValue("a").foregroundMs)
        assertEquals(15 * minute, result.getValue("b").foregroundMs)
    }

    @Test
    fun `fallback app names skip generic package segments`() {
        assertEquals("wakingup", ScreenTimeManager.fallbackAppName("org.wakingup.android"))
        assertEquals("nexuslauncher", ScreenTimeManager.fallbackAppName("com.google.android.apps.nexuslauncher"))
        assertEquals("example", ScreenTimeManager.fallbackAppName("com.example"))
        assertEquals("com.android.app", ScreenTimeManager.fallbackAppName("com.android.app"))
    }

    @Test
    fun settingsIsNoLauncherAlthoughItAnswersHome() {
        val home = listOf(
            "com.google.android.apps.nexuslauncher" to "com.google.android.apps.nexuslauncher.NexusLauncherActivity",
            "com.android.settings" to "com.android.settings.FallbackHome",
            "com.sec.android.app.launcher" to "com.sec.android.app.launcher.activities.LauncherActivity"
        )
        assertEquals(
            setOf("com.google.android.apps.nexuslauncher", "com.sec.android.app.launcher"),
            ScreenTimeSessions.launcherPackages(home)
        )
    }

    @Test
    fun `the launchers of the common phones are known by name`() {
        // The HOME query finds nothing on Android 11 and later without a queries entry for it.
        assertTrue("com.google.android.apps.nexuslauncher" in ScreenTimeSessions.KNOWN_LAUNCHER_PACKAGES)
        assertTrue("com.sec.android.app.launcher" in ScreenTimeSessions.KNOWN_LAUNCHER_PACKAGES)
        assertFalse("com.android.settings" in ScreenTimeSessions.KNOWN_LAUNCHER_PACKAGES)
    }

    // ==================== Slots: the same sessions per quarter of an hour ====================

    private fun slots(vararg events: UsageEventSnapshot, excluded: Set<String> = emptySet()) =
        ScreenTimeSessions.slots(events.toList(), dayStart, dayEnd, now, excluded)

    @Test
    fun `a session over a quarter is split there`() {
        val result = slots(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 40)
        )
        assertEquals(listOf(dayStart, dayStart + 15 * minute, dayStart + 30 * minute), result.map { it.startMs })
        assertEquals(listOf(5 * minute, 15 * minute, 10 * minute), result.map { it.foregroundMs.getValue("com.example.weather") })
    }

    @Test
    fun `only the quarters with use are slots`() {
        val result = slots(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 2),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 3),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 20 * 60 + 50, pkg = "com.example.chat"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 20 * 60 + 52, pkg = "com.example.chat")
        )
        assertEquals(2, result.size)
        assertEquals(mapOf("com.example.weather" to minute), result[0].foregroundMs)
        assertEquals(dayStart + (20 * 60 + 45) * minute, result[1].startMs)
        assertEquals(mapOf("com.example.chat" to 2 * minute), result[1].foregroundMs)
        assertTrue(slots().isEmpty())
    }

    @Test
    fun `apps in the same quarter share its slot and sessions of one app add up`() {
        val result = slots(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 4),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 4, pkg = "com.example.chat"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 9, pkg = "com.example.chat"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 9),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 11)
        ).single()
        assertEquals(mapOf("com.example.weather" to 6 * minute, "com.example.chat" to 5 * minute), result.foregroundMs)
    }

    @Test
    fun `a session over the day boundary gives each day its own part`() {
        // The day runs from 04:00 to 04:00 in Europe/Amsterdam, the default boundary.
        val zone = java.time.ZoneId.of("Europe/Amsterdam")
        fun at(text: String) = java.time.LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
        val start = at("2026-11-19T04:00:00")
        val end = at("2026-11-20T04:00:00")
        val events = listOf(
            UsageEventSnapshot("com.example.video", "Main", UsageEvents.Event.ACTIVITY_RESUMED, at("2026-11-20T03:50:00")),
            UsageEventSnapshot("com.example.video", "Main", UsageEvents.Event.ACTIVITY_PAUSED, at("2026-11-20T04:20:00"))
        )
        val later = at("2026-11-20T12:00:00")

        val evening = ScreenTimeSessions.slots(events, start, end, later).single()
        assertEquals(at("2026-11-20T03:45:00"), evening.startMs)
        assertEquals(10 * minute, evening.foregroundMs.getValue("com.example.video"))

        val nextDay = ScreenTimeSessions.slots(events, end, end + 24 * 60 * minute, later)
        assertEquals(listOf(at("2026-11-20T04:00:00"), at("2026-11-20T04:15:00")), nextDay.map { it.startMs })
        assertEquals(listOf(15 * minute, 5 * minute), nextDay.map { it.foregroundMs.getValue("com.example.video") })
    }

    @Test
    fun `the slots of a day add up to what aggregate counts`() {
        val events = arrayOf(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, -30),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 22),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 100, pkg = "com.example.chat"),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 131, pkg = "android", cls = null),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 24 * 60 - 5),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 24 * 60 + 5)
        )
        val perPackage = aggregate(*events).mapValues { it.value.foregroundMs }
        val fromSlots = slots(*events).flatMap { it.foregroundMs.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.sum() }
        assertEquals(perPackage, fromSlots)
        assertEquals(27 * minute, fromSlots.getValue("com.example.weather"))
    }

    @Test
    fun `a session still open is cut at now, and the launcher is in no slot`() {
        val result = ScreenTimeSessions.slots(
            listOf(
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = "com.android.launcher3"),
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 10)
            ),
            dayStart, dayEnd, dayStart + 18 * minute, setOf("com.android.launcher3")
        )
        assertEquals(listOf(mapOf("com.example.weather" to 5 * minute), mapOf("com.example.weather" to 3 * minute)), result.map { it.foregroundMs })
    }
}
