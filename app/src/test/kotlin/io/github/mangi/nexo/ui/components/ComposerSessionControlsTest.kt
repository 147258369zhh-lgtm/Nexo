package io.github.mangi.nexo.ui.components

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h840dp-xhdpi")
class ComposerSessionControlsTest {
    @Test fun physicalLeftAnchorTwoButtonsAndCompactChoices() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            val view = ComposeView(activity)
            val anchors = IntArray(2) { -1 }
            val surfaces = Array(2) { androidx.compose.ui.geometry.Rect.Zero }
            val centers = FloatArray(2)
            var opens = 0
            val calls = mutableListOf<String>()
            view.setContent {
                AgentAppTheme(AppearanceSettings(blurEnabled = false), applyInterfaceScale = false) {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        listOf(320.dp, 200.dp).forEachIndexed { index, width ->
                            Column(Modifier.width(width)) {
                                ComposerConversationHeader(
                                    WorkflowMode.PLAN, AgentPermissionMode.SMART_APPROVAL, true,
                                    onOpenControls = { opens++ }, onAnchor = { left, _ -> anchors[index] = left },
                                ) {
                                    Box(Modifier.size(132.dp, 32.dp).onGloballyPositioned {
                                        centers[index] = it.boundsInWindow().center.x
                                    })
                                }
                                ConversationComposerSurface(Modifier.onGloballyPositioned {
                                    surfaces[index] = it.boundsInWindow()
                                }) { Spacer(Modifier.height(12.dp)) }
                            }
                        }
                        Box(Modifier.width(192.dp)) {
                            SessionControlsContent(WorkflowMode.PLAN, AgentPermissionMode.SMART_APPROVAL, true,
                                { calls += it.title }, { calls += it.settingsLabel }, {})
                        }
                    }
                }
            }
            activity.setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            val root = checkNotNull(composeRoot(view))
            root.measureAndLayoutForTest()
            val nodes = flatten(root.semanticsOwner.unmergedRootSemanticsNode)
            fun described(value: String) = nodes.filter { value in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            val modes = described("计划模式（切换运行模式）")
            val permissions = described("智能审批（切换审批权限）")
            assertEquals(2, modes.size)
            assertEquals(2, permissions.size)
            for (index in 0..1) {
                assertTrue(surfaces[index].width > 0)
                assertEquals(surfaces[index].left, anchors[index].toFloat(), 1f)
                assertEquals(surfaces[index].center.x, centers[index], 1f)
                assertEquals(surfaces[index].left + 16 * activity.resources.displayMetrics.density,
                    modes[index].boundsInRoot.center.x, 2f)
                click(modes[index])
                click(permissions[index])
            }
            assertEquals(4, opens)
            val texts = nodes.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            val expectedHeadings = listOf("运行与审批", "运行模式", "简单模式", "普通会话", "计划模式", "持久目标",
                "审批权限", "完全访问", "智能审批", "手动审批")
            expectedHeadings.forEach { heading ->
                assertTrue("Missing heading $heading in $texts", heading in texts)
            }
            assertTrue(WorkflowMode.PLAN.popupBrief in texts)
            assertTrue(AgentPermissionMode.SMART_APPROVAL.popupBrief in texts)
            assertEquals(2, described("已选择").size)
            for (title in listOf("持久目标", "手动审批")) {
                click(nodes.first { it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text == title })
            }
            assertEquals(listOf("持久目标", "手动审批"), calls)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun composeRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) composeRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)

    private fun click(node: SemanticsNode) {
        var target: SemanticsNode? = node
        while (target != null && target.config.getOrNull(SemanticsActions.OnClick) == null) target = target.parent
        assertTrue(target?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
    }
}
