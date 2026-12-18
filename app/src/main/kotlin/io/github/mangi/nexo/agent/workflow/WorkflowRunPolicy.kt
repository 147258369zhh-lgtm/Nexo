package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.run.workflow.WorkflowEvidence
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowChecklist
import io.github.mangi.nexo.agent.capability.ToolEffectResolver
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.NexoExecutionIds
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONObject

/**
 * Single authoritative per-run workflow policy shared by tool visibility, lazy discovery,
 * subagent sandboxing, and execution authorization.
 *
 * Design invariants:
 * - SIMPLE: no tools.
 * - CHAT: full PolicyEngine permissions; model may optionally track steps via `plan_manage` with zero locks.
 * - PLAN (Phase 1 — review): strictly read-only via [ToolEffectResolver] (all whole-tool reads,
 *   verified read-only sub-actions, sandboxed read-only subagent, `request_user_input`, `plan_manage`).
 *   Raw `terminal` and all write tools are hidden and denied.
 * - PLAN (Phase 2 — approved executing): full PolicyEngine permissions (unless crash recovery requires read-only review).
 * - GOAL: starts RUNNING immediately with full PolicyEngine permissions; bounded by durable GoalBudget + PolicyEngine.
 */
internal class WorkflowRunPolicy(
    mode: RunMode,
    val runId: String,
    val scope: String,
    val reviewOnly: Boolean,
    val resumeAllowed: Boolean = false,
    val allowAutoEscalation: Boolean = false,
    val requirePlanReview: Boolean = false,
    private val snapshot: () -> WorkflowSnapshot,
) {
    @Volatile
    var mode: RunMode = mode
        private set

    @Volatile
    var coordinator: WorkflowCoordinator? = null
        private set

    @Volatile
    private var escalatedFromChat: Boolean = false

    @Volatile
    private var planExecutionApproved: Boolean = mode == RunMode.PLAN && !reviewOnly && !requirePlanReview

    @Volatile
    private var blocked: Boolean = false

    @Volatile
    private var effectReviewRequired: Boolean = false

    @Volatile
    private var activeGoal: GoalVersion? = null

    private val initialGoal = if (mode == RunMode.GOAL) snapshot().goal else null
    private data class GoalVersion(val id: GoalId, val revision: Long)
    private val evidence = WorkflowEvidence()
    val checklist = WorkflowChecklist(runId)

    @Volatile
    private var verifyingStep = false

    fun bind(owner: WorkflowCoordinator) {
        coordinator = owner
    }

    fun escalateFromChat(target: RunMode): Boolean {
        if (!allowAutoEscalation || mode != RunMode.CHAT || reviewOnly) return false
        if (target != RunMode.PLAN && target != RunMode.GOAL) return false
        mode = target
        escalatedFromChat = true
        if (target == RunMode.PLAN) planExecutionApproved = false
        return true
    }

    fun revertEscalationToChat() {
        if (!escalatedFromChat) return
        escalatedFromChat = false
        mode = RunMode.CHAT
    }

    fun onSteering(text: String) {
        if (WorkflowIntent.stopRequested(text)) blocked = true
        coordinator?.steer(text)
    }

    fun isBlocked(): Boolean = blocked || effectReviewRequired

    fun block(@Suppress("UNUSED_PARAMETER") reason: String) {
        blocked = true
    }

    fun requireEffectReview() {
        effectReviewRequired = true
    }

    fun enableDirectExecution() {
        if (mode == RunMode.PLAN && !reviewOnly) {
            planExecutionApproved = true
        }
    }

    fun grantPlan(plan: PlanDocument) {
        if (mode == RunMode.PLAN && !reviewOnly && !plan.reviewOnly) {
            planExecutionApproved = true
        }
    }

    fun isPlanReviewStage(): Boolean = when {
        reviewOnly -> true
        mode == RunMode.PLAN -> !planExecutionApproved
        else -> false
    }

    fun requiresReadOnlySubagent(): Boolean = effectReviewRequired || verifyingStep || isPlanReviewStage()

    fun mayStartGoal(@Suppress("UNUSED_PARAMETER") goal: GoalSpec): Boolean = !reviewOnly && !isBlocked()

    fun activateGoal(id: GoalId, revision: Long) {
        val goal = snapshot().goal?.takeIf { it.goalId == id && it.revision == revision } ?: return
        activeGoal = GoalVersion(goal.goalId, goal.revision)
    }

    internal fun activeGoalSnapshot(): Pair<GoalId, Long>? = activeGoal?.let { it.id to it.revision }

    fun ownsActiveGoal(goal: GoalSpec): Boolean =
        activeGoal == GoalVersion(goal.goalId, goal.revision) && (goal.executionRunId == null || goal.executionRunId == runId)

    fun ownsActiveGoal(id: GoalId): Boolean = snapshot().goal?.let { it.goalId == id && ownsActiveGoal(it) } == true

    fun owns(plan: PlanDocument?): Boolean = plan?.executionRunId == runId

    /** A durable question must never carry an old objective's answer into a new revision. */
    fun inputGoalRevision(): String? = if (mode == RunMode.GOAL) goalRevisionKey(snapshot().goal) else null

    fun refreshVisibility() {
        val state = snapshot()
        val plan = if (mode == RunMode.GOAL) state.plan else state.checklist
        verifyingStep = plan?.takeIf(::owns)?.progress?.values?.any { it.recoveryVerification } == true
    }

    fun mustVerifyLegacyGoal(goal: GoalSpec?): Boolean = goal != null && goal.goalId == initialGoal?.goalId &&
        initialGoal.state in setOf(GoalState.RUNNING, GoalState.VERIFYING, GoalState.PAUSED, GoalState.WAITING_USER, GoalState.BUDGET_PAUSED)

    /** Unified tool visibility predicate using [ToolEffectResolver] and live [ToolDescriptor]. */
    fun visible(tool: String, descriptor: ToolDescriptor? = null): Boolean {
        if (mode == RunMode.SIMPLE) return false
        if (effectReviewRequired || verifyingStep) {
            return ToolEffectResolver.isVisibleInReadOnlyStage(
                toolId = tool,
                descriptor = descriptor,
                allowWorkflowTools = true,
                allowSubagent = false,
            )
        }
        if (isPlanReviewStage()) {
            return ToolEffectResolver.isVisibleInReadOnlyStage(
                toolId = tool,
                descriptor = descriptor,
                allowWorkflowTools = true,
                allowSubagent = true,
            )
        }
        return true
    }

    /** Overload kept for callers that only have a pre-classified [EffectClass]. */
    fun visible(tool: String, effect: EffectClass): Boolean {
        if (mode == RunMode.SIMPLE) return false
        if (effectReviewRequired || verifyingStep) {
            return effect == EffectClass.READ || ToolEffectResolver.isVisibleInReadOnlyStage(
                toolId = tool,
                descriptor = null,
                allowWorkflowTools = true,
                allowSubagent = false,
            )
        }
        if (isPlanReviewStage()) {
            return effect == EffectClass.READ || ToolEffectResolver.isVisibleInReadOnlyStage(
                toolId = tool,
                descriptor = null,
                allowWorkflowTools = true,
                allowSubagent = true,
            )
        }
        return true
    }

    internal data class ModelRound(val presentReply: Boolean, val hostedRead: Boolean)

    /** Never suppress a model's prose answer; Plan proposals and Goal updates are always presented. */
    fun beginModelRound(): ModelRound =
        if (mode == RunMode.SIMPLE) ModelRound(presentReply = true, hostedRead = false)
        else ModelRound(presentReply = true, hostedRead = true)

    /** Unified argument-aware execution authorization aligned 1:1 with [visible]. */
    fun allows(
        tool: String,
        effect: EffectClass,
        arguments: JSONObject,
        child: Boolean = false,
        descriptor: ToolDescriptor? = null,
    ): Boolean {
        if (mode == RunMode.SIMPLE) return false
        val action = arguments.optString("action").trim().lowercase()
        if (effectReviewRequired || verifyingStep) {
            if (!effectReviewRequired && !child && tool == "plan_manage" && action in setOf("progress", "update_step")) {
                return true
            }
            if (tool in WORKFLOW_TOOLS) return action in ToolEffectResolver.WORKFLOW_READ_ACTIONS
            return effect == EffectClass.READ ||
                ToolEffectResolver.isProvenReadOnlyCall(tool, arguments, descriptor, allowFixedTerminalRead = false)
        }
        if (isPlanReviewStage()) {
            if (tool == "plan_manage" && !child) {
                return action in setOf("", "status", "revision", "set", "replace")
            }
            if (tool in WORKFLOW_TOOLS) {
                return action in ToolEffectResolver.WORKFLOW_READ_ACTIONS
            }
            if (tool == "subagent") {
                return !child
            }
            return effect == EffectClass.READ ||
                ToolEffectResolver.isProvenReadOnlyCall(tool, arguments, descriptor, allowFixedTerminalRead = false)
        }
        if (tool in WORKFLOW_TOOLS && child) {
            return action in ToolEffectResolver.WORKFLOW_READ_ACTIONS
        }
        if (mode == RunMode.PLAN && tool == "goal_manage") {
            return action in ToolEffectResolver.WORKFLOW_READ_ACTIONS
        }
        return true
    }

    suspend fun afterReply(reply: String): String? = coordinator?.afterReply(reply)

    fun observe(event: AgentEvent.ToolFinished, arguments: String = "", rawResult: String = "", verifiedResult: Boolean = true) {
        val parsed = runCatching { if (rawResult.isNotBlank()) JSONObject(rawResult) else null }.getOrNull()
        coordinator?.record(event, parsed)
        if (!verifiedResult || event.success != true || event.effectUnknown) return
        if (event.name in NON_EVIDENCE) return
        val state = snapshot()
        val goal = if (mode == RunMode.GOAL) state.goal?.takeIf(::ownsActiveGoal) ?: return else null
        val plan = if (mode == RunMode.GOAL) state.plan else state.checklist
        evidence.record(event.toolCallId, NexoExecutionIds.tool(runId, event.round, event.toolCallId),
            event.name, arguments, goal, plan?.takeIf(::owns))
    }

    fun recordNudgeCheck(): Boolean = evidence.nudge()

    fun evidenceRef(id: String, step: String, goal: GoalSpec? = null): String? {
        val active = if (mode == RunMode.GOAL) goal?.takeIf(::ownsActiveGoal) ?: return null else null
        return evidence.reference(id, step, active)
    }

    fun clearStepEvidence(step: String) = evidence.forget(step)

    fun completionReferences(goal: GoalSpec, evidence: List<String>): List<String>? {
        if (mode != RunMode.GOAL || reviewOnly || !ownsActiveGoal(goal)) return null
        return this.evidence.completion(goal, evidence)
    }

    fun receiptLabel(callId: String): String? = evidence.label(callId)

    /** Legacy hook kept returning null; coordinator owns any Goal continuation nudges cleanly. */
    fun nextInstruction(): String? = null

    fun stageDenialReason(tool: String, effect: EffectClass): String = when {
        effectReviewRequired || verifyingStep ->
            "上次中断包含状态未确认的操作，当前只允许只读核对，不能执行写入或副作用操作。"
        isPlanReviewStage() ->
            "当前处于计划审阅期（只读调研阶段），不允许执行写入或副作用操作 $tool（effect=${effect.name}）。" +
                "请使用只读工具或混合工具的只读查询动作完成调研，并在对话中给出完整方案，等待用户确认后再执行。"
        else ->
            "当前工作流阶段暂不允许执行 $tool（effect=${effect.name}）。"
    }

    /**
     * Never turn a completed prose answer, a paused Goal, or a Plan with an honest BLOCKED step
     * into `runtime_failed`. Only hard crash-recovery effect review blocks completion.
     */
    fun incompleteOutcome(): AgentModelFailure? {
        if (effectReviewRequired) {
            return AgentModelFailure(
                "WORKFLOW_RECOVERY_EFFECT_REVIEW_REQUIRED",
                false,
                "有操作结果未确认。本次已停止新的写入，请先核对执行记录。",
            )
        }
        return null
    }

    companion object {
        private val WORKFLOW_TOOLS = setOf("goal_manage", "plan_manage", "notepad_manage")
        private val NON_EVIDENCE = WORKFLOW_TOOLS + setOf("request_user_input", "tool_search", "tool_describe", "tool_activate", "wait")

        fun reviewOnly(prompt: String): Boolean = WorkflowIntent.reviewOnly(prompt)
        fun requiresReview(prompt: String): Boolean = WorkflowIntent.requiresReview(prompt)
    }
}

/** The no-goal checkpoint is distinct from old records without a checkpoint. */
internal fun goalRevisionKey(goal: GoalSpec?): String = goal?.let { "${it.goalId.value}:${it.revision}" } ?: "none"
