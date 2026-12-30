package com.owen282000.lifedashboard

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * Whether the app is on screen, told by its own activities.
 *
 * Without READ_HEALTH_DATA_IN_BACKGROUND Health Connect does not read other apps' records for an app
 * that is no longer in front. Today it refuses the read; the one Android 14 came with answers it as if
 * there were none, with no error to tell that from a phone without data (#307). It asks Android at every call, so a read counts only when the app was in front from before it
 * until after it: when [visit] is the same number at both ends.
 *
 * Resumed, and not just started: an activity hears that it is stopped up to seconds after it left
 * the screen, and that it is paused before anything takes its place.
 */
object AppInFront : Application.ActivityLifecycleCallbacks {

    private val resumed = mutableSetOf<Any>()
    private var visits = 0L

    @Volatile
    private var onEnter: () -> Unit = {}

    /** A number for this stay in front, another one for the next; null while the app is not in front. */
    @Volatile
    var visit: Long? = null
        private set

    /** Follows [application]'s activities, and calls [onEnter] on the main thread each time the app comes to the front. */
    fun follow(application: Application, onEnter: () -> Unit) {
        this.onEnter = onEnter
        application.unregisterActivityLifecycleCallbacks(this)
        application.registerActivityLifecycleCallbacks(this)
    }

    internal fun entered(screen: Any) {
        if (!resumed.add(screen) || resumed.size > 1) return
        visit = ++visits
        onEnter()
    }

    internal fun left(screen: Any) {
        if (resumed.remove(screen) && resumed.isEmpty()) visit = null
    }

    override fun onActivityResumed(activity: Activity) = entered(activity)
    override fun onActivityPaused(activity: Activity) = left(activity)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
