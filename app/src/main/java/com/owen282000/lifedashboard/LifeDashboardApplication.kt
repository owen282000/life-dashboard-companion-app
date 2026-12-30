package com.owen282000.lifedashboard

import android.app.Application

open class LifeDashboardApplication : Application() {

    /** The one PreferencesManager for the process; screens and view models share it. */
    val preferencesManager: PreferencesManager by lazy { PreferencesManager(this) }

    /** Asking for a rating: nothing here, Play's In-App Review in the Google Play build (src/play). */
    open val storeReview: StoreReview get() = StoreReview.NONE

    override fun onCreate() {
        super.onCreate()

        // Both sources schedule themselves from their stored schedule: a plain interval stays
        // periodic work, a schedule with times, weekdays or quiet hours becomes self-repeating
        // one-time work. See SyncScheduler.
        SyncScheduler.rescheduleAll(this)
        BackfillWork.reviveAtAppStart(this)
        AppInFront.follow(this) { BackfillWork.goOnInFront(this) }

        ExportManager.removeStaleExports(this)
    }
}

/** The process-wide [PreferencesManager], or a fresh one when not running inside the app (tests, previews). */
fun android.content.Context.appPreferences(): PreferencesManager =
    (applicationContext as? LifeDashboardApplication)?.preferencesManager ?: PreferencesManager(this)
