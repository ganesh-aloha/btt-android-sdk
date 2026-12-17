package com.bluetriangle.analytics.screenTracking

import android.view.Window
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.bluetriangle.analytics.BlueTriangleConfiguration
import junit.framework.TestCase.fail
import org.junit.Test
import org.mockito.Mockito
import com.bluetriangle.analytics.utility.screen
import org.mockito.Mockito.mock
import io.mockk.mockk
import io.mockk.verify
import org.mockito.Mockito.`when`

class ActivityLifecycleTrackerTest {

    // BreadcrumbsManagerTest (already failing on master) leaves unused argument matchers on the
    // shared test thread. Validating clears them; it must run before the stubbing in init below.
    @Suppress("unused")
    private val clearStrayMockitoState = runCatching { Mockito.validateMockitoUsage() }

    private val mockWindow = mock(Window::class.java)
    private val mockFragmentManager = mock(FragmentManager::class.java)

    init {
        val callback = mock(Window.Callback::class.java)
        `when`(mockWindow.callback).thenReturn(callback)
    }

    private fun getActivityLifecycleTracker(): ActivityLifecycleTracker {
        val configuration = mock(BlueTriangleConfiguration::class.java)
        val screenTracker = mock(ScreenLifecycleTracker::class.java)
        val fragmentTracker = mock(FragmentLifecycleTracker::class.java)
        return ActivityLifecycleTracker(configuration, screenTracker, fragmentTracker)
    }

    private fun trackerWith(screenTracker: ScreenLifecycleTracker) = ActivityLifecycleTracker(
        mock(BlueTriangleConfiguration::class.java),
        screenTracker,
        mock(FragmentLifecycleTracker::class.java)
    )

    @Test
    fun `pause does not end the view`() {
        // MockK, not Mockito: BreadcrumbsManagerTest leaves stray Mockito matchers on the test thread
        val screenTracker = mockk<ScreenLifecycleTracker>(relaxed = true)
        val tracker = trackerWith(screenTracker)
        val activity = mockActivity()

        tracker.onActivityPaused(activity)

        verify(exactly = 1) { screenTracker.onViewPaused(activity.screen, true) }
        verify(exactly = 0) { screenTracker.onViewEnded(any(), any()) }
    }

    @Test
    fun `last activity stopping reports the app went to background`() {
        // MockK, not Mockito: BreadcrumbsManagerTest leaves stray Mockito matchers on the test thread
        val screenTracker = mockk<ScreenLifecycleTracker>(relaxed = true)
        val tracker = trackerWith(screenTracker)
        val activity = mockActivity()

        tracker.onActivityStarted(activity)
        tracker.onActivityPaused(activity)
        tracker.onActivityStopped(activity)

        verify(exactly = 1) { screenTracker.onAppBackgrounded() }

        tracker.onActivityStarted(activity)
        // once on first start, once on the return
        verify(exactly = 2) { screenTracker.onAppForegrounded() }
    }

    @Test
    fun `navigating between activities is not a background`() {
        // MockK, not Mockito: BreadcrumbsManagerTest leaves stray Mockito matchers on the test thread
        val screenTracker = mockk<ScreenLifecycleTracker>(relaxed = true)
        val tracker = trackerWith(screenTracker)
        val activityA = mockActivity()
        val activityB = mockActivity()

        tracker.onActivityStarted(activityA)
        tracker.onActivityPaused(activityA)
        tracker.onActivityStarted(activityB)
        tracker.onActivityStopped(activityA)

        verify(exactly = 0) { screenTracker.onAppBackgrounded() }
    }

    @Test
    fun `rotation is a configuration change, not a background`() {
        // MockK, not Mockito: BreadcrumbsManagerTest leaves stray Mockito matchers on the test thread
        val screenTracker = mockk<ScreenLifecycleTracker>(relaxed = true)
        val tracker = trackerWith(screenTracker)
        val activity = mockActivity()
        `when`(activity.isChangingConfigurations).thenReturn(true)

        tracker.onActivityStarted(activity)
        tracker.onActivityPaused(activity)
        tracker.onActivityStopped(activity)

        verify(exactly = 0) { screenTracker.onAppBackgrounded() }
        verify(exactly = 1) { screenTracker.onConfigurationChanging() }
    }

    private fun mockActivity() = mock(FragmentActivity::class.java).apply {
        `when`(window).thenReturn(mockWindow)
        `when`(supportFragmentManager).thenReturn(mockFragmentManager)
    }

    @Test
    fun `when onActivityDestroyed called while unregister is executing should not throw ConcurrentModificationException`() {
        addActivitiesAndCallBlockWhileUnregister {
            activities, activityLifecycleTracker ->
            activityLifecycleTracker.onActivityDestroyed(activities.random())
        }
    }

    @Test
    fun `when onActivityCreated called while unregister is executing should not throw ConcurrentModificationException`() {
        addActivitiesAndCallBlockWhileUnregister { _, activityLifecycleTracker ->
            activityLifecycleTracker.onActivityCreated(mockActivity(), null)
        }
    }

    private fun addActivitiesAndCallBlockWhileUnregister(block: (List<FragmentActivity>, ActivityLifecycleTracker) -> Unit) {
        val activityLifecycleTracker = getActivityLifecycleTracker()
        // Add many activities to increase iteration time
        val activities = List(500) { mockActivity() }
        activities.forEach {
            activityLifecycleTracker.onActivityCreated(it, null)
        }

        val destroyThread = Thread {
            repeat(100) {
                block(activities, activityLifecycleTracker)
            }
        }

        destroyThread.start()
        // While other thread removes, we iterate
        try {
            activityLifecycleTracker.unregister()
        } catch (e: ConcurrentModificationException) {
            fail("Should not throw ConcurrentModificationException")
        }

        destroyThread.join()
    }
}