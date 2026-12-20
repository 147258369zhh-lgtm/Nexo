package io.github.mangi.nexo.agent.overlay

import android.content.Context
import android.view.MotionEvent
import android.view.View

/** Receives input for the capsule while its rendering window stays fixed. */
internal class RuntimeOverlayTouchProxy(context: Context, private val target: View) : View(context) {
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val forwarded = MotionEvent.obtain(event)
        return try {
            target.dispatchTouchEvent(forwarded)
        } finally {
            forwarded.recycle()
        }
    }
}
