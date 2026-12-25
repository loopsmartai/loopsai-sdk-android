package com.loopsai.analytics

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * App-lifecycle observation — foreground/background transitions drive the
 * session freshness check and `screen_exit`.
 *
 * Counts started activities: 0→1 = foreground (`onForeground` — touch session,
 * rotate if stale); 1→0 = background (`onBackground` — `screen_exit` for the
 * open screen). Mirrors web behavior where user activity keeps the session
 * alive and hiding the page emits the exit event.
 *
 * Configuration-change restarts (rotation) stop the last activity with
 * `isChangingConfigurations` — treated as neither background nor foreground.
 */
internal class Lifecycle(
    private val onForeground: () -> Unit,
    private val onBackground: () -> Unit,
) : Application.ActivityLifecycleCallbacks {

    private var startedCount = 0
    private var pendingConfigChange = false

    fun install(app: Application) {
        startedCount = maxOf(0, AutoTracker.activeStartedActivities)
        app.registerActivityLifecycleCallbacks(this)
    }

    fun uninstall(app: Application) {
        app.unregisterActivityLifecycleCallbacks(this)
        startedCount = 0
        pendingConfigChange = false
    }

    override fun onActivityStarted(activity: Activity) {
        startedCount++
        if (startedCount != 1) return
        if (pendingConfigChange) pendingConfigChange = false else onForeground()
    }

    override fun onActivityStopped(activity: Activity) {
        if (startedCount > 0) startedCount--
        if (startedCount != 0) return
        if (activity.isChangingConfigurations) pendingConfigChange = true else onBackground()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
