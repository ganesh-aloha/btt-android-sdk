@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.bluetriangle.analytics.breadcrumbs

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.Owner
import com.bluetriangle.analytics.Logger
import com.bluetriangle.analytics.Tracker
import com.bluetriangle.analytics.breadcrumbs.touchresolver.BttComposeRegistry
import com.bluetriangle.analytics.breadcrumbs.touchresolver.TapTarget
import com.bluetriangle.analytics.breadcrumbs.touchresolver.TapTargetResolver
import com.bluetriangle.analytics.breadcrumbs.touchresolver.TrackedComposableNode
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A tap breadcrumb runs inside the host app's touch dispatch, so no failure in it may reach the app. */
@RunWith(RobolectricTestRunner::class)
class TapCrashSafetyTest {

    private val logger = mockk<Logger>(relaxed = true)
    private val received = mutableListOf<TapTarget?>()

    @Before
    fun setUp() {
        resetResolver()
        mockkObject(BttComposeRegistry)
        mockkObject(Tracker.Companion)
        val tracker = mockk<Tracker>(relaxed = true)
        every { tracker.configuration.logger } returns logger
        every { Tracker.instance } returns tracker
    }

    @After
    fun tearDown() {
        unmockkAll()
        resetResolver()
    }

    @Test
    fun `missing Compose is remembered and view taps are still recorded`() {
        assertLinkageErrorIsHandled(NoClassDefFoundError("androidx/compose/ui/geometry/OffsetKt"))
    }

    @Test
    fun `incompatible Compose is remembered and view taps are still recorded`() {
        assertLinkageErrorIsHandled(NoSuchMethodError("contains"))
    }

    @Test
    fun `runtime exception in the fallback does not disable Compose tracking`() {
        every { BttComposeRegistry.hitTest(any(), any()) } throws IllegalStateException("boom")

        tap(activityWith(composeOwner()))

        assertEquals("composeOwner", (received.single() as TapTarget.ViewTarget).contentDescription)
        assertFalse(resolverFlag("isComposeMissing"))
    }

    @Test
    fun `tracked composable is still found and the failure is logged once`() {
        every { BttComposeRegistry.hitTest(any(), any()) } returns
            TrackedComposableNode("buy", Rect(0f, 0f, 10f, 10f))
        val activity = activityWith(composeOwner())

        tap(activity, times = 3)

        assertEquals(listOf("buy", "buy", "buy"), received.map { it?.targetIdentifier })
        verify(exactly = 1) { logger.error(any<String>()) }
    }

    @Test
    fun `exception while reading a view does not reach the app and is logged once`() {
        val view = mockk<View>(relaxed = true)
        every { view.visibility } returns View.VISIBLE
        every { view.isClickable } returns true
        every { view.contentDescription } throws IllegalStateException("broken custom view")

        tap(activityWith(root(view)), times = 3)

        assertTrue(received.isEmpty())
        verify(exactly = 1) { logger.error(any<String>()) }
    }

    @Test
    fun `exception while recording the breadcrumb does not reach the app`() {
        val listener = InteractionGestureListener(activityWith(root())) { _, _ ->
            throw IllegalStateException("collector failed")
        }

        assertFalse(listener.onSingleTapUp(tapEvent()))
    }

    @Test
    fun `tap on nothing clickable reports no target`() {
        tap(activityWith(root()))

        assertNull(received.single())
    }

    private fun assertLinkageErrorIsHandled(error: LinkageError) {
        every { BttComposeRegistry.hitTest(any(), any()) } throws error
        val activity = activityWith(composeOwner())

        tap(activity, times = 2)

        assertEquals(
            listOf("composeOwner", "composeOwner"),
            received.map { (it as TapTarget.ViewTarget).contentDescription }
        )
        assertTrue(resolverFlag("isComposeMissing"))
        verify(exactly = 1) { BttComposeRegistry.hitTest(any(), any()) }
    }

    private fun tap(activity: Activity, times: Int = 1) {
        val listener = InteractionGestureListener(activity) { _, target -> received.add(target) }
        repeat(times) { listener.onSingleTapUp(tapEvent()) }
    }

    private fun tapEvent() = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_UP, 0f, 0f, 0)

    private fun activityWith(decor: ViewGroup): Activity {
        val activity = mockk<Activity>(relaxed = true)
        every { activity.window.decorView } returns decor
        return activity
    }

    private fun root(vararg children: View): ViewGroup {
        val group = mockk<ViewGroup>(relaxed = true)
        every { group.visibility } returns View.VISIBLE
        every { group.isClickable } returns false
        every { group.childCount } returns children.size
        children.forEachIndexed { i, child -> every { group.getChildAt(i) } returns child }
        return group
    }

    /** A Compose owner view whose internals don't match the ones the SDK was built against. */
    private fun composeOwner(): ViewGroup {
        val view = mockk<ViewGroup>(relaxed = true, moreInterfaces = arrayOf(Owner::class))
        every { view.visibility } returns View.VISIBLE
        every { view.isClickable } returns true
        every { view.childCount } returns 0
        every { view.id } returns View.NO_ID
        every { view.contentDescription } returns "composeOwner"
        every { (view as Owner).root } throws NoSuchMethodError("getRoot")
        return view
    }

    private fun resetResolver() {
        listOf("isComposeMissing", "isComposeFailureLogged").forEach {
            resolverField(it).setBoolean(TapTargetResolver, false)
        }
    }

    private fun resolverFlag(name: String) = resolverField(name).getBoolean(TapTargetResolver)

    private fun resolverField(name: String) =
        TapTargetResolver::class.java.getDeclaredField(name).apply { isAccessible = true }
}
