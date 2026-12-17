package com.bluetriangle.analytics.screenTracking

import com.bluetriangle.analytics.Timer
import com.bluetriangle.analytics.model.Screen
import com.bluetriangle.analytics.model.ScreenType
import com.bluetriangle.analytics.utility.getNumberOfCPUCores
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * SDK-364: a pause no longer ends the view. The view is sent on navigation or close, held while
 * the app is in the background, and continued when the same screen comes back.
 */
@RunWith(RobolectricTestRunner::class)
class BTTScreenLifecycleTrackerTest {

    private var now = 0L
    private lateinit var tracker: BTTScreenLifecycleTracker
    private val finished = mutableListOf<Finished>()
    private val scheduled = mutableListOf<() -> Unit>()

    private data class Finished(val screen: Screen, val timer: Timer, val disappearTime: Long)

    private companion object {
        const val EXTENSIONS = "com.bluetriangle.analytics.utility.ExtensionsKt"
    }

    private val screenA = Screen("1", "ActivityA", ScreenType.Activity)
    private val screenB = Screen("2", "ActivityB", ScreenType.Activity)
    private val fragmentF = Screen("3", "FragmentF", ScreenType.Fragment)

    @Before
    fun setUp() {
        // Timer metadata reads the CPU count through android.system.Os, which Robolectric doesn't shadow
        mockkStatic(EXTENSIONS)
        every { getNumberOfCPUCores() } returns 4L
        now = 1_000L
        tracker = BTTScreenLifecycleTracker(
            screenTrackingEnabled = true,
            groupingEnabled = false,
            idleTime = 2,
            ignoreScreens = emptyList(),
            clock = { now },
            schedule = { _, block -> scheduled.add(block) }
        )
        tracker.onViewFinished = { screen, timer, disappearTime ->
            finished.add(Finished(screen, timer, disappearTime))
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(EXTENSIONS)
    }

    private fun open(screen: Screen) {
        tracker.onLoadStarted(screen, automated = true)
        tracker.onLoadEnded(screen, automated = true)
        tracker.onViewStarted(screen, automated = true)
    }

    private fun goToBackground(screen: Screen) {
        tracker.onViewPaused(screen, automated = true)
        tracker.onAppBackgrounded()
        tracker.onViewStopped(screen, isFinishing = false, automated = true)
    }

    private fun returnTo(screen: Screen) {
        tracker.onAppForegrounded()
        tracker.onLoadEnded(screen, automated = true)
        tracker.onViewStarted(screen, automated = true)
    }

    @Test
    fun `opening another screen sends the paused screen with its pause time`() {
        open(screenA)
        now = 2_000L
        tracker.onViewPaused(screenA, automated = true)
        now = 2_050L
        tracker.onLoadStarted(screenB, automated = true)

        assertEquals(1, finished.size)
        assertEquals(screenA, finished[0].screen)
        assertEquals(2_000L, finished[0].disappearTime)
    }

    @Test
    fun `transient pause then resume keeps the same view`() {
        open(screenA)
        now = 2_000L
        tracker.onViewPaused(screenA, automated = true)
        now = 3_000L
        tracker.onViewStarted(screenA, automated = true)

        assertTrue(finished.isEmpty())

        now = 4_000L
        tracker.onViewPaused(screenA, automated = true)
        tracker.onLoadStarted(screenB, automated = true)

        assertEquals(1, finished.size)
        assertEquals(4_000L, finished[0].disappearTime)
    }

    @Test
    fun `background and return to the same screen continues the view`() {
        open(screenA)
        now = 2_000L
        goToBackground(screenA)
        now = 12_000L
        returnTo(screenA)

        assertTrue(finished.isEmpty())

        now = 13_000L
        tracker.onViewPaused(screenA, automated = true)
        tracker.onLoadStarted(screenB, automated = true)

        assertEquals(1, finished.size)
        val view = finished[0]
        assertEquals(13_000L, view.disappearTime)
        // Opened at 1000, left at 13000, 10000 of it in the background
        assertEquals(2_000L, view.timer.nativeAppProperties.fullTime)
    }

    @Test
    fun `background and return to a different screen sends the held view`() {
        open(screenA)
        now = 2_000L
        goToBackground(screenA)

        assertTrue(finished.isEmpty())

        now = 12_000L
        tracker.onAppForegrounded()
        tracker.onLoadStarted(screenB, automated = true)

        assertEquals(1, finished.size)
        assertEquals(screenA, finished[0].screen)
        assertEquals(2_000L, finished[0].disappearTime)
    }

    @Test
    fun `stopped while the app stays in front sends the view`() {
        open(screenA)
        now = 2_000L
        tracker.onViewPaused(screenA, automated = true)
        now = 2_400L
        tracker.onViewStopped(screenA, isFinishing = false, automated = true)

        assertEquals(1, finished.size)
        assertEquals(2_000L, finished[0].disappearTime)
    }

    @Test
    fun `closing the screen sends the view`() {
        open(screenA)
        now = 2_000L
        tracker.onViewPaused(screenA, automated = true)
        tracker.onViewStopped(screenA, isFinishing = true, automated = true)
        tracker.onViewDestroyed(screenA, isFinishing = true, automated = true)

        assertEquals(1, finished.size)
    }

    @Test
    fun `screen recreated after being destroyed in the background takes over the held view`() {
        open(screenA)
        now = 2_000L
        goToBackground(screenA)
        tracker.onViewDestroyed(screenA, isFinishing = false, automated = true)

        assertTrue(finished.isEmpty())

        val recreatedA = Screen("99", "ActivityA", ScreenType.Activity)
        now = 12_000L
        tracker.onAppForegrounded()
        tracker.onLoadStarted(recreatedA, automated = true)
        tracker.onLoadEnded(recreatedA, automated = true)
        tracker.onViewStarted(recreatedA, automated = true)

        assertTrue(finished.isEmpty())

        now = 13_000L
        tracker.onViewPaused(recreatedA, automated = true)
        tracker.onLoadStarted(screenB, automated = true)

        assertEquals(1, finished.size)
        assertEquals(recreatedA, finished[0].screen)
        assertEquals(2_000L, finished[0].timer.nativeAppProperties.fullTime)
    }

    @Test
    fun `explicit onViewEnded still sends right away`() {
        open(screenA)
        now = 2_000L
        tracker.onViewEnded(screenA, automated = true)

        assertEquals(1, finished.size)
        assertEquals(2_000L, finished[0].disappearTime)
    }

    @Test
    fun `back press from B to A sends B and starts a new view of A`() {
        open(screenA)
        tracker.onViewPaused(screenA, automated = true)
        open(screenB)
        assertEquals(listOf(screenA), finished.map { it.screen })

        now = 5_000L
        tracker.onViewPaused(screenB, automated = true)
        // A restarts: no timer left for it, so a new one is created, which ends B
        tracker.onLoadEnded(screenA, automated = true)
        tracker.onViewStarted(screenA, automated = true)

        assertEquals(listOf(screenA, screenB), finished.map { it.screen })
        assertEquals(5_000L, finished[1].disappearTime)
    }

    @Test
    fun `destroy sends pending views`() {
        open(screenA)
        now = 2_000L
        goToBackground(screenA)
        tracker.destroy()

        assertEquals(1, finished.size)
        assertEquals(2_000L, finished[0].disappearTime)
    }

    /** Activity + fragment stop and are destroyed for a configuration change, as on rotation */
    private fun rotate(vararg screens: Screen) {
        screens.forEach { tracker.onViewPaused(it, automated = true) }
        tracker.onConfigurationChanging()
        screens.forEach { tracker.onViewStopped(it, isFinishing = false, automated = true) }
        screens.forEach { tracker.onViewDestroyed(it, isFinishing = false, automated = true) }
    }

    @Test
    fun `rotation continues the same views in the recreated screens`() {
        open(screenA)
        open(fragmentF)
        now = 2_000L
        rotate(screenA, fragmentF)

        val rotatedA = Screen("11", "ActivityA", ScreenType.Activity)
        val rotatedF = Screen("13", "FragmentF", ScreenType.Fragment)
        now = 2_300L
        open(rotatedA)
        open(rotatedF)

        assertTrue(finished.isEmpty())

        // The timeout finds nothing left to send
        scheduled.forEach { it() }
        assertTrue(finished.isEmpty())

        now = 5_000L
        tracker.onViewPaused(rotatedA, automated = true)
        tracker.onViewPaused(rotatedF, automated = true)
        tracker.onLoadStarted(screenB, automated = true)

        assertEquals(listOf(rotatedA, rotatedF), finished.map { it.screen })
        // One view from the first load (1000) to the pause (5000), rotation included
        assertEquals(4_000L, finished[0].timer.nativeAppProperties.fullTime)
    }

    @Test
    fun `a screen not recreated after rotation is sent at the timeout with its pause time`() {
        open(screenA)
        open(fragmentF)
        now = 2_000L
        rotate(screenA, fragmentF)

        val rotatedA = Screen("11", "ActivityA", ScreenType.Activity)
        now = 2_300L
        open(rotatedA)

        assertTrue(finished.isEmpty())
        scheduled.forEach { it() }

        assertEquals(listOf(fragmentF), finished.map { it.screen })
        assertEquals(2_000L, finished[0].disappearTime)
    }

    @Test
    fun `a new screen opening during recreation does not send the screens being recreated`() {
        open(screenA)
        now = 2_000L
        rotate(screenA)

        // e.g. a different fragment created while the Activity is recreated
        tracker.onLoadStarted(screenB, automated = true)
        assertTrue(finished.isEmpty())

        val rotatedA = Screen("11", "ActivityA", ScreenType.Activity)
        open(rotatedA)
        scheduled.forEach { it() }
        assertTrue(finished.isEmpty())
    }

    @Test
    fun `finishing during a configuration change sends the view`() {
        open(screenA)
        now = 2_000L
        tracker.onViewPaused(screenA, automated = true)
        tracker.onConfigurationChanging()
        tracker.onViewStopped(screenA, isFinishing = true, automated = true)

        assertEquals(1, finished.size)
        assertEquals(2_000L, finished[0].disappearTime)
    }

    @Test
    fun `navigation screen disposed during recreation continues in the recreated destination`() {
        val nav = Screen("home#1", "product/home", ScreenType.Composable)
        open(screenA)
        open(nav)
        now = 2_000L
        rotate(screenA)
        tracker.onViewDisposed(nav, automated = true)

        val rotatedA = Screen("11", "ActivityA", ScreenType.Activity)
        val rotatedNav = Screen("home#2", "product/home", ScreenType.Composable)
        open(rotatedA)
        open(rotatedNav)
        scheduled.forEach { it() }

        assertTrue(finished.isEmpty())
    }

    @Test
    fun `navigation screen disposed outside recreation is sent right away`() {
        val nav = Screen("home#1", "product/home", ScreenType.Composable)
        open(nav)
        now = 2_000L
        tracker.onViewDisposed(nav, automated = true)

        assertEquals(listOf(nav), finished.map { it.screen })
        assertEquals(2_000L, finished[0].disappearTime)
    }
}
