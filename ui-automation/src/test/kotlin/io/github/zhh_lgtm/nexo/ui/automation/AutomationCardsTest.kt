package io.github.zhh_lgtm.nexo.ui.automation

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.text.BasicText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Dp
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w560dp-h800dp-xhdpi")
class AutomationCardsTest {
    @Test
    fun overviewExpandsWithoutChangingMonitorOrLimitsAndEachCardActionStaysSeparate() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val view = ComposeView(controller.get())
        val actions = mutableListOf<String>()
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            val theme = ThemeController(colorSchemeMode = ColorSchemeMode.Light)
            view.setContent {
                MiuixTheme(controller = theme) {
                    CompositionLocalProvider(LocalSquircleEnabled provides false) {
                        Column {
                            AutomationOverviewCard(
                                state = AutomationOverviewCardState(1, 2, 3, monitor = false,
                                    monitorRunning = false, maxConcurrentRuns = 1, concurrentRunRange = 1..4),
                                chrome = TestChrome,
                                onMonitorChange = { actions += "monitor:$it" },
                                onMaxConcurrentRunsChange = { actions += "limit:$it" },
                            )
                            AutomationTaskCard(
                                state = AutomationTaskCardState("夜间报告", true, "每天", 2, "汇总工作",
                                    null, "12-02 01:00", "已完成 · 12-01 01:00", true, NexoIcons.Bolt),
                                attentionColor = Color.Red,
                                chrome = TestChrome,
                                onOpen = { actions += "open" },
                                onOpenRun = { actions += "history" },
                                onToggle = { actions += "toggle" },
                                onRun = { actions += "run" },
                                onDuplicate = { actions += "duplicate" },
                            )
                        }
                    }
                }
            }
            controller.get().setContentView(view)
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
            fun textNodes(text: String) = nodes(root.semanticsOwner.unmergedRootSemanticsNode).filter { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
            }
            fun click(text: String) {
                val action = generateSequence(textNodes(text).single()) { it.parent }
                    .firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick)?.action }
                assertTrue(action())
                pump()
            }

            pump()
            assertTrue(textNodes("1/2 个任务启用 · 3 条最近运行").isNotEmpty())
            assertTrue(textNodes("有事项需要处理").isNotEmpty())
            assertTrue(textNodes("实时监听").isEmpty())
            click("运行设置")
            assertTrue(actions.isEmpty())
            assertFalse(textNodes("实时监听").isEmpty())
            click("监听开关")
            click("同时运行上限")
            click("夜间报告")
            click("最近运行 · 已完成 · 12-01 01:00")
            click("暂停")
            click("立即运行")
            click("复制")
            assertEquals(listOf("monitor:true", "limit:2", "open", "history", "toggle", "run", "duplicate"), actions)
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    private object TestChrome : AutomationCardChrome {
        @Composable override fun Card(modifier: Modifier, insideMargin: PaddingValues, content: @Composable ColumnScope.() -> Unit) =
            Column(modifier, content = content)
        @Composable override fun IconTile(icon: ImageVector, emphasized: Boolean, size: Dp, glyphSize: Dp) = Unit
        @Composable override fun StatusPill(text: String, positive: Boolean) = BasicText(text)
        @Composable override fun Action(text: String, icon: ImageVector, onClick: () -> Unit) = BasicText(text, Modifier.clickable(onClick = onClick))
        @Composable override fun MonitorSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier) =
            BasicText("监听开关", modifier.clickable { onCheckedChange(!checked) })
        @Composable override fun ConcurrentRunLimit(title: String, value: Int, range: IntRange, onChange: (Int) -> Unit) =
            BasicText(title, Modifier.clickable { onChange((value + 1).coerceIn(range)) })
    }
}
