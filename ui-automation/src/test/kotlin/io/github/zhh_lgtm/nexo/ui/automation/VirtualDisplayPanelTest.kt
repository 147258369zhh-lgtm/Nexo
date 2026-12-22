package io.github.zhh_lgtm.nexo.ui.automation

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ColorSchemeMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w560dp-h800dp-xhdpi")
class VirtualDisplayPanelTest {
    @Test
    fun controlTextMeetsContrastOnItsSurface() {
        val contrast = (VirtualDisplayControlText.luminance() + 0.05f) /
            (VirtualDisplayControlSurface.luminance() + 0.05f)
        assertTrue(contrast >= 4.5f)
    }

    @Test
    fun controlsAreCollapsedAndWarningTracksStateInLightTheme() {
        verifyControls(ColorSchemeMode.Light)
    }

    @Test
    fun controlsAreCollapsedAndWarningTracksStateInDarkTheme() {
        verifyControls(ColorSchemeMode.Dark)
    }

    private fun verifyControls(mode: ColorSchemeMode) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val view = ComposeView(activity.get())
        var warning by mutableStateOf(true)
        var expanded by mutableStateOf(false)
        val actions = mutableListOf<String>()
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            val theme = ThemeController(colorSchemeMode = mode)
            view.setContent {
                MiuixTheme(controller = theme) {
                    VirtualDisplayPanel(
                        expanded, warning, "warning", "pause", "stop", "takeover", "return", "controls",
                        true, true, { actions += "pause" }, { actions += "stop" },
                        { actions += "takeover" }, { actions += "return" }, { _, _ -> }, {},
                        Modifier.fillMaxSize(),
                        collapseLabel = "collapse", moveLabel = "move",
                        onCollapse = { actions += "collapse" }, onMove = { actions += "move" },
                        picture = {},
                    )
                }
            }
            activity.get().setContentView(view)
            val root = view.getChildAt(0) as ViewRootForTest
            fun pump() {
                repeat(8) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                    clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
                    root.measureAndLayoutForTest()
                }
            }
            fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
            fun all() = nodes(root.semanticsOwner.unmergedRootSemanticsNode)
            fun text(label: String) = all().filter { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
            }
            fun description(label: String) = all().filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(label)
            }
            fun click(node: SemanticsNode) {
                val action = generateSequence(node) { it.parent }
                    .firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick)?.action }
                assertTrue(action())
                pump()
            }
            pump()
            assertTrue(text("pause").isEmpty())
            assertEquals(1, description("warning").size)
            click(description("controls").single())
            click(text("collapse").single())
            click(text("move").single())
            click(text("pause").single())
            click(text("takeover").single())
            assertEquals(listOf("collapse", "move", "pause", "takeover"), actions)
            warning = false
            expanded = true
            pump()
            assertTrue(description("warning").isEmpty())
            assertTrue(description("controls").isEmpty())
            click(text("return").single())
            click(text("stop").single())
            click(text("collapse").single())
            click(text("move").single())
            assertEquals(listOf("collapse", "move", "pause", "takeover", "return", "stop", "collapse", "move"), actions)
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            activity.pause().stop().destroy()
        }
    }
}
