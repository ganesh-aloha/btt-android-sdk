package com.bluetriangle.analytics.screenTracking

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import com.bluetriangle.analytics.BlueTriangleConfiguration
import com.bluetriangle.analytics.Tracker
import com.bluetriangle.analytics.utility.registerFragmentLifecycleCallback
import com.bluetriangle.analytics.utility.screen
import com.bluetriangle.analytics.utility.unregisterFragmentLifecycleCallback

internal class ActivityLifecycleTracker(
    private val configuration: BlueTriangleConfiguration,
    private val screenTracker: ScreenLifecycleTracker,
    private val fragmentLifecycleTracker: FragmentLifecycleTracker,
    initiallyInForeground: Boolean = false
):Application.ActivityLifecycleCallbacks {

    companion object {
        const val TAG = "ActivityLifecycleTracker"
    }

    private var activities = arrayListOf<Activity>()

    /**
     * Started (visible) activities. When it drops to 0 the app went to the background. Counted
     * here instead of ProcessLifecycleOwner, whose ON_STOP comes ~700 ms late, after the
     * activity callbacks that need to know.
     */
    private var startedActivities = if (initiallyInForeground) 1 else 0

    fun unregister() {
        synchronized(activities) {
            activities.forEach {
                it.disableTapDetection()
                (it as? FragmentActivity)?.unregisterFragmentLifecycleCallback(fragmentLifecycleTracker)
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        logEvent("onActivityCreated", activity)
        synchronized(activities) {
            activities.add(activity)
        }
        (activity as? FragmentActivity)?.registerFragmentLifecycleCallback(fragmentLifecycleTracker)
        if(configuration.shouldDetectTap) {
            activity.enableTapDetection()
        }
        screenTracker.onLoadStarted(activity.screen, automated = true)
    }

    fun enableTapDetection() {
        synchronized(activities) {
            activities.forEach {
                it.enableTapDetection()
            }
        }
    }

    fun disableTapDetection() {
        synchronized(activities) {
            activities.forEach {
                it.disableTapDetection()
            }
        }
    }

    private fun Activity.enableTapDetection() {
        if(window.callback is TouchEventInterceptor) return
        val originalCallback = window.callback
        window.callback = TouchEventInterceptor(originalCallback)
    }

    private fun Activity.disableTapDetection() {
        Tracker.instance?.lastTouchEventTimestamp = 0L
        (window.callback as? TouchEventInterceptor)?.originalCallback?.let {
            window.callback = it
        }
    }

    override fun onActivityStarted(activity: Activity) {
        logEvent("onActivityStarted", activity)
        if (startedActivities++ == 0) {
            screenTracker.onAppForegrounded()
        }
        screenTracker.onLoadEnded(activity.screen, automated = true)
    }

    override fun onActivityResumed(activity: Activity) {
        logEvent("onActivityResumed", activity)
    }

    override fun onActivityPostResumed(activity: Activity) {
        logEvent("onActivityPostResumed", activity)
        super.onActivityPostResumed(activity)
        val screen = activity.screen
        screen.fetchTitle(activity)
        screenTracker.onViewStarted(screen, automated = true)
    }

    override fun onActivityPaused(activity: Activity) {
        logEvent("onActivityPaused", activity)
        screenTracker.onViewPaused(activity.screen, automated = true)
    }

    override fun onActivityStopped(activity: Activity) {
        logEvent("onActivityStopped", activity)
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        if (activity.isChangingConfigurations) {
            screenTracker.onConfigurationChanging()
        } else if (startedActivities == 0) {
            screenTracker.onAppBackgrounded()
        }
        screenTracker.onViewStopped(activity.screen, isFinishing = activity.isFinishing, automated = true)
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        logEvent("onActivitySaveInstanceState", activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        logEvent("onActivityDestroyed", activity)
        synchronized(activities) {
            activities.remove(activity)
        }
        activity.disableTapDetection()
        (activity as? FragmentActivity)?.unregisterFragmentLifecycleCallback(fragmentLifecycleTracker)
        screenTracker.onViewDestroyed(activity.screen, isFinishing = activity.isFinishing, automated = true)
    }

    fun logEvent(event: String, activity: Any) {
        Tracker.instance?.configuration?.logger?.info("${TAG}, $event: ${activity::class.java.simpleName}")
    }
}