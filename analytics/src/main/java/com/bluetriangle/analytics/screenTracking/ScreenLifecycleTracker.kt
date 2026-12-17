package com.bluetriangle.analytics.screenTracking

import com.bluetriangle.analytics.Timer
import com.bluetriangle.analytics.model.Screen

internal interface ScreenLifecycleTracker {

    fun onLoadStarted(screen: Screen, automated: Boolean = false)

    fun onLoadEnded(screen: Screen, automated: Boolean = false)

    fun onViewStarted(screen: Screen, automated: Boolean = false)

    fun onViewEnded(screen: Screen, automated: Boolean = false)

    /**
     * The screen lost focus (onPause). Its view is not ended yet: the next lifecycle event decides
     * whether it is sent (navigation, close), held (app to background) or continued (same screen
     * resumes). See SDK-364.
     */
    fun onViewPaused(screen: Screen, automated: Boolean = false)

    /** The screen is no longer visible (onStop). [isFinishing] is true when it is being closed. */
    fun onViewStopped(screen: Screen, isFinishing: Boolean, automated: Boolean = false)

    /** The screen instance is destroyed. [isFinishing] is false when the system will recreate it. */
    fun onViewDestroyed(screen: Screen, isFinishing: Boolean, automated: Boolean = false)

    /** The last visible Activity of the app stopped: the app went to the background. */
    fun onAppBackgrounded()

    /** The first Activity started after the app was in the background. */
    fun onAppForegrounded()

    /**
     * An Activity is stopping to be recreated for a configuration change (rotation, dark mode,
     * locale, window resize). Its paused screens keep their views for the recreated instances.
     */
    fun onConfigurationChanging()

    /**
     * A screen tracked outside the Activity lifecycle (a navigation hook) left composition. Ends its
     * view, unless its Activity is being recreated for a configuration change.
     */
    fun onViewDisposed(screen: Screen, automated: Boolean = false)

    fun generateMetaData(screen: Screen, timer: Timer)

    fun setGroupName(groupName: String)

    fun setNewGroup(groupName: String)

    fun reportJSHang(screen: Screen, durationMs: Long)

    fun destroy()
}