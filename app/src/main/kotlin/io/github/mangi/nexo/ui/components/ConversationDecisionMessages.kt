package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import io.github.mangi.nexo.agent.runtime.WorkflowCommand
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.mangi.nexo.ui.screens.control.LocalRunInputDock
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import io.github.zhh_lgtm.nexo.ui.chat.*

private typealias Entry = AgentTimelineEntry<AgentChatMessageUi>

@Composable
internal fun hasConversationCards(): Boolean {
    val state = LocalConversationDecisions.current ?: return false
    return state.items.any { it.kind == PendingActionKind.Input } ||
        state.snapshot?.let { it.checklist != null || it.goal != null } == true
}

private fun String.belongsTo(run: String) = startsWith("assistant-$run-") ||
    startsWith("$run-tool-") || startsWith("$run-thinking-") || this == "interrupted-$run"

internal fun decisionAnchor(entries: List<Entry>, run: String?, request: String? = null): String? {
    var runKey: String? = null
    for (entry in entries.asReversed()) {
        when (entry) {
            is AgentTimelineEntry.Message -> {
                val message = entry.message
                if (request != null && message is AgentMessageUi &&
                    message.contentParts.any { it is UserInputPart && it.requestId == request }) return entry.key
                if (runKey == null && run != null && message.id.belongsTo(run)) runKey = entry.key
            }
            is AgentTimelineEntry.WorkProcess -> if (runKey == null && run != null &&
                entry.messages.any { it.id.belongsTo(run) }) runKey = entry.key
        }
        if (request == null && runKey != null) break
    }
    return runKey
}

internal class DecisionCards(
    entries: List<Entry>, private val state: ConversationDecisionState,
    private val snapshot: WorkflowSnapshot?, inputs: List<Pair<ConversationPendingActionItem, String?>>,
    running: Boolean, private val paused: Boolean, togglePause: (() -> Unit)?,
) {
    private val plan = snapshot?.checklist
    private val goal = snapshot?.goal
    private val executable = snapshot?.canExecuteChecklist() == true
    private val tail = entries.lastOrNull()?.key
    private val proposal = plan?.proposal?.trim()?.takeIf { executable && it.startsWith("## 可执行计划") }
    private val match = if (proposal == null) null else entries.lastOrNull {
        val reply = (it as? AgentTimelineEntry.Message)?.message as? AgentMessageUi
        reply != null && !reply.isStreaming && reply.content.trim() == proposal
    }
    val replacedId = (match as? AgentTimelineEntry.Message)?.message?.id
    private val planKey = match?.key ?: plan?.let { decisionAnchor(entries, it.executionRunId) } ?: tail
    private val goalRunKey = goal?.let { decisionAnchor(entries, it.executionRunId) }
    private val goalKey = goal?.let {
        entries.lastOrNull { entry ->
            val message = (entry as? AgentTimelineEntry.Message)?.message as? UserMessageUi
            message?.content?.trim() == it.objective.trim()
        }?.key
    } ?: goalRunKey ?: tail
    private val pauseGoal = togglePause?.takeIf {
        running && goalRunKey != null && goalRunKey == tail &&
            goal?.state in setOf(GoalState.RUNNING, GoalState.VERIFYING, GoalState.PAUSED)
    }
    private val byEntry = inputs.groupBy { (input, _) ->
        decisionAnchor(entries, input.runId, input.id) ?: tail
    }

    @Composable
    fun Render(entryKey: String?) {
        byEntry[entryKey]?.forEach { (item, answer) ->
            key(item.runId, item.id) { InputMessageCard(item, answer) { state.select(item) } }
        }
        if (snapshot == null) return
        if (entryKey == planKey && plan != null) {
            PlanMessageCard(plan, executable, WorkflowCommand.from(snapshot, RunMode.PLAN) != null) {
                state.selected = PendingActionKind.Plan
            }
        }
        if (entryKey == goalKey && goal != null) {
            GoalMessageCard(goal, snapshot.plan, state.usage, WorkflowCommand.from(snapshot, RunMode.GOAL) != null,
                paused, pauseGoal) { state.selected = PendingActionKind.Goal }
        }
    }
}

@Composable
internal fun rememberDecisionCards(
    entries: List<Entry>, running: Boolean, paused: Boolean, togglePause: (() -> Unit)?,
): DecisionCards? {
    val state = LocalConversationDecisions.current ?: return null
    val dock = LocalRunInputDock.current
    val answers = dock?.submitted?.toList().orEmpty()
    val snapshot = state.snapshot
    val inputs = remember(state, state.items, answers) {
        val pending = state.items.filter { it.kind == PendingActionKind.Input }
        val submitted = answers.filter { answer ->
            answer.scope == state.id && pending.none { it.id == answer.id && it.runId == answer.run }
        }.map { ConversationPendingActionItem(PendingActionKind.Input, it.id, it.title, it.run) to it.summary }
        submitted + pending.map { it to null }
    }
    if (snapshot?.checklist == null && snapshot?.goal == null && inputs.isEmpty()) return null
    return remember(state, snapshot, entries, inputs, running, paused, togglePause) {
        DecisionCards(entries, state, snapshot, inputs, running, paused, togglePause)
    }
}
