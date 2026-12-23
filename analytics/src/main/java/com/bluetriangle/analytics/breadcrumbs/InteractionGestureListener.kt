package com.bluetriangle.analytics.breadcrumbs

import android.app.Activity
import android.view.GestureDetector.SimpleOnGestureListener
import android.view.MotionEvent
import com.bluetriangle.analytics.Tracker
import com.bluetriangle.analytics.breadcrumbs.touchresolver.TapTarget
import com.bluetriangle.analytics.breadcrumbs.touchresolver.TapTargetResolver

internal class InteractionGestureListener(
    val activity: Activity,
    val userEvent: (UserEventType, TapTarget?) -> Unit,
) : SimpleOnGestureListener() {

    // The same failure can repeat on every tap, so it is logged only the first time.
    private var isFailureLogged = false

    override fun onSingleTapUp(e: MotionEvent?): Boolean {

        if(e != null) {
            // Runs inside the host app's touch dispatch: a breadcrumb must never crash the app.
            try {
                userEvent(
                    UserEventType.TAP,
                    TapTargetResolver.resolve(activity, e.rawX, e.rawY)
                )
            } catch (t: Throwable) {
                logFailure(t)
            }
        }

        return super.onSingleTapUp(e)
    }

    private fun logFailure(t: Throwable) {
        if (isFailureLogged) return
        isFailureLogged = true
        Tracker.instance?.configuration?.logger?.error("Couldn't record tap breadcrumb: ${t.message}: ${t.stackTraceToString()}")
    }

}

enum class UserEventType(val value: String) {
    TAP("tap")
}