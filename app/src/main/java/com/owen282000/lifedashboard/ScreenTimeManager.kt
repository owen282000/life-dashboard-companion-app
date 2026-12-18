package com.owen282000.lifedashboard

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

data class ScreenTimeData(
    val date: LocalDate,
    /** Every app's foreground time, also of apps a [ScreenTimeAppFilter] leaves out. */
    val totalScreenTimeMs: Long,
    val apps: List<AppUsageData>,
    /** The sum of [apps] once a filter is on; null without one (see [ScreenTimeAppFilter.apply]). */
    val filteredScreenTimeMs: Long? = null,
    /** The day's use per quarter of an hour, oldest first, only the quarters with use. */
    val slots: List<ScreenTimeSlot> = emptyList()
)

/**
 * One quarter of an hour of a day. [totalMs] is every app's foreground time in it, as
 * [ScreenTimeData.totalScreenTimeMs] is for the day; [apps] are the ones that are sent.
 */
data class ScreenTimeSlot(
    val start: Instant,
    val totalMs: Long,
    val apps: List<SlotAppUsage>
)

data class SlotAppUsage(
    val packageName: String,
    val timeMs: Long
)

data class AppUsageData(
    val packageName: String,
    val appName: String,
    val totalTimeMs: Long,
    val lastUsed: Instant
)

class ScreenTimeManager(
    private val context: Context,
    private val preferencesManager: PreferencesManager
) {

    private val usageStatsManager: UsageStatsManager by lazy {
        context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    }

    private val packageManager: PackageManager by lazy {
        context.packageManager
    }

    private val demoDays: List<ScreenTimeDemo.Day>? by lazy { ScreenTimeDemo.read(context) }

    /**
     * System UI and the launcher are hidden, as Digital Wellbeing does. A screen saver is left
     * out too, but by its activity and not by package, see [ScreenTimeSessions.DREAM_ACTIVITY_CLASS].
     */
    private val excludedPackages: Set<String> by lazy {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launchers = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    home,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY)
            }.map { it.activityInfo.packageName to it.activityInfo.name }
        } catch (e: Exception) {
            emptyList()
        }
        ScreenTimeSessions.launcherPackages(launchers) + ScreenTimeSessions.KNOWN_LAUNCHER_PACKAGES +
            ScreenTimeSessions.SYSTEM_UI_PACKAGE
    }

    /**
     * Get the logical date for a given timestamp, respecting day boundary.
     * If time is before day boundary hour (e.g., 4 AM), it counts as previous day.
     */
    private fun getLogicalDate(timestampMs: Long, zone: ZoneId): LocalDate {
        val instant = Instant.ofEpochMilli(timestampMs)
        val localDateTime = instant.atZone(zone).toLocalDateTime()

        return if (preferencesManager.useScreenTimeDayBoundary() &&
                   localDateTime.hour < preferencesManager.getScreenTimeDayBoundaryHour()) {
            localDateTime.toLocalDate().minusDays(1)
        } else {
            localDateTime.toLocalDate()
        }
    }

    /**
     * Get the start timestamp for a logical day (at day boundary hour).
     */
    private fun getDayStartMs(date: LocalDate, zone: ZoneId): Long {
        val boundaryHour = if (preferencesManager.useScreenTimeDayBoundary()) {
            preferencesManager.getScreenTimeDayBoundaryHour()
        } else {
            0
        }
        return date.atTime(LocalTime.of(boundaryHour, 0))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
    }

    /**
     * Get the end timestamp for a logical day (at day boundary hour of next day).
     */
    private fun getDayEndMs(date: LocalDate, zone: ZoneId): Long {
        val boundaryHour = if (preferencesManager.useScreenTimeDayBoundary()) {
            preferencesManager.getScreenTimeDayBoundaryHour()
        } else {
            0
        }
        return date.plusDays(1).atTime(LocalTime.of(boundaryHour, 0))
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
    }

    /** The day it is now as Screen Time counts it, with the day boundary. */
    fun logicalToday(): LocalDate = getLogicalDate(System.currentTimeMillis(), ZoneId.systemDefault())

    fun hasPermission(): Boolean {
        val appOpsManager = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOpsManager.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOpsManager.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun readScreenTimeData(lookbackDays: Int = 7): Result<List<ScreenTimeData>> {
        return try {
            if (!hasPermission()) {
                return Result.failure(Exception("Usage stats permission not granted"))
            }

            val result = mutableListOf<ScreenTimeData>()
            val zone = ZoneId.systemDefault()

            // Get logical "today" based on day boundary
            val now = System.currentTimeMillis()
            val today = getLogicalDate(now, zone)
            demoDays?.let { return Result.success(ScreenTimeDemo.data(it, today, now)) }

            // Query each day separately using UsageEvents for accurate timing
            for (dayOffset in 0 until lookbackDays) {
                val targetDate = today.minusDays(dayOffset.toLong())

                // Day boundaries in milliseconds (respecting day boundary hour)
                val dayStart = getDayStartMs(targetDate, zone)
                val dayEnd = getDayEndMs(targetDate, zone)

                // Pair resume and pause events per activity; see ScreenTimeSessions for the rules.
                // Read from before the day starts, so a session that crosses it is found.
                val events = readEvents(ScreenTimeSessions.queryStartMs(dayStart), dayEnd)
                val perPackage = ScreenTimeSessions.aggregate(events, dayStart, dayEnd, now, excludedPackages)

                val appUsageList = perPackage
                    .filter { it.value.foregroundMs > 60000 } // > 1 minute
                    .map { (packageName, usage) ->
                        AppUsageData(
                            packageName = packageName,
                            appName = getAppName(packageName),
                            totalTimeMs = usage.foregroundMs,
                            lastUsed = Instant.ofEpochMilli(usage.lastUsedMs)
                        )
                    }
                    .sortedByDescending { it.totalTimeMs }

                if (appUsageList.isNotEmpty()) {
                    val totalScreenTime = appUsageList.sumOf { it.totalTimeMs }
                    // The same sessions per quarter of an hour. Every app counts here, also one
                    // with a minute or less that day: short use is most of what a late hour holds.
                    val slots = ScreenTimeSessions.slots(events, dayStart, dayEnd, now, excludedPackages).map { slot ->
                        ScreenTimeSlot(
                            start = Instant.ofEpochMilli(slot.startMs),
                            totalMs = slot.foregroundMs.values.sum(),
                            apps = slot.foregroundMs
                                .map { (packageName, ms) -> SlotAppUsage(packageName, ms) }
                                .sortedByDescending { it.timeMs }
                        )
                    }
                    result.add(
                        ScreenTimeData(
                            date = targetDate,
                            totalScreenTimeMs = totalScreenTime,
                            apps = appUsageList,
                            slots = slots
                        )
                    )
                }
            }

            Result.success(result.sortedByDescending { it.date })
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** The usage events between [startMs] and [endMs], in time order, as far back as Android keeps them. */
    private fun readEvents(startMs: Long, endMs: Long): List<UsageEventSnapshot> {
        val events = mutableListOf<UsageEventSnapshot>()
        val usageEvents = usageStatsManager.queryEvents(startMs, endMs)
        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            val packageName = event.packageName ?: continue
            events.add(UsageEventSnapshot(packageName, event.className, event.eventType, event.timeStamp))
        }
        return events
    }

    /**
     * The apps the picker for [ScreenTimeAppFilter] offers: every app in the foreground for more
     * than a minute over the last [days], most used first, with System UI, the launcher and
     * screen savers left out as everywhere else. Only what the usage statistics report, so it
     * needs no wider package visibility (see [getAppName]).
     *
     * The aggregated statistics count a session only once its app has left the foreground, so
     * the app in front right now can be missing from them while the payload, built from the
     * events, already has it. The week a sync sends is added, so every app that can be sent can
     * be chosen.
     */
    fun recentApps(days: Int = PICKER_DAYS): List<AppChoice> {
        if (!hasPermission()) return emptyList()
        return try {
            val now = System.currentTimeMillis()
            val since = now - days * 24L * 60 * 60 * 1000
            // The aggregated statistics count a screen saver as use of its app. The events say
            // how long one showed, and that comes off. Android keeps the events for fewer days
            // than these statistics, so a screen saver from before the oldest event stays in.
            val screenSavers = ScreenTimeSessions.screenSaverForeground(readEvents(since, now), now)
            val month = usageStatsManager.queryAndAggregateUsageStats(since, now)
                .filterKeys { it !in excludedPackages }
                .mapValues { (packageName, stats) ->
                    (stats.totalTimeInForeground - (screenSavers[packageName] ?: 0L)).coerceAtLeast(0L)
                }
                .filterValues { it > 60000 }
            val week = readScreenTimeData(LOOKBACK_DAYS).getOrNull().orEmpty()
                .flatMap { it.apps }
                .groupBy { it.packageName }
                .mapValues { (_, apps) -> apps.sumOf { it.totalTimeMs } }
            (month.keys + week.keys)
                .map { packageName ->
                    val ms = maxOf(month[packageName] ?: 0L, week[packageName] ?: 0L)
                    AppChoice(packageName, getAppName(packageName), ms / 60000)
                }
                .sortedByDescending { it.minutes }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** A display name for [packageName], resolved as for the payload. */
    fun appName(packageName: String): String = getAppName(packageName)

    /**
     * Resolves a display name for a package that UsageStatsManager already reported.
     *
     * Do NOT add `QUERY_ALL_PACKAGES` or widen the manifest's `<queries>` to make this easier.
     * Google Play's permitted uses for broad package visibility are limited to device search,
     * antivirus, file managers and browsers; usage tracking is not among them, so declaring it
     * risks removal from the store. Looking up only packages that already came back from
     * PACKAGE_USAGE_STATS needs no extra visibility.
     *
     * When a label cannot be resolved (a package the app cannot see, or one uninstalled since
     * the event was recorded), fall back to the package name. Never widen visibility instead.
     * ManifestPermissionsTest enforces this.
     */
    private fun getAppName(packageName: String): String {
        demoDays?.flatMap { it.apps }?.firstOrNull { it.packageName == packageName }?.let { return it.name }
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageName, 0)
            }
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            fallbackAppName(packageName)
        }
    }

    companion object {
        const val LOOKBACK_DAYS = 7

        /** How far back the app picker looks for apps that were used. */
        const val PICKER_DAYS = 30

        private val GENERIC_SEGMENTS = setOf("android", "app", "apps", "mobile", "client", "main", "release", "prod", "free", "pro", "lite")

        /**
         * A readable stand-in for a package the app cannot see: the last segment that says
         * something. `org.wakingup.android` becomes `wakingup`, not `android`; `com.example`
         * becomes `example`; a package with nothing but generic segments falls back to itself.
         */
        fun fallbackAppName(packageName: String): String {
            // The first segment is the TLD-style prefix (com, org, io) and never a name.
            val segments = packageName.split('.').filter { it.isNotBlank() }.drop(1)
            return segments.lastOrNull { it.lowercase() !in GENERIC_SEGMENTS } ?: packageName
        }
    }
}
