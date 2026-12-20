package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class NexoCompactControlsTest {
    @Test fun shortInactiveTextHasNoPressObserver() {
        assertEquals(false, acceptMarqueePress(active = false, clipped = false))
        assertEquals(true, acceptMarqueePress(active = true, clipped = false))
        assertEquals(true, acceptMarqueePress(active = false, clipped = true))
        assertEquals(true, acceptMarqueePress(active = true, clipped = true))
    }

    @Test fun mapsLegacyButtonRequestsToThreeSizes() {
        listOf(24 to 28, 28 to 28, 30 to 28, 32 to 32, 36 to 32, 40 to 40, 52 to 40)
            .forEach { (legacy, expected) -> assertEquals(expected.dp, actionHeight(legacy.dp)) }
    }

    @Test fun scrollHandoffConsumesOnlyRemainingDownwardMotionAndReturnsAtOrigin() {
        val drag = DialogDrag()
        val input = NestedScrollSource.UserInput
        assertEquals(Offset.Zero, drag.onPreScroll(Offset(0f, 60f), input))
        assertEquals(Offset.Zero, drag.onPostScroll(Offset(0f, 60f), Offset.Zero, input))
        assertEquals(Offset.Zero, drag.onPostScroll(Offset.Zero, Offset(0f, 70f), NestedScrollSource.SideEffect))
        assertEquals(Offset(0f, 20f), drag.onPostScroll(Offset(0f, 40f), Offset(8f, 20f), input))
        assertEquals(Offset(0f, -20f), drag.onPreScroll(Offset(12f, -60f), input))
        assertEquals(0f, drag.offset, 0f)
        assertEquals(Offset.Zero, drag.onPreScroll(Offset(0f, -2f), input))
    }

    @Test fun marqueeUsesBoundedIterationsAndNeverRunsWhenCovered() {
        for (active in listOf(true, false)) for (held in listOf(true, false)) {
            assertEquals(0, marqueeIterations(active, held, awake = false))
            assertEquals(if (active || held) 2 else 0, marqueeIterations(active, held, awake = true))
        }
    }
}
