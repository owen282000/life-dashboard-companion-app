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

    // ==================== Screen savers (#288) ====================

    /** The activity Android shows a screen saver in. It runs in the screen saver's own package. */
    private val dreamActivity = "android.service.dreams.DreamActivity"
    private val dreamApp = "com.google.assistant.hubui"
    private val clock = "com.google.android.deskclock"

    @Test
    fun `a screen saver is not screen time`() {
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 10, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 10, pkg = dreamApp, cls = dreamActivity)
        )
        assertEquals(emptyMap<String, PackageForeground>(), result)
    }

    @Test
    fun `a screen saver that screen off ends or that still shows is not counted either`() {
        val endedByScreenOff = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 120, pkg = "android", cls = null)
        )
        assertEquals(emptyMap<String, PackageForeground>(), endedByScreenOff)

        val stillShowing = ScreenTimeSessions.aggregate(
            listOf(ev(UsageEvents.Event.ACTIVITY_RESUMED, 100, pkg = dreamApp, cls = dreamActivity)),
            dayStart, dayEnd, nowMs = dayStart + 160 * minute
        )
        assertEquals(emptyMap<String, PackageForeground>(), stillShowing)
    }

    @Test
    fun `the app under a screen saver counts up to it and again from its return`() {
        // The screen saver comes over the weather app after 10 minutes and shows for two hours.
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 10),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 10),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 130, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 130),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 130, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 135)
        )
        assertEquals(setOf("com.example.weather"), result.keys)
        assertEquals(15 * minute, result.getValue("com.example.weather").foregroundMs)
        assertEquals(dayStart + 135 * minute, result.getValue("com.example.weather").lastUsedMs)
    }

    @Test
    fun `a screen saver over midnight counts on neither day`() {
        // 23:30 to 00:45, with the resume in the hours read before the start of the day.
        val timeline = listOf(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, -30, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 45, pkg = dreamApp, cls = dreamActivity)
        )
        assertEquals(emptyMap<String, PackageForeground>(), readDay(timeline, dayStart))
        assertEquals(emptyMap<String, PackageForeground>(), readDay(timeline, dayStart - 24 * 60 * minute))
    }

    @Test
    fun `the screen saver of an app that is also used leaves only the real use`() {
        // The Clock app is open for 5 minutes, its own screen saver shows for an hour, and the
        // user comes back to the Clock app for another 5. Both run in the Clock app's package.
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 5, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 5, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 5, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 65, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 65, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 65, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 70, pkg = clock, cls = "com.android.deskclock.DeskClock")
        )
        assertEquals(10 * minute, result.getValue(clock).foregroundMs)
        assertEquals(dayStart + 70 * minute, result.getValue(clock).lastUsedMs)

        // The same with the screen saver's events ahead of the app's (reversed order).
        val reversed = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 5, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 5, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 65, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 65, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 70, pkg = clock, cls = "com.android.deskclock.DeskClock")
        )
        assertEquals(10 * minute, reversed.getValue(clock).foregroundMs)
    }

    @Test
    fun `a screen saver does not move the last use of its app`() {
        // The Clock app is left at minute 5; its screen saver then shows until the screen goes
        // off an hour later. The pause and stop of the screen saver are no use of the app.
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 5, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 5, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 5, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 65, pkg = "android", cls = null),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 65, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 65, pkg = clock, cls = dreamActivity)
        )
        assertEquals(5 * minute, result.getValue(clock).foregroundMs)
        assertEquals(dayStart + 5 * minute, result.getValue(clock).lastUsedMs)
    }

    @Test
    fun `only the screen saver activity of Android is left out`() {
        // An app's own activity with a name like it, and an event without a class name, count.
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, cls = "com.example.weather.DreamActivity"),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 4, cls = "com.example.weather.DreamActivity"),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10, pkg = "com.example.chat", cls = null),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 13, pkg = "com.example.chat", cls = null)
        )
        assertEquals(4 * minute, result.getValue("com.example.weather").foregroundMs)
        assertEquals(3 * minute, result.getValue("com.example.chat").foregroundMs)
    }

    @Test
    fun `a screen saver is in no slot`() {
        val alone = slots(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 40, pkg = dreamApp, cls = dreamActivity)
        )
        assertTrue(alone.isEmpty())

        // Around use of an app, and of the screen saver's own app: only the quarters with that use.
        val events = arrayOf(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 10),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 10),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 130, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 130, pkg = clock, cls = "com.android.deskclock.DeskClock"),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 130, pkg = clock, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 135, pkg = clock, cls = "com.android.deskclock.DeskClock")
        )
        val result = slots(*events)
        assertEquals(listOf(dayStart, dayStart + 120 * minute), result.map { it.startMs })
        assertEquals(
            listOf(mapOf("com.example.weather" to 10 * minute), mapOf(clock to 5 * minute)),
            result.map { it.foregroundMs }
        )
        val perPackage = aggregate(*events).mapValues { it.value.foregroundMs }
        val fromSlots = result.flatMap { it.foregroundMs.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.sum() }
        assertEquals(perPackage, fromSlots)
    }

    @Test
    fun `the order a phone reports a screen saver in leaves only the app's minutes`() {
        // As a Pixel reports it: the screen counts as off before the app under the screen saver
        // pauses and the screen saver resumes. On a tap the app resumes before the screen counts
        // as on, and the screen saver stops last.
        val result = aggregate(
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 10, pkg = "android", cls = null),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 10),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 10, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 130, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 130),
            ev(UsageEvents.Event.SCREEN_INTERACTIVE, 130, pkg = "android", cls = null),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 130, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 134)
        )
        assertEquals(setOf("com.example.weather"), result.keys)
        assertEquals(14 * minute, result.getValue("com.example.weather").foregroundMs)
        assertEquals(dayStart + 134 * minute, result.getValue("com.example.weather").lastUsedMs)
    }

    @Test
    fun `a screen saver over the lock screen is not counted`() {
        // The phone is locked and put on its charger: two hours of screen saver, and no app.
        val result = aggregate(
            ev(UsageEvents.Event.KEYGUARD_SHOWN, 0, pkg = "android", cls = null),
            ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 0, pkg = "android", cls = null),
            ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_PAUSED, 120, pkg = dreamApp, cls = dreamActivity),
            ev(UsageEvents.Event.ACTIVITY_STOPPED, 120, pkg = dreamApp, cls = dreamActivity)
        )
        assertEquals(emptyMap<String, PackageForeground>(), result)
    }

    @Test
    fun `a screen saver that resumes twice as it starts is not counted`() {
        // Android can resume, pause and resume a screen saver within milliseconds as it starts.
        fun dream(type: Int, ms: Long) = UsageEventSnapshot(dreamApp, dreamActivity, type, dayStart + ms)
        val result = aggregate(
            dream(UsageEvents.Event.ACTIVITY_RESUMED, 0),
            dream(UsageEvents.Event.ACTIVITY_PAUSED, 3),
            dream(UsageEvents.Event.ACTIVITY_RESUMED, 5),
            dream(UsageEvents.Event.ACTIVITY_PAUSED, 60 * minute),
            dream(UsageEvents.Event.ACTIVITY_STOPPED, 60 * minute)
        )
        assertEquals(emptyMap<String, PackageForeground>(), result)
    }

    // What Android's own totals per package count for a screen saver, for the app picker.

    @Test
    fun `the time a screen saver showed is known per package`() {
        // The Clock app for 5 minutes, its screen saver for an hour, the Clock app again, and
        // later another app's screen saver for half an hour in two parts.
        val result = ScreenTimeSessions.screenSaverForeground(
            listOf(
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = clock, cls = "com.android.deskclock.DeskClock"),
                ev(UsageEvents.Event.ACTIVITY_PAUSED, 5, pkg = clock, cls = "com.android.deskclock.DeskClock"),
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 5, pkg = clock, cls = dreamActivity),
                ev(UsageEvents.Event.ACTIVITY_PAUSED, 65, pkg = clock, cls = dreamActivity),
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 65, pkg = clock, cls = "com.android.deskclock.DeskClock"),
                ev(UsageEvents.Event.ACTIVITY_STOPPED, 65, pkg = clock, cls = dreamActivity),
                ev(UsageEvents.Event.ACTIVITY_PAUSED, 70, pkg = clock, cls = "com.android.deskclock.DeskClock"),
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 100, pkg = dreamApp, cls = dreamActivity),
                ev(UsageEvents.Event.ACTIVITY_STOPPED, 110, pkg = dreamApp, cls = dreamActivity),
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 200, pkg = dreamApp, cls = dreamActivity),
                ev(UsageEvents.Event.ACTIVITY_PAUSED, 220, pkg = dreamApp, cls = dreamActivity),
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 300),
                ev(UsageEvents.Event.ACTIVITY_PAUSED, 330)
            ),
            now
        )
        assertEquals(mapOf(clock to 60 * minute, dreamApp to 30 * minute), result)
    }

    @Test
    fun `the time a screen saver showed runs through screen off and the lock screen`() {
        // Android's totals do not end a screen saver there, so neither does what is taken off them:
        // the screen counts as off before it starts, and the phone locks a moment later.
        val result = ScreenTimeSessions.screenSaverForeground(
            listOf(
                ev(UsageEvents.Event.SCREEN_NON_INTERACTIVE, 0, pkg = "android", cls = null),
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = dreamApp, cls = dreamActivity),
                ev(UsageEvents.Event.KEYGUARD_SHOWN, 1, pkg = "android", cls = null),
                ev(UsageEvents.Event.ACTIVITY_PAUSED, 120, pkg = dreamApp, cls = dreamActivity),
                ev(UsageEvents.Event.SCREEN_INTERACTIVE, 120, pkg = "android", cls = null),
                ev(UsageEvents.Event.ACTIVITY_STOPPED, 120, pkg = dreamApp, cls = dreamActivity)
            ),
            now
        )
        assertEquals(mapOf(dreamApp to 120 * minute), result)
    }

    @Test
    fun `the time a screen saver showed ends on shutdown, and at now while it still shows`() {
        val shutdown = ScreenTimeSessions.screenSaverForeground(
            listOf(
                ev(UsageEvents.Event.ACTIVITY_RESUMED, 0, pkg = dreamApp, cls = dreamActivity),
                ev(UsageEvents.Event.DEVICE_SHUTDOWN, 30, pkg = "android", cls = null),
                ev(UsageEvents.Event.DEVICE_STARTUP, 40, pkg = "android", cls = null)
            ),
            now
        )
        assertEquals(mapOf(dreamApp to 30 * minute), shutdown)

        val stillShowing = ScreenTimeSessions.screenSaverForeground(
            listOf(ev(UsageEvents.Event.ACTIVITY_RESUMED, 100, pkg = dreamApp, cls = dreamActivity)),
            nowMs = dayStart + 160 * minute
        )
        assertEquals(mapOf(dreamApp to 60 * minute), stillShowing)
    }

    @Test
    fun `a screen saver that resumes twice shows once, and a pause without a resume is nothing`() {
        fun dream(type: Int, ms: Long) = UsageEventSnapshot(dreamApp, dreamActivity, type, dayStart + ms)
        val bounce = ScreenTimeSessions.screenSaverForeground(
            listOf(
                dream(UsageEvents.Event.ACTIVITY_RESUMED, 0),
                dream(UsageEvents.Event.ACTIVITY_PAUSED, 3),
                dream(UsageEvents.Event.ACTIVITY_RESUMED, 5),
                dream(UsageEvents.Event.ACTIVITY_PAUSED, 60 * minute),
                dream(UsageEvents.Event.ACTIVITY_STOPPED, 60 * minute)
            ),
            now
        )
        assertEquals(mapOf(dreamApp to 60 * minute - 2), bounce)

        // The log starts while a screen saver shows: its resume is gone, so its length is unknown.
        val noResume = ScreenTimeSessions.screenSaverForeground(
            listOf(ev(UsageEvents.Event.ACTIVITY_PAUSED, 45, pkg = dreamApp, cls = dreamActivity)),
            now
        )
        assertEquals(emptyMap<String, Long>(), noResume)
    }
}
