package io.github.mangi.nexo.agent.overlay

import android.app.Application
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeOverlayTouchProxyTest {
    @Test
    fun forwardsCompleteTouchStreamInLocalCoordinates() {
        val context = RuntimeEnvironment.getApplication()
        val received = mutableListOf<Pair<Int, Pair<Float, Float>>>()
        val target = object : View(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                received += event.actionMasked to (event.x to event.y)
                return true
            }
        }
        val proxy = RuntimeOverlayTouchProxy(context, target)
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(10, 20, action, 12f, 24f, 0)
            assertTrue(proxy.dispatchTouchEvent(event))
            event.recycle()
        }
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), received.map { it.first })
        assertTrue(received.all { it.second == (12f to 24f) })
    }
}
