package com.owen282000.lifedashboard

import android.app.usage.UsageEvents

/** One usage event, decoupled from [UsageEvents.Event] so the aggregation can be unit tested. */
data class UsageEventSnapshot(
    val packageName: String,
    val className: String?,
    val eventType: Int,
    val timestampMs: Long
)

/** Foreground time of one package within a day, plus the last event seen for it. */
data class PackageForeground(
    val foregroundMs: Long,
    val lastUsedMs: Long
)

/** Foreground time per package within one slot of a day, see [ScreenTimeSessions.slots]. */
data class UsageSlot(
    val startMs: Long,
    val foregroundMs: Map<String, Long>
)

/**
 * Turns a day's usage events into per-package foreground time.
 *
 * A package is in the foreground while at least one of its activities is resumed, so sessions
 * are tracked per activity and only closed when the last resumed activity of the package pauses
 * or stops. Screen off, keyguard and shutdown end every open session, which keeps a missed
 * ACTIVITY_PAUSED from being counted until the end of the day. A screen saver is no use of the
 * phone and is skipped, see [DREAM_ACTIVITY_CLASS]. The event constants are inlined at compile
 * time; on devices too old to emit the newer ones the branch simply never matches.
 */
@Suppress("InlinedApi")
object ScreenTimeSessions {

    /** Packages that are never reported, matching what Digital Wellbeing hides. */
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    /**
     * Launchers of the common phone makers. Since Android 11 the HOME query only sees packages the
     * manifest's queries block lists, and that block stays limited to Health Connect, so on most
     * phones the query finds nothing and the launcher has to be known by name. A launcher that is
     * not here counts as an app.
     */
    val KNOWN_LAUNCHER_PACKAGES = setOf(
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher",
        "com.miui.home",
        "com.mi.android.globallauncher",
        "net.oneplus.launcher",
        "com.oppo.launcher",
        "com.bbk.launcher2",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "com.motorola.launcher3",
        "com.sonymobile.home",
        "com.nothing.launcher",
        "com.asus.launcher",
        "com.lge.launcher3",
        "com.transsion.hilauncher",
        "com.microsoft.launcher",
        "com.teslacoilsw.launcher"
    )

    /**
     * The activity Android shows a screen saver in. It runs in the screen saver's own package,
     * so the usage events report it as use of that app: a phone on its charger for two hours
     * had two hours of screen time. Digital Wellbeing leaves it out, and so do the sessions
     * here. Matched on the class, not on the package: Clock and Photos offer a screen saver and
     * are also used for real, and that use still counts.
     */
    const val DREAM_ACTIVITY_CLASS = "android.service.dreams.DreamActivity"

    /**
     * The launchers among the activities that answer the HOME intent, given as package and
     * activity name. Settings answers it too, with FallbackHome, the screen Android shows
     * before the phone is unlocked after a restart; counting that as a launcher hid every
     * minute spent in Settings. It is left out, and so is every other FallbackHome.
     */
    fun launcherPackages(homeActivities: List<Pair<String, String>>): Set<String> =
        homeActivities.filterNot { (_, activity) -> activity.endsWith(".FallbackHome") }.map { it.first }.toSet()

    /**
     * How long before the start of a day its events are read. A session that began before
     * midnight (or the day boundary) and ended after it has its resume there; without it the
     * pause has nothing to pair with and the minutes after midnight are lost. Bounded, so that
     * on a phone before Android 9, which reports no screen off, an evening's missed pause cannot
     * open the whole next day.
     */
    const val CARRY_OVER_MS = 6 * 60 * 60 * 1000L

    /** Where to start reading the events of the day that starts at [dayStartMs]. */
    fun queryStartMs(dayStartMs: Long): Long = dayStartMs - CARRY_OVER_MS

    /**
     * [events] are the day's events in time order, read from [queryStartMs]: the ones before
     * [dayStartMs] only open sessions, whose time counts from the start of the day.
     */
    fun aggregate(
        events: List<UsageEventSnapshot>,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long,
        excludedPackages: Set<String> = emptySet()
    ): Map<String, PackageForeground> {
        val foreground = mutableMapOf<String, Long>()
        val lastUsed = sessions(events, dayStartMs, dayEndMs, nowMs, excludedPackages) { packageName, startMs, endMs ->
            foreground[packageName] = (foreground[packageName] ?: 0L) + (endMs - startMs)
        }

        // A session carried over from before the day was in use when the day started.
        return foreground.mapValues { (packageName, ms) ->
            PackageForeground(ms, maxOf(lastUsed[packageName] ?: dayEndMs, dayStartMs))
        }
    }

    /** The length of a slot: a quarter of an hour. */
    const val SLOT_MS = 15 * 60 * 1000L

    /**
     * The same sessions as [aggregate], cut at every quarter of an hour: per slot the foreground
     * time of each package, oldest slot first, and only the slots with use. A session that runs
     * over a quarter is split there, and one that crosses the start or the end of the day counts
     * only for its part inside the day, as in [aggregate].
     *
     * Slots are cut on the epoch, not on the local clock. Every time zone is a multiple of a
     * quarter of an hour from UTC, so the two fall together, and a day with a change of clock
     * needs no special case: the hour that happens twice is four slots twice, each at its own
     * instant.
     */
    fun slots(
        events: List<UsageEventSnapshot>,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long,
        excludedPackages: Set<String> = emptySet(),
        slotMs: Long = SLOT_MS
    ): List<UsageSlot> {
        val perSlot = sortedMapOf<Long, MutableMap<String, Long>>()
        sessions(events, dayStartMs, dayEndMs, nowMs, excludedPackages) { packageName, startMs, endMs ->
            var from = startMs
            while (from < endMs) {
                val slotStart = Math.floorDiv(from, slotMs) * slotMs
                val to = minOf(endMs, slotStart + slotMs)
                val slot = perSlot.getOrPut(slotStart) { mutableMapOf() }
                slot[packageName] = (slot[packageName] ?: 0L) + (to - from)
                from = to
            }
        }
        return perSlot.map { (startMs, foregroundMs) -> UsageSlot(startMs, foregroundMs) }
    }

    /**
     * How long each package showed a screen saver in [events], which are in time order. The
     * totals Android keeps per package (queryAndAggregateUsageStats) count a screen saver as
     * use of its app, and this is what to take off them.
     *
     * So it is counted as Android counts it there, from the resume of [DREAM_ACTIVITY_CLASS]
     * to its pause or stop. Shutdown ends it too. Screen off and the keyguard do not, unlike in
     * [aggregate]: Android reports the screen as off before a screen saver starts, the phone
     * can lock while one shows, and Android's totals count on through both. One still showing
     * when the events run out counts up to [nowMs].
     */
    fun screenSaverForeground(events: List<UsageEventSnapshot>, nowMs: Long): Map<String, Long> {
        val foreground = mutableMapOf<String, Long>()
        val showingSince = mutableMapOf<String, Long>()

        fun close(packageName: String, atMs: Long) {
            val start = showingSince.remove(packageName) ?: return
            if (atMs > start) foreground[packageName] = (foreground[packageName] ?: 0L) + (atMs - start)
        }

        for (event in events) {
            if (event.eventType == UsageEvents.Event.DEVICE_SHUTDOWN) {
                showingSince.keys.toList().forEach { close(it, event.timestampMs) }
                continue
            }
            if (event.className != DREAM_ACTIVITY_CLASS) continue
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> showingSince.putIfAbsent(event.packageName, event.timestampMs)
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> close(event.packageName, event.timestampMs)
            }
        }

        showingSince.keys.toList().forEach { close(it, nowMs) }
        return foreground
    }

    /**
     * Pairs the resume and pause events and hands every closed session to [onSession], already
     * cut to the day and never empty. Returns the last event seen per package.
     */
    private fun sessions(
        events: List<UsageEventSnapshot>,
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long,
        excludedPackages: Set<String>,
        onSession: (packageName: String, startMs: Long, endMs: Long) -> Unit
    ): Map<String, Long> {
        val lastUsed = mutableMapOf<String, Long>()
        val resumedActivities = mutableMapOf<String, MutableSet<String>>()
        val packageStart = mutableMapOf<String, Long>()

        fun close(packageName: String, atMs: Long) {
            val start = packageStart.remove(packageName) ?: return
            resumedActivities.remove(packageName)
            val effectiveStart = maxOf(start, dayStartMs)
            val effectiveEnd = minOf(atMs, dayEndMs)
            if (effectiveEnd > effectiveStart) onSession(packageName, effectiveStart, effectiveEnd)
        }

        for (event in events) {
            // A screen saver opens no session, and its pause is no last use of its app.
            if (event.className == DREAM_ACTIVITY_CLASS) continue
            when (event.eventType) {
                // Device-wide events: nothing can be in the foreground after these.
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.KEYGUARD_SHOWN,
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    packageStart.keys.toList().forEach { close(it, event.timestampMs) }
                }

                // ACTIVITY_RESUMED shares its value with the older MOVE_TO_FOREGROUND.
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (event.packageName in excludedPackages) continue
                    val activities = resumedActivities.getOrPut(event.packageName) { mutableSetOf() }
                    if (activities.isEmpty()) {
                        packageStart.putIfAbsent(event.packageName, event.timestampMs)
                    }
                    activities.add(event.className ?: "")
                    lastUsed[event.packageName] = event.timestampMs
                }

                // ACTIVITY_PAUSED shares its value with the older MOVE_TO_BACKGROUND.
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    if (event.packageName in excludedPackages) continue
                    val activities = resumedActivities[event.packageName]
                    if (activities != null) {
                        activities.remove(event.className ?: "")
                        if (activities.isEmpty()) close(event.packageName, event.timestampMs)
                    }
                    lastUsed[event.packageName] = event.timestampMs
                }
            }
        }

        // Still open when the events run out: count up to now, never past the end of the day.
        packageStart.keys.toList().forEach { close(it, minOf(dayEndMs, nowMs)) }
        return lastUsed
    }
}
