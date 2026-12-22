package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RunUserInput
import io.github.mangi.nexo.agent.runtime.WorkflowCommand
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.application.approval.observeConversationPendingDecisions
import io.github.mangi.nexo.application.workflow.WorkflowApplicationActions
import io.github.mangi.nexo.ui.screens.control.LocalRunInputDock
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowRequirements
import io.github.zhh_lgtm.nexo.ui.chat.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

internal class ConversationDecisionState(val id: String) {
    var items by mutableStateOf(emptyList<ConversationPendingActionItem>())
    var snapshot by mutableStateOf<WorkflowSnapshot?>(null)
    var usage by mutableStateOf<WorkflowUsage?>(null)
    var listOpen by mutableStateOf(false)
    var selected by mutableStateOf<PendingActionKind?>(null)
    var editing by mutableStateOf(false)
    var focusPlan by mutableStateOf(false)
    var select: (ConversationPendingActionItem) -> Unit = {}
    var onShown: (String) -> Unit = {}
    fun open() {
        items.singleOrNull()?.let(select) ?: run { listOpen = items.isNotEmpty() }
    }
}

internal val LocalConversationDecisions = compositionLocalOf<ConversationDecisionState?> { null }

@Composable
private fun collectDecisions(id: String): Pair<WorkflowSnapshot?, List<ConversationPendingActionItem>> {
    val context = LocalContext.current.applicationContext
    val pending by remember(context, id) { observeConversationPendingDecisions(context, id) }
        .collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.RESUMED)
    val snapshot by remember(context, id) {
        GoalPlanNotepadStore.get(context).observeSnapshot(id).flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.RESUMED)
    val owned = snapshot?.takeIf { it.scopeId == id }
    return owned to remember(pending, owned) {
        buildList {
            pending?.inputs?.forEach {
                add(ConversationPendingActionItem(PendingActionKind.Input, it.part.requestId,
                    it.part.question.ifBlank { it.part.questions.firstOrNull()?.title.orEmpty().ifBlank { "等待你的回答" } },
                    it.runId, it.part.questions.size.coerceAtLeast(1),
                    it.part.questions.firstOrNull()?.options?.size ?: it.part.options.size,
                    it.part.requestId !in pending?.minimizedInputIds.orEmpty()))
            }
            pending?.approvals?.forEach {
                add(ConversationPendingActionItem(PendingActionKind.Approval, it.approvalId, "待审批 · " + it.title, it.runId))
            }
            val waiting = owned?.goal?.takeIf { it.state == GoalState.WAITING_USER }
            val hasQuestion = waiting != null && pending?.inputs.orEmpty().any { it.runId == waiting.executionRunId }
            addAll(owned?.workflowDecisions().orEmpty().filterNot { hasQuestion && it.kind == PendingActionKind.Goal })
        }
    }
}

internal val LocalPendingConversationIndex = compositionLocalOf<Set<io.github.zhh_lgtm.nexo.kernel.api.SessionId>> { emptySet() }

@Composable
internal fun rememberConversationHasPendingDecision(id: String): Boolean {
    if (id.isBlank()) return false
    val context = LocalContext.current.applicationContext
    val snapshot by remember(context, id) {
        GoalPlanNotepadStore.get(context).observeSnapshot(id).flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.RESUMED)
    val hasWorkflowDecision = snapshot?.takeIf { it.scopeId == id }?.workflowDecisions()?.isNotEmpty() == true
    return NexoRunMapper.canonicalSessionId(id) in LocalPendingConversationIndex.current || hasWorkflowDecision
}

@Composable
internal fun ConversationPendingDot(id: String) {
    if (rememberConversationHasPendingDecision(id)) PendingDot()
}

@Composable
internal fun ConversationDecisionProvider(id: String?, visible: Boolean, content: @Composable () -> Unit) {
    val state = remember(id) { id?.takeIf(String::isNotBlank)?.let(::ConversationDecisionState) }
    var shown by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    if (state != null) key(state.id) {
        val (snapshot, items) = collectDecisions(state.id)
        val dock = LocalRunInputDock.current
        val approval by NexoAppControlConfirmation.pending.collectAsStateWithLifecycle()
        val inbox by PendingApprovalInboxService.sheetOpen.collectAsStateWithLifecycle()
        val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
        val available = visible && lifecycle == Lifecycle.State.RESUMED && approval == null && !inbox &&
            items.none { it.expanded }
        SideEffect {
            state.onShown = { key ->
                if (key !in shown) shown = ArrayList(shown + key)
            }
            state.items = items
            state.snapshot = snapshot
            state.select = { item ->
                state.listOpen = false
                when (item.kind) {
                    PendingActionKind.Input -> {
                        dock?.preferredInputId = item.id
                        dock?.minimized?.remove(item.id)
                        RunUserInput.expand(item.id)
                    }
                    PendingActionKind.Approval -> PendingApprovalInboxService.openSheet(state.id)
                    else -> state.selected = item.kind
                }
            }
        }
        if (!available) {
            SideEffect { state.listOpen = false; state.selected = null; state.editing = false }
        } else if (state.listOpen && items.isNotEmpty()) {
            PendingActionList(items, { state.listOpen = false }, state.select)
        } else if (!state.editing && state.selected == null && items.firstOrNull()?.kind in
            setOf(PendingActionKind.Plan, PendingActionKind.Goal)) {
            val next = items.firstOrNull { it.id !in shown }
            if (next != null) LaunchedEffect(next.id) { state.selected = next.kind }
        }
    }
    CompositionLocalProvider(LocalConversationDecisions provides state, content = content)
}

@Composable
internal fun ConversationPendingBadge() {
    val state = LocalConversationDecisions.current ?: return
    PendingActionBadge(state.items.size, state::open)
}

@Composable
internal fun ConversationWorkflowHost(running: Boolean, paused: Boolean, togglePause: () -> Unit,
    setMode: (WorkflowMode) -> Unit, stop: () -> Unit = {}) {
    val state = LocalConversationDecisions.current ?: return
    key(state.id) {
        ConversationWorkflowContent(state, running, paused, togglePause, setMode, stop)
    }
}

@Composable
private fun ConversationWorkflowContent(
    state: ConversationDecisionState,
    running: Boolean,
    paused: Boolean,
    togglePause: () -> Unit,
    setMode: (WorkflowMode) -> Unit,
    stop: () -> Unit,
) {
    state.items.firstOrNull()?.let { first ->
        PendingActionBar(
            summary = first.summary,
            open = { state.select(first) },
            kind = first.kind,
            extraCount = (state.items.size - 1).coerceAtLeast(0),
            onOpenAll = if (state.items.size > 1) ({ state.listOpen = true }) else null,
        )
    }
    val snapshot = state.snapshot ?: return
    if (state.items.isEmpty()) WorkflowStatusCard(snapshot, running, paused, togglePause, state.usage) { state.selected = it }
    val save = LocalWorkflowGoalEditor.current
    val goal = snapshot.goal
    val context = LocalContext.current
    LaunchedEffect(goal, snapshot.updatedAt, running, paused) {
        if (goal == null) state.usage = null
        else try {
            val usage = WorkflowApplicationActions.usage(context, goal)
            state.usage = WorkflowUsage(usage.rounds, usage.tools, usage.duration)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            state.usage = null
            android.util.Log.w("NexoWorkflow", "Unable to read goal usage", error)
        }
    }
    if (state.editing && goal != null && save != null) {
        WorkflowGoalEditor(goal, running, onDismiss = { state.editing = false }, onSave = save)
    }
    val kind = state.selected ?: return
    val mode = if (kind == PendingActionKind.Plan) RunMode.PLAN else RunMode.GOAL
    val command = WorkflowCommand.from(snapshot, mode)
    if (command == null) {
        SideEffect { state.selected = null }
        return
    }
    val resume = LocalWorkflowContinuation.current
    val scope = rememberCoroutineScope()
    var confirm by remember(command) { mutableStateOf(false) }
    var error by remember(command) { mutableStateOf<String?>(null) }
    val executable = kind != PendingActionKind.Plan || snapshot.canExecuteChecklist()
    WorkflowDecisionDialog(snapshot, kind, running, confirm, error, executable, state.usage) { action ->
        when (action) {
            WorkflowDialogAction.Later -> if (confirm) confirm = false else state.selected = null
            WorkflowDialogAction.Stop -> if (running && kind == PendingActionKind.Goal) {
                state.selected = null
                stop()
            }
            WorkflowDialogAction.RequestDiscard -> confirm = true
            WorkflowDialogAction.ConfirmDiscard -> scope.launch {
                if (WorkflowApplicationActions.discardConfirmed(context, snapshot)) state.selected = null
                else { confirm = false; error = "计划已经更新，请重新核对。" }
            }
            WorkflowDialogAction.Execute -> if (executable && resume(command)) state.selected = null
                else error = "当前无法继续，请等待运行结束或退出消息编辑。"
            WorkflowDialogAction.Edit -> {
                state.selected = null
                if (mode == RunMode.GOAL) state.editing = true else {
                    setMode(WorkflowMode.PLAN)
                    state.focusPlan = true
                }
            }
        }
    }
    state.items.firstOrNull { it.kind == kind }?.let { item ->
        SideEffect { state.onShown(item.id) }
    }
}

internal fun WorkflowSnapshot.canExecuteChecklist() =
    checklist?.let { !it.reviewOnly || WorkflowRequirements.isExecutableReview(it) } == true
