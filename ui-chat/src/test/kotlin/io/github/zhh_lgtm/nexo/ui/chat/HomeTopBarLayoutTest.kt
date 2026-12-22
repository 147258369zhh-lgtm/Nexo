package io.github.zhh_lgtm.nexo.ui.chat

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class HomeTopBarLayoutTest {
    @Test
    fun normalHeaderKeepsTheOriginalCenterAndHeight() {
        val bounds = render(width = 360, badge = 0)
        assertEquals(180f, bounds.getValue("mode").center.x, 0f)
        assertEquals(48f, bounds.getValue("chat").top, 0f)
    }

    @Test
    fun badgeMovesTheSwitchOnlyAsFarAsNeededInBothDirections() {
        for (direction in LayoutDirection.entries) {
            val bounds = render(width = 360, direction = direction)
            val mode = bounds.getValue("mode")
            val badge = bounds.getValue("badge")
            val gap = if (direction == LayoutDirection.Ltr) badge.left - mode.right else mode.left - badge.right
            assertEquals(4f, gap, 0f)
            assertEquals(48f, bounds.getValue("chat").top, 0f)
        }
    }

    @Test
    fun narrowHeaderPlacesTheModeOnItsOwnRowAboveTheChat() {
        val bounds = render(width = 320)
        assertEquals(160f, bounds.getValue("mode").center.x, 0f)
        assertEquals(96f, bounds.getValue("chat").top, 0f)
    }

    @Test
    fun evenTheSideSlotsCanWrapWithALongCharacterNameAndLargeBadge() {
        val bounds = render(width = 240, navigation = 154, badge = 120)
        assertEquals(144f, bounds.getValue("chat").top, 0f)
    }

    private fun render(
        width: Int,
        navigation: Int = 36,
        badge: Int = 86,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ): Map<String, Rect> {
        val bounds = mutableMapOf<String, Rect>()
        fun slot(name: String, w: Int, h: Int) = Modifier.size(w.dp, h.dp)
            .onGloballyPositioned { bounds[name] = it.boundsInRoot() }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            val view = ComposeView(controller.get())
            controller.get().setContentView(view)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalLayoutDirection provides direction) {
                    Column {
                        HomeTopBarLayout(
                            navigation = { Spacer(slot("navigation", navigation, 36)) },
                            mode = { Spacer(slot("mode", 132, 34)) },
                            actions = {
                                if (badge > 0) Spacer(slot("badge", badge, 44))
                                Spacer(slot("menu", 36, 36))
                            },
                        )
                        Spacer(slot("chat", width, 28))
                    }
                }
            }
            view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, width, 480)
            (view.getChildAt(0) as ViewRootForTest).measureAndLayoutForTest()
            assertEquals(if (badge > 0) 5 else 4, bounds.size)
            assertEquals(132f, bounds.getValue("mode").width, 0f)
            assertEquals(36f, bounds.getValue("menu").width, 0f)
            if (badge > 0) assertEquals(badge.toFloat(), bounds.getValue("badge").width, 0f)
            for ((key, rect) in bounds) {
                assertTrue("$key escaped the viewport: $rect", rect.left >= 0 && rect.right <= width)
                for ((other, neighbor) in bounds) {
                    if (key != other) assertTrue("$key overlaps $other: $bounds", !rect.overlaps(neighbor))
                }
            }
            return bounds.toMap()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
