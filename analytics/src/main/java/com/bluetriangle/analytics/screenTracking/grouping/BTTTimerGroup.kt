package com.bluetriangle.analytics.screenTracking.grouping

import android.os.Handler
import android.os.Looper
import com.bluetriangle.analytics.Constants.TIMER_MIN_PGTM
import com.bluetriangle.analytics.Payload
import com.bluetriangle.analytics.Timer
import com.bluetriangle.analytics.Tracker
import com.bluetriangle.analytics.model.Screen
import com.bluetriangle.analytics.screenTracking.BTTScreenLifecycleTracker.Companion.AUTOMATED_TIMERS_PAGE_TYPE
import com.bluetriangle.analytics.screenTracking.BTTScreenLifecycleTracker.Companion.AUTOMATED_TIMERS_TRAFFIC_SEGMENT
import com.bluetriangle.analytics.utility.logD
import com.bluetriangle.analytics.utility.logV

sealed class GroupingCause(val name: String, val timeInterval: Long) {
    class Timeout(timeInterval: Long): GroupingCause("timeout", timeInterval)
    class Tap(timeInterval: Long): GroupingCause("tap", timeInterval)
    class Manual(timeInterval: Long): GroupingCause("manual", timeInterval)
}

sealed class GroupNameSource(val name: String) {
    object Auto: GroupNameSource("auto")
    object NavigationTitle: GroupNameSource("navigationTitle")
    object LastChildName: GroupNameSource("lastChildName")
    object Manual: GroupNameSource("manual")
}

internal class BTTTimerGroup(
    private val namingStrategy: GroupNamingStrategy = LastTimerNameStrategy,
    groupIdleTime: Int,
    private val onCompleted: (BTTTimerGroup)-> Unit,
    private val groupingCause: GroupingCause
) {
    private var timers = mutableListOf<Pair<Screen, Timer>>()
    private var groupTimer = Timer()
    var isClosed = false
        private set
    var isSubmitted = false
        private set
    private var logger = Tracker.instance?.configuration?.logger
    private val idleTime = groupIdleTime * 1000L

    private var manualGroupName: String? = null

    private var handler = Handler(Looper.getMainLooper())
    private val closeGroupRunnable: Runnable = Runnable {
        close()
    }

    private var groupNameSource: GroupNameSource = GroupNameSource.Auto

    val startTime: Long
        get() = groupTimer.start

    /**
     * The timer that is actually submitted for this group
     */
    val timer: Timer
        get() = groupTimer

    fun contains(timer: Timer): Boolean = timers.any { it.second == timer }

    /** Points a screen timer at its recreated screen (new instance id, same timer). */
    fun replaceScreen(timer: Timer, screen: Screen) {
        val index = timers.indexOfFirst { it.second == timer }
        if (index >= 0) timers[index] = screen to timer
    }

    /** Key of this group's saved copy in [com.bluetriangle.analytics.screenTracking.HeldScreenStore]. */
    val snapshotKey: String = "group#${System.identityHashCode(this)}"

    /**
     * SDK-364: the group beacon as it would be sent right now, without sending it. Saved while a
     * screen of this group is held in the background, so the group is still sent if the process
     * dies before the app comes back. Child views (GroupChildRunnable) are not included.
     */
    fun buildSnapshot(tracker: Tracker): Payload? {
        if (isSubmitted || timers.isEmpty()) return null
        timers.forEach { timer ->
            tracker.jankFrameMonitor?.getScreenMetrics(timer.first.toString())?.let { metrics ->
                timer.second.setJankReportFields(metrics)
            }
        }
        applyGroupName()
        generateGroupProperties(tracker)
        return tracker.buildHeldTimerPayload(groupTimer, null)
    }

    private fun applyGroupName() {
        if (manualGroupName == null && groupName == null)
            groupNameSource = GroupNameSource.LastChildName

        val groupPageName = (manualGroupName ?: (groupName ?: namingStrategy.getName(timers.map { it.second })))
        groupTimer.setPageName(groupPageName)
    }

    private var groupName: String? = null

    fun setGroupName(name: String) {
        this.groupName = name
        if(manualGroupName == null) {
            groupTimer.setPageName(name)
        }
    }

    fun setManualGroupName(groupName: String) {
        this.manualGroupName = groupName
        if (groupName.isNotEmpty()) groupNameSource = GroupNameSource.Manual
        groupTimer.setPageName(groupName)
    }

    private fun resetIdleTimeout() {
        handler.removeCallbacks(closeGroupRunnable)
        handler.postDelayed(closeGroupRunnable, idleTime)
    }

    init {
        logger?.debug("Group Started.. ${this.hashCode()}")
        groupTimer.start()

        val tracker = Tracker.instance

        if(tracker == null || !tracker.isGlobalFieldSet(Timer.FIELD_TRAFFIC_SEGMENT_NAME)) {
            groupTimer.setTrafficSegmentName(AUTOMATED_TIMERS_TRAFFIC_SEGMENT)
        }
        if(tracker == null || !tracker.isGlobalFieldSet(Timer.FIELD_CONTENT_GROUP_NAME)) {
            groupTimer.setContentGroupName(AUTOMATED_TIMERS_PAGE_TYPE)
        }
        resetIdleTimeout()
    }

    fun add(screen: Screen, timer: Timer) {
        if(isClosed) {
            logD(message = "aborting-add-timer (reason: grouped-already-closed)")
            return
        }

        if(groupName == null && manualGroupName == null) {
            groupTimer.setPageName(screen.name)
        }

        timers.add(screen to timer)
        observeTimerEnd(timer)
        resetIdleTimeout()
    }

    private fun observeTimerEnd(timer: Timer) {
        timer.onEnded = {
            logger?.info("Timer Ended: ${timer.getField(Timer.FIELD_PAGE_NAME)}")
            checkCompletion()
        }
    }

    private fun close() {
        if(isClosed) return

        logger?.debug("Group Closed.. ${this.hashCode()}")
        isClosed = true
        handler.removeCallbacks(closeGroupRunnable)

        checkCompletion()
    }

    private fun checkCompletion() {
        if(!isClosed || isSubmitted) return

        val allEnded = timers.all { it.second.hasEnded() }

        if(allEnded) {
            isSubmitted = true

            onCompleted(this)
        }
    }

    fun end() {
        groupTimer.end()
    }

    fun submit() {
        if(!isClosed) {
            close()
        }

        val tracker = Tracker.instance?:let{
            logD(message = "aborting-submit-group (reason: timer-instance-is-null)")
            return@submit
        }

        if(timers.isEmpty()) {
            logD(message = "aborting-submit-group (reason: no-timer-to-submit)")
            return
        }

        // Keyed by Screen.toString() ("name#id"), same as BTTScreenLifecycleTracker registers the screen
        timers.forEach { timer ->
            Tracker.instance?.jankFrameMonitor?.getScreenMetrics(timer.first.toString())?.let { metrics ->
                timer.second.setJankReportFields(metrics)
            }
        }

        applyGroupName()

        generateGroupProperties(tracker)
        groupTimer.submit()
        // Sent for real: a saved copy from a hold is no longer needed
        tracker.heldScreenStore?.remove(snapshotKey)
        logger?.debug("Group Submitted.. ${this.hashCode()}")
        if(tracker.configuration.shouldSampleNetwork) {
            tracker.trackerExecutor.submit(
                GroupChildRunnable(tracker.configuration, groupTimer, childViews = mapTimersToChildViews())
            )
        } else {
            logV(message = "skip-sending-classes-and-fragments (reason: sampling-off-in-session)")
        }
    }

    private fun mapTimersToChildViews(): List<BTTChildView> {
        val groupStartTime = groupTimer.start

        return timers.map {
            val childPageName = it.second.getField(Timer.FIELD_PAGE_NAME)?:""
            val childPgTm = it.second.pageTimeCalculator().toString()
            val childNativeAppProp = it.second.nativeAppProperties
            val childLoadStartTime = it.second.start
            val childLoadEndTime = childNativeAppProp.loadEndTime

            BTTChildView(
                childNativeAppProp.className,
                childPageName,
                childPgTm,
                (childLoadStartTime - groupStartTime).toString(),
                (childLoadEndTime - groupStartTime).toString(),
                childNativeAppProp,
                it.second.performanceSpan?.performanceFields?.mapKeys { it.key.field }
            )
        }
    }

    private fun generateGroupProperties(tracker: Tracker) {
        timers.forEach {
            tracker.screenTrackMonitor?.generateMetaData(it.first, it.second)
            it.second.nativeAppProperties.grouped = true
        }

        groupTimer.generateNativeAppProperties()

        val loadStartTime = timers.minOfOrNull { it.second.nativeAppProperties.loadStartTime }?:0
        val disappearTm = timers.maxOfOrNull { it.second.nativeAppProperties.disappearTime }?:0
        val loadTime = calculateGroupPgTm(timers.map { it.second.nativeAppProperties.loadStartTime to it.second.nativeAppProperties.loadEndTime })

        groupTimer.pageTimeCalculator = {
            loadTime.coerceAtLeast(TIMER_MIN_PGTM)
        }
        groupTimer.nativeAppProperties.loadTime = loadTime
        // Each screen's fullTime already leaves out the time it was held in the background
        // (SDK-364); leave the same time out of the group. Screens of a group are backgrounded
        // together, so the longest one covers it.
        val backgroundTm = timers.maxOfOrNull {
            val props = it.second.nativeAppProperties
            val span = props.disappearTime - props.loadStartTime
            (span - (props.fullTime ?: span)).coerceAtLeast(0L)
        } ?: 0L
        groupTimer.nativeAppProperties.fullTime = disappearTm - loadStartTime - backgroundTm
        groupTimer.nativeAppProperties.grouped = true
        groupTimer.nativeAppProperties.groupingCause = groupingCause.name
        groupTimer.nativeAppProperties.groupNameSource = groupNameSource.name
        groupTimer.nativeAppProperties.groupingCauseInterval = groupingCause.timeInterval

        // groupTimer is the one actually submitted, not any individual screen's Timer. Prefer the
        // member with the most observed frames (often a Fragment/Compose content screen) over the
        // last-named timer, which can be a zeroed host under lifecycle ordering.
        timers.map { it.second }
            .filter { it.nativeAppProperties.jankMetrics != null }
            .maxByOrNull {
                it.nativeAppProperties.jankMetrics?.totalFrames ?: 0L
            }?.let { groupTimer.copyJankReportFieldsFrom(it) }
    }

    private fun calculateGroupPgTm(loadTimes: List<Pair<Long, Long>>): Long {
        val sortedTimes = loadTimes.sortedBy { it.first }
        val mergedTimes = mutableListOf(
            sortedTimes[0]
        )
        if(sortedTimes.size > 1) {
            for(i in 1 until sortedTimes.size) {
                val last = mergedTimes.last()
                val current = sortedTimes[i]
                if(current.first <= last.second) {
                    mergedTimes.removeAt(mergedTimes.lastIndex)
                    mergedTimes.add(last.first to maxOf(last.second, current.second))
                } else {
                    mergedTimes.add(current)
                }
            }
        }
        return mergedTimes.sumOf { it.second - it.first }
    }

    fun flush() {
        Tracker.instance?.heldScreenStore?.remove(snapshotKey)
        timers.forEach {
            it.second.onEnded = {}
        }
        timers.forEach {
            if(!it.second.hasEnded()) {
                it.second.end()
            }
        }
        timers.clear()
    }
}