package io.github.mangi.nexo.ui.components

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.agent.workflow.ReviewedProposal
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicy
import io.github.mangi.nexo.agent.workflow.WorkflowStoreEngine
import io.github.mangi.nexo.application.workflow.WorkflowApplicationActions
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowRequirements
import io.github.zhh_lgtm.nexo.ui.chat.PendingActionKind
import io.github.zhh_lgtm.nexo.ui.chat.workflowDecisions
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h840dp-xhdpi")
class WorkflowDecisionDismissalTest {
    @Test
    fun closingAndCancelDiscardKeepThePlanOnDiskAndThePendingBarReopensItInChat() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val scope = "review-${System.nanoTime()}"
        val store = GoalPlanNotepadStore.get(activity)
        try {
            val owner = WorkflowRunPolicy(RunMode.PLAN, "draft", scope, false, requirePlanReview = true) {
                store.executionSnapshot(scope)
            }
            fun propose(title: String) {
                val body = "## 可执行计划\n1. $title\n核验：汇总与实际原件一致"
                val steps = checkNotNull(WorkflowRequirements.structuredPlan(body))
                val result = store.checklistManage(
                    scope,
                    JSONObject().put("action", "set").put("review_only", true).put("steps", steps),
                    owner,
                    ReviewedProposal(body, title),
                )
                assertTrue(result.toString(), result.getBoolean("ok"))
            }
            propose("核对汇总")
            store.setMode(scope, WorkflowMode.PLAN)
            val saved = store.setMode(scope, WorkflowMode.CHAT)
            val decision = saved.workflowDecisions().single()
            assertEquals(PendingActionKind.Plan, decision.kind)
            val state = ConversationDecisionState(scope).apply {
                snapshot = saved
                items = listOf(decision)
                selected = decision.kind
                select = { selected = it.kind }
            }
            val view = ComposeView(activity)
            view.setContent {
                AgentAppTheme(AppearanceSettings(blurEnabled = false), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalConversationDecisions provides state) {
                        Column { ConversationWorkflowHost(false, false, {}, {}) }
                    }
                }
            }
            activity.setContentView(view)
            advance()
            fun disk() = WorkflowStoreEngine(activity.filesDir).executionSnapshot(scope)
            click("收起")
            assertNull(state.selected)
            assertEquals(saved, disk())
            click("去处理")
            assertEquals(PendingActionKind.Plan, state.selected)
            click("放弃")
            assertEquals(saved, disk())
            click("取消")
            click("收起")
            assertNull(state.selected)
            assertEquals(saved, disk())

            propose("核对汇总与原件")
            val updated = disk()
            assertTrue(checkNotNull(updated.checklist).revision > checkNotNull(saved.checklist).revision)
            runBlocking {
                assertFalse(WorkflowApplicationActions.discardConfirmed(activity, saved))
                assertEquals(updated, disk())
                assertTrue(WorkflowApplicationActions.discardConfirmed(activity, updated))
            }
            assertNull(disk().checklist)
        } finally {
            controller.pause().stop().destroy()
            store.deleteScope(scope)
        }
    }

    private fun advance() {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
    }

    private fun click(text: String) {
        val global = ReflectionHelpers.callStaticMethod<Any>(Class.forName("android.view.WindowManagerGlobal"), "getInstance")
        val windows = ReflectionHelpers.getField<List<View>>(global, "mViews")
        val nodes = windows.mapNotNull(::root).flatMap {
            it.measureAndLayoutForTest()
            flatten(it.semanticsOwner.unmergedRootSemanticsNode)
        }
        val label = nodes.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true
        } ?: error("Missing action $text")
        val action = generateSequence(label) { it.parent }.firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick) }
        assertTrue(action.action?.invoke() == true)
        advance()
    }

    private fun root(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) root(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
}
