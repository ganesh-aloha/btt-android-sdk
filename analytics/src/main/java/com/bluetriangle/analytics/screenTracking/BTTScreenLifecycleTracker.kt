package com.bluetriangle.analytics.screenTracking

import android.os.Handler
import android.os.Looper
import com.bluetriangle.analytics.Constants.TIMER_MIN_PGTM
import com.bluetriangle.analytics.Timer
import com.bluetriangle.analytics.Tracker
import com.bluetriangle.analytics.checkout.event.CheckoutEvent
import com.bluetriangle.analytics.model.Screen
import com.bluetriangle.analytics.screenTracking.grouping.BTTTimerGroupManager
import com.bluetriangle.analytics.model.ScreenType
import com.bluetriangle.analytics.utility.logD

internal class BTTScreenLifecycleTracker(
    private val screenTrackingEnabled: Boolean,
    var groupingEnabled: Boolean,
    idleTime: Int,
    internal var ignoreScreens: List<String>,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Runs a block on the main thread after a delay in ms; replaceable in tests. */
    private val schedule: (delayMs: Long, block: () -> Unit) -> Unit = { delayMs, block ->
        Handler(Looper.getMainLooper()).postDelayed(block, delayMs)
    }
) : ScreenLifecycleTracker {

    private var loadStartTime = hashMapOf<String, Long>()
    private var viewStartTime = hashMapOf<String, Long>()
    private val timers = hashMapOf<String, Timer>()

    /**
     * SDK-364: when a screen is paused its view is not ended right away, because at onPause we
     * can't tell a transient pause (permission prompt, split-screen) from navigation or going to
     * the background. The next lifecycle event decides:
     *  - another screen gets a new timer (navigation, or a return to a different screen) -> send
     *  - the screen is stopped while the app stays in front, or is finishing -> send
     *  - the app goes to the background -> hold (Held) until the app returns
     *  - the same screen resumes -> continue the same timer, no new view
     * A view sent late still reports [PendingView.pausedAt] as its disappear time.
     */
    /**
     * Paused: lost focus, outcome not known yet. Held: the app went to the background.
     * Recreating: its Activity is being recreated for a configuration change (rotation, dark mode,
     * locale, window resize); the recreated screen takes the view over, so nothing is sent.
     */
    private enum class PendingState { Paused, Held, Recreating }

    private class PendingView(
        var screen: Screen,
        val grouped: Boolean,
        val pausedAt: Long,
        var state: PendingState = PendingState.Paused,
        var heldSessionId: String? = null
    )

    private val pendingViews = linkedMapOf<String, PendingView>()

    /** Disappear time of views ended after a pause, so a later regeneration (group submit) keeps it. */
    private val disappearTimes = hashMapOf<String, Long>()

    /** Time each screen spent held in the background, left out of fullTime when it continues. */
    private val backgroundDurations = hashMapOf<String, Long>()

    private var isAppInBackground = false

    /** Until when an Activity counts as being recreated after a configuration change */
    private var recreatingUntil = 0L
    private val isRecreating: Boolean get() = clock() < recreatingUntil

    /** Test hook: called whenever a view is ended, with its timer and the disappear time it reports. */
    internal var onViewFinished: (screen: Screen, timer: Timer, disappearTime: Long) -> Unit = { _, _, _ -> }
    private val TAG = this::class.java.simpleName

    var groupIdleTime = idleTime
        set(value) {
            field = value
            groupManager.groupIdleTime = value
        }

    private val groupManager = BTTTimerGroupManager(groupIdleTime)

    companion object {
        const val AUTOMATED_TIMERS_PAGE_TYPE = "ScreenTracker"
        const val AUTOMATED_TIMERS_TRAFFIC_SEGMENT = "ScreenTracker"

        /**
         * How long a screen waits to be recreated after a configuration change. One that hasn't
         * come back by then (it wasn't restored) is sent with its pause time.
         */
        internal const val RECREATION_TIMEOUT_MS = 2_000L
    }

    fun grouped(automated: Boolean): Boolean = groupingEnabled && automated

    @Synchronized
    override fun destroy() {
        // Send what is still pending instead of dropping it
        flushPendingViews(except = null)
        groupManager.destroy()
    }

    @Synchronized
    override fun onLoadStarted(screen: Screen, automated: Boolean) {
        if (!screenTrackingEnabled) return
        // A screen recreated while the app was in the background (system reclaim, "Don't keep
        // activities") takes over its held view instead of starting a new one.
        if (adoptHeldView(screen)) return
        if (shouldIgnore(screen.pageName(grouped(automated)))) {
            // An ignored screen still covers the paused one, so the paused view is over.
            flushPendingViews(except = screen.toString())
            return
        }

        logD(TAG, "onLoadStarted: $screen")
        createTimerAndCaptureLoadStartTime(screen, grouped(automated))
        Tracker.instance?.checkoutEventReporter?.onCheckoutEvent(CheckoutEvent.ClassEvent(screen.name))
    }

    @Synchronized
    override fun onLoadEnded(screen: Screen, automated: Boolean) {
        if (!screenTrackingEnabled) return
        if (shouldIgnore(screen.pageName(grouped(automated)))) return

        timers[screen.toString()]?.setPageName(screen.pageName(grouped(automated)))
        logD(TAG, "onLoadEnded: $screen")
        if (timers[screen.toString()] == null) {
            createTimerAndCaptureLoadStartTime(screen, grouped(automated))
        }
    }

    @Synchronized
    override fun onViewStarted(screen: Screen, automated: Boolean) {
        if (!screenTrackingEnabled) return
        if (shouldIgnore(screen.pageName(grouped(automated)))) return

        if (continuePendingView(screen)) return

        if (timers[screen.toString()] == null) {
            createTimerAndCaptureLoadStartTime(screen, grouped(automated))
        }
        logD(TAG, "onViewStarted: $screen")
        viewStartTime[screen.toString()] = clock()

        if(grouped(automated)) {
            // the title isn't available instantly. Hence, it's not fetched in onViewStarted instantly.
            // Once the title is stabilized then the title property in the screen would be updated and this callback will be called.
            screen.onTitleUpdated = {
                timers[screen.toString()]?.setPageName(screen.pageName(grouped(automated)))
            }
        }

        // Host Activities are isContent=false so frames go to Fragments/Compose when present;
        // Activity-only screens still receive frames when no content screens are visible.
        Tracker.instance?.jankFrameMonitor?.onScreenVisible(
            screen.toString(),
            isContent = screen.type != ScreenType.Activity
        )
    }

    @Synchronized
    private fun createTimerAndCaptureLoadStartTime(screen: Screen, isGrouped: Boolean) {
        // A new screen is on display: a paused screen went on the back stack, or the app came
        // back to a different screen than the held one. Either way their views are over.
        flushPendingViews(except = screen.toString())
        val timer = Timer(screen.pageName(isGrouped), null)
        timers[screen.toString()] = timer
        if(isGrouped) {
            groupManager.add(screen, timer)
            timer.startSilent()
        } else {
            timer.start()
        }
        loadStartTime[screen.toString()] = clock()
    }

    /**
     * Ends the view right away. Used by explicit trackers (BTTScreenTracker, navigation hooks)
     * that know the view is over; lifecycle callbacks use [onViewPaused] instead.
     */
    @Synchronized
    override fun onViewEnded(screen: Screen, automated: Boolean) {
        if (!screenTrackingEnabled) return
        if (shouldIgnore(screen.pageName(grouped(automated)))) return

        logD(TAG, "onViewEnded: $screen")
        val scr = screen.toString()
        pendingViews.remove(scr)?.let { clearHeldSnapshot(scr, it, groupToo = false) }
        endView(screen, grouped(automated), disappearTime = null, reportScreenPause = true)
    }

    @Synchronized
    override fun onViewPaused(screen: Screen, automated: Boolean) {
        if (!screenTrackingEnabled) return
        if (shouldIgnore(screen.pageName(grouped(automated)))) return

        val scr = screen.toString()
        val timer = timers[scr] ?: return
        if (pendingViews.containsKey(scr)) return

        logD(TAG, "onViewPaused: $screen")
        pendingViews[scr] = PendingView(screen, grouped(automated), pausedAt = clock())
        // Keep force-restart detection and breadcrumbs tied to the moment the screen left focus
        Tracker.instance?.onScreenPause(timer)
    }

    @Synchronized
    override fun onViewStopped(screen: Screen, isFinishing: Boolean, automated: Boolean) {
        val scr = screen.toString()
        val pending = pendingViews[scr] ?: return
        when {
            isFinishing -> endPendingView(scr)
            // Being recreated for a configuration change: the new instance takes the view over
            pending.state == PendingState.Recreating -> Unit
            // App went to the background: onAppBackgrounded() has already held it
            pending.state == PendingState.Held -> Unit
            isAppInBackground -> holdPendingView(scr, pending)
            // Stopped while the app is in front: something else covers it
            else -> endPendingView(scr)
        }
    }

    @Synchronized
    override fun onViewDestroyed(screen: Screen, isFinishing: Boolean, automated: Boolean) {
        val scr = screen.toString()
        val pending = pendingViews[scr] ?: return
        // Destroyed in the background but not finishing: the system will recreate it, so keep
        // holding and let adoptHeldView() move the view to the new instance.
        if (pending.state == PendingState.Held && !isFinishing && isAppInBackground) return
        // Destroyed for a configuration change: the recreated instance takes the view over
        if (pending.state == PendingState.Recreating && !isFinishing) return
        endPendingView(scr)
    }

    @Synchronized
    override fun onConfigurationChanging() {
        recreatingUntil = clock() + RECREATION_TIMEOUT_MS
        pendingViews.filter { it.value.state == PendingState.Paused }.forEach { (_, pending) ->
            pending.state = PendingState.Recreating
            logD(TAG, "recreating view: ${pending.screen}")
        }
        // A screen that isn't restored after the change is sent once the timeout passes
        schedule(RECREATION_TIMEOUT_MS) { endUnclaimedRecreatingViews() }
    }

    /**
     * A screen tracked outside the lifecycle (navigation hooks) left composition. While its
     * Activity is being recreated it waits to be recreated like the lifecycle screens; otherwise
     * its view ends now.
     */
    @Synchronized
    override fun onViewDisposed(screen: Screen, automated: Boolean) {
        val scr = screen.toString()
        if (screenTrackingEnabled && isRecreating && timers[scr] != null && !pendingViews.containsKey(scr) &&
            !shouldIgnore(screen.pageName(grouped(automated)))) {
            logD(TAG, "recreating view: $screen")
            pendingViews[scr] = PendingView(screen, grouped(automated), pausedAt = clock(), state = PendingState.Recreating)
            return
        }
        onViewEnded(screen, automated)
    }

    @Synchronized
    private fun endUnclaimedRecreatingViews() {
        val now = clock()
        pendingViews.filter { it.value.state == PendingState.Recreating && it.value.pausedAt < now }.keys.forEach {
            logD(TAG, "not recreated, sending view: $it")
            endPendingView(it)
        }
    }

    @Synchronized
    override fun onAppBackgrounded() {
        isAppInBackground = true
        // Mark every paused screen held first, so a group's saved copy has all their pause times
        val held = pendingViews.filter {
            it.value.state == PendingState.Paused || it.value.state == PendingState.Recreating
        }
        held.forEach { (scr, pending) -> markHeld(scr, pending) }
        held.forEach { (scr, pending) -> saveHeldSnapshot(scr, pending) }
    }

    @Synchronized
    override fun onAppForegrounded() {
        isAppInBackground = false
    }

    private fun holdPendingView(scr: String, pending: PendingView) {
        markHeld(scr, pending)
        saveHeldSnapshot(scr, pending)
    }

    private fun markHeld(scr: String, pending: PendingView) {
        pending.state = PendingState.Held
        pending.heldSessionId = Tracker.instance?.currentSessionId
        disappearTimes[scr] = pending.pausedAt
        logD(TAG, "holding view: ${pending.screen}")
    }

    /**
     * The same screen resumed after a pause or a return from the background: keep the same timer.
     * @return true if a pending view was continued
     */
    private fun continuePendingView(screen: Screen): Boolean {
        val scr = screen.toString()
        val pending = pendingViews[scr] ?: return false
        if (timers[scr] == null) {
            pendingViews.remove(scr)
            return false
        }

        if (pending.state == PendingState.Held) {
            val currentSessionId = Tracker.instance?.currentSessionId
            if (pending.heldSessionId != null && currentSessionId != null && pending.heldSessionId != currentSessionId) {
                // The session expired while in the background: the held view belongs to the old
                // session. Send it there and start a new view in the new session.
                logD(TAG, "session changed while held, sending held view: $screen")
                timers[scr]?.sessionIdOverride = pending.heldSessionId
                endPendingView(scr)
                return false
            }
            backgroundDurations[scr] = (backgroundDurations[scr] ?: 0L) + (clock() - pending.pausedAt)
            disappearTimes.remove(scr)
            clearHeldSnapshot(scr, pending, groupToo = true)
        }

        pendingViews.remove(scr)
        logD(TAG, "continuing view: $screen")
        return true
    }

    /**
     * A screen recreated by the system (destroyed in the background, or for a configuration change)
     * has a new instance id. Match it by name and type and move the pending view over to it.
     * @return true if the screen took over a held view
     */
    private fun adoptHeldView(screen: Screen): Boolean {
        val newKey = screen.toString()
        if (timers.containsKey(newKey)) return false
        val (oldKey, pending) = pendingViews.entries.firstOrNull { (key, pending) ->
            key != newKey &&
                    (pending.state == PendingState.Held || pending.state == PendingState.Recreating) &&
                    pending.screen.name == screen.name && pending.screen.type == screen.type
        }?.toPair() ?: return false
        val timer = timers.remove(oldKey) ?: return false

        logD(TAG, "recreated screen $screen takes over the view of ${pending.screen}")
        timers[newKey] = timer
        loadStartTime[oldKey]?.let { loadStartTime[newKey] = it }
        viewStartTime[oldKey]?.let { viewStartTime[newKey] = it }
        backgroundDurations[oldKey]?.let { backgroundDurations[newKey] = it }
        disappearTimes[oldKey]?.let { disappearTimes[newKey] = it }
        pendingViews.remove(oldKey)
        clearHeldSnapshot(oldKey, pending, groupToo = false)
        pending.screen = screen
        pendingViews[newKey] = pending
        if (pending.grouped) groupManager.groupOf(timer)?.replaceScreen(timer, screen)
        if (pending.state == PendingState.Held) saveHeldSnapshot(newKey, pending)
        // Jank is keyed by screen id: keep the frames counted so far under the new key
        Tracker.instance?.jankFrameMonitor?.renameScreen(oldKey, newKey)
        return true
    }

    private fun flushPendingViews(except: String?) {
        // Screens being recreated are not done yet: the recreated screens or the timeout decide
        pendingViews.filter { it.key != except && it.value.state != PendingState.Recreating }
            .keys.forEach { endPendingView(it) }
    }

    private fun endPendingView(scr: String) {
        val pending = pendingViews.remove(scr) ?: return
        // A group's saved copy stays until the group is really sent (BTTTimerGroup.submit)
        clearHeldSnapshot(scr, pending, groupToo = false)
        endView(pending.screen, pending.grouped, disappearTime = pending.pausedAt, reportScreenPause = false)
    }

    private fun saveHeldSnapshot(scr: String, pending: PendingView) {
        val tracker = Tracker.instance ?: return
        val timer = timers[scr] ?: return
        if (pending.grouped) {
            // A grouped screen is sent inside its group's beacon: save the group as it is now.
            // Screens of one group share the key, so the last save has all of them.
            val group = groupManager.groupOf(timer) ?: return
            group.buildSnapshot(tracker)?.let { tracker.heldScreenStore?.save(group.snapshotKey, it) }
            return
        }
        generateMetaData(pending.screen, timer)
        val jank = tracker.jankFrameMonitor?.getScreenMetrics(scr)
        tracker.buildHeldTimerPayload(timer, jank)?.let {
            tracker.heldScreenStore?.save(scr, it)
        }
    }

    /**
     * Removes the saved copy of a held view. For a grouped screen the copy belongs to the group,
     * and is removed only when [groupToo] is set (the view continues) or the group is sent.
     */
    private fun clearHeldSnapshot(scr: String, pending: PendingView, groupToo: Boolean) {
        val store = Tracker.instance?.heldScreenStore ?: return
        if (!pending.grouped) {
            store.remove(scr)
        } else if (groupToo) {
            timers[scr]?.let { groupManager.groupOf(it) }?.let { store.remove(it.snapshotKey) }
        }
    }

    private fun endView(screen: Screen, isGrouped: Boolean, disappearTime: Long?, reportScreenPause: Boolean) {
        val scr = screen.toString()
        val timer = timers[scr] ?: return

        val disappearTm = disappearTime ?: clock()
        if (disappearTime != null) {
            disappearTimes[scr] = disappearTime
        } else {
            disappearTimes.remove(scr)
        }

        Tracker.instance?.jankFrameMonitor?.onScreenHidden(scr)?.let { metrics ->
            timer.setJankReportFields(metrics)
        }

        generateMetaData(screen, timer)

        // Grouped screen timers aren't submitted themselves, save the group timer that is
        val submittedTimer = if(isGrouped) {
            val groupTimer = groupManager.groupTimerOf(timer)
            // A new group may already have ended this screen's timer while its view was pending
            if (!timer.hasEnded()) timer.end()
            groupTimer ?: timer
        } else {
            timer.end().submit()
            timer
        }

        if (reportScreenPause) {
            Tracker.instance?.onScreenPause(submittedTimer)
        }

        timers.remove(scr)
        onViewFinished(screen, timer, disappearTm)
    }

    override fun reportJSHang(screen: Screen, durationMs: Long) {
        Tracker.instance?.jankFrameMonitor?.recordJSHang(screen.toString(), durationMs * 1_000_000)
    }

    override fun generateMetaData(screen: Screen, timer: Timer) {
        val scr  = screen.toString()
        val loadStartTm = loadStartTime[scr] ?: 0L
        val viewStartTm = viewStartTime[scr] ?: 0L

        var confidenceRate = 100
        var confidenceMsg: String? = null

        var pgTm = viewStartTm - loadStartTm

        if(loadStartTm == 0L) {
            confidenceRate = 0
            confidenceMsg = when(screen.type) {
                ScreenType.Activity, ScreenType.Fragment -> "onCreate/onStart not called on ${screen.name}"
                ScreenType.Composable -> "Composable load time could not be calculated"
                ScreenType.ReactNative -> "React Native load time could not be calculated"
                is ScreenType.Custom -> "onLoadStarted/onLoadEnded methods were not called"
            }
        } else if(viewStartTm == 0L) {
            confidenceRate = 0
            confidenceMsg = when(screen.type) {
                ScreenType.Activity, ScreenType.Fragment -> "onResume not called on ${screen.name}"
                ScreenType.Composable -> "Composable load time could not be calculated"
                ScreenType.ReactNative -> "React Native load time could not be calculated"
                is ScreenType.Custom -> "onViewStarted method was not called"
            }
        } else if(pgTm > 20_000) {
            pgTm = 20_000
            confidenceRate = 50
            confidenceMsg = "load time calculation gone out of bounds"
        }
        val disappearTm = disappearTimes[scr] ?: clock()
        val backgroundTm = backgroundDurations[scr] ?: 0L

        val tracker = Tracker.instance
        if(tracker == null || !tracker.isGlobalFieldSet(Timer.FIELD_CONTENT_GROUP_NAME)) {
            timer.setContentGroupName(AUTOMATED_TIMERS_PAGE_TYPE)
        }
        if(tracker == null || !tracker.isGlobalFieldSet(Timer.FIELD_TRAFFIC_SEGMENT_NAME)) {
            timer.setTrafficSegmentName(AUTOMATED_TIMERS_TRAFFIC_SEGMENT)
        }

        if (timer.getField(Timer.FIELD_TRAFFIC_SEGMENT_NAME) == null || timer.getField(Timer.FIELD_TRAFFIC_SEGMENT_NAME) == "null") {
            timer.setTrafficSegmentName(AUTOMATED_TIMERS_TRAFFIC_SEGMENT)
        }

        timer.pageTimeCalculator = {
            (pgTm).coerceAtLeast(TIMER_MIN_PGTM)
        }

        timer.generateNativeAppProperties()

        timer.nativeAppProperties.loadStartTime = loadStartTm
        timer.nativeAppProperties.loadEndTime = viewStartTm
        timer.nativeAppProperties.disappearTime = disappearTm
        timer.nativeAppProperties.className = screen.name

        timer.nativeAppProperties.loadTime = viewStartTm - loadStartTm
        timer.nativeAppProperties.loadTime = pgTm
        timer.nativeAppProperties.fullTime = disappearTm - loadStartTm - backgroundTm
        timer.nativeAppProperties.screenType = screen.type
        timer.nativeAppProperties.confidenceRate = confidenceRate
        timer.nativeAppProperties.confidenceMsg = confidenceMsg
    }

    private fun shouldIgnore(name: String): Boolean {
        return ignoreScreens.contains(name)
    }

    override fun setGroupName(groupName: String) {
        if(!groupingEnabled) return

        groupManager.setGroupName(groupName)
    }

    override fun setNewGroup(groupName: String) {
        if(!groupingEnabled) return

        groupManager.setNewGroup(groupName)
    }

}
