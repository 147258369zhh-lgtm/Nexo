package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.application.api.WorkflowStateEngine
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowRequirements
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

interface WorkflowCommandMatcher {
    val mode: RunMode
    fun matches(snapshot: WorkflowSnapshot): Boolean
}

interface WorkflowCoordinatorHost {
    fun verifyPolicyAttached(policy: WorkflowRunPolicyEngine)
    fun throwIfStopped()
    fun isCancellationThrowable(error: Throwable): Boolean
    suspend fun coordinateTool(scope: String, tool: String, args: JSONObject, proposal: ReviewedProposal?): JSONObject
    fun trace(runId: String, round: Int, event: String, tool: String, code: String, count: Int)
}

/**
 * Clean single-owner lifecycle controller per top-level run.
 *
 * - CHAT: zero workflow interference or regex delivery blocks; model may voluntarily track steps via `plan_manage`.
 * - PLAN: two-phase (Read-Only Research & Plan -> explicit user approval via button -> Execute).
 * - GOAL: confirms the draft before running, then tracks progress with bounded continuation prompts.
 */
open class WorkflowCoordinatorCore(
    private val store: WorkflowStoreEngine,
    private val policy: WorkflowRunPolicyEngine,
    private val request: String,
    private val toolsSupported: Boolean,
    private val host: WorkflowCoordinatorHost,
) : WorkflowPolicyCoordinator {
    override val originalRequest: String get() = request
    private val scope = policy.scope
    private val run = policy.runId
    private fun state() = store.executionSnapshot(scope)
    private var first = state()
    private var currentRound = 0
    private var pendingSteering = ""
    private var consecutiveNoProgress = 0
    private var hasPrepared = false
    private var approved: PlanDocument? = null
    private var stopped = false
    private var waitingFor: String? = null
    final override var finalNote: String? = null
        private set

    suspend fun prepareCore(command: WorkflowCommandMatcher?, recovery: Boolean) {
        check(!hasPrepared && scope == first.scopeId)
        host.verifyPolicyAttached(policy)
        hasPrepared = true
        policy.bindCoordinator(this)
        trace("MODE_" + policy.mode.name)
        if (command != null && !recovery) {
            if (command.mode != policy.mode || !command.matches(first) || !policy.resumeAllowed || policy.reviewOnly) {
                changed()
            }
        }
        if (WorkflowIntent.stopRequested(request) && command == null && !recovery) {
            stop("任务已停止，未启动新的操作。")
            return
        }
        when (policy.mode) {
            RunMode.PLAN -> {
                val saved = first.checklist
                when {
                    policy.reviewOnly -> Unit
                    recovery && saved != null && policy.owns(saved) && !saved.reviewOnly -> approve(saved)
                    recovery -> Unit
                    saved?.reviewOnly == true && command == null -> Unit
                    policy.resumeAllowed && saved != null -> {
                        if (saved.steps.none { saved.progress[it.id]?.state != PlanStepState.DONE }) changed()
                        if (saved.reviewOnly && !WorkflowRequirements.isExecutableReview(saved)) {
                            stop("旧计划缺少可核验的结构，请重新生成并确认后执行。")
                            return
                        }
                        adopt(saved)
                        approve(state().checklist ?: changed())
                    }
                    !policy.requirePlanReview && !policy.resumeAllowed -> policy.enableDirectExecution()
                }
            }
            RunMode.GOAL -> {
                if (policy.reviewOnly) {
                    trace("WORKFLOW_STARTED")
                    return
                }
                val goal = first.goal?.takeUnless { WorkflowStateEngine.isTerminal(it.state) }
                when {
                    goal == null && (command != null || recovery) -> changed()
                    goal == null -> createAndStartGoal()
                    else -> resumeGoal(goal, first.plan, recovery)
                }
            }
            RunMode.CHAT -> Unit
            else -> Unit
        }
        trace("WORKFLOW_STARTED")
    }

    private fun approve(plan: PlanDocument) {
        policy.grantPlan(plan)
        approved = plan
    }

    private fun changed(): Nothing {
        trace("WORKFLOW_BLOCKED", "VERSION_CHANGED")
        throw AgentModelFailure("WORKFLOW_VERSION_CHANGED", false, "这份计划或目标已经更新，请查看当前版本后再继续。没有重复执行。")
    }

    private suspend fun adopt(plan: PlanDocument) {
        val args = JSONObject()
            .put("action", "adopt")
            .put("expected_revision", plan.revision)
            .put("plan_id", plan.planId.value)
            .put("goal_id", plan.goalId?.value)
        commit("plan_manage", args)
    }

    private suspend fun createAndStartGoal() {
        val objective = request.trim().removePrefix("/goal").trim()
        if (objective.isBlank()) {
            stop("需要先确定本次目标。")
            return
        }
        val criteria = WorkflowRequirements.criteria(objective).ifEmpty { listOf(objective) }
        val args = JSONObject()
            .put("action", "create")
            .put("objective", objective)
            .put("completion_criteria", JSONArray(criteria))
            .put("start_immediately", true)
        val created = commit("goal_manage", args)
        created.optJSONObject("goal")?.let { goalJson ->
            policy.activateGoal(
                GoalId(goalJson.getString("goal_id")),
                goalJson.getLong("revision"),
            )
        }
    }

    override suspend fun onGoalCreated(): JSONObject {
        val goal = state().goal ?: changed()
        if (goal.state == GoalState.RUNNING) {
            policy.activateGoal(goal.goalId, goal.revision)
            return store.goalSnapshotJson(scope) ?: JSONObject()
        }
        val started = store.activateGoalImmediately(scope, policy)
        return started.optJSONObject("goal") ?: JSONObject()
    }

    private suspend fun resumeGoal(goal: GoalSpec, plan: PlanDocument?, recovery: Boolean) {
        if (plan != null && (plan.planId != goal.planId || plan.goalId != goal.goalId)) changed()
        if (goal.state == GoalState.BUDGET_PAUSED) {
            stop("目标的累计预算已用尽。请先调高预算，再继续现有成果。")
            return
        }
        if (recovery && policy.ownsActiveGoal(goal.goalId)) return
        if (plan != null && !policy.owns(plan)) {
            if (recovery) changed()
            adopt(plan)
        }
        val resumed = store.activateGoalImmediately(scope, policy)
        if (!resumed.optBoolean("ok")) {
            trace("PROGRAM_ERROR", resumed.optString("code", "GOAL_RESUME_FAILED"))
            throw AgentModelFailure(
                resumed.optString("code", "GOAL_RESUME_FAILED"),
                false,
                resumed.optString("message", "恢复目标失败，请查看当前目标状态。"),
            )
        }
    }

    private suspend fun commit(tool: String, args: JSONObject, proposal: ReviewedProposal? = null): JSONObject {
        host.throwIfStopped()
        val result = host.coordinateTool(scope, tool, args, proposal)
        if (!result.optBoolean("ok")) {
            val code = result.optString("code", "WORKFLOW_ERROR")
            if (code in setOf("GOAL_REVISION_CONFLICT", "PLAN_REVISION_CONFLICT", "GOAL_EXECUTION_CHANGED")) changed()
            trace("PROGRAM_ERROR", code)
            throw AgentModelFailure(code, false, result.optString("message", "保存任务状态失败，已停止新的操作。"))
        }
        return result
    }

    override fun instruction(): String = WorkflowInstructions.forRun(
        policy = policy,
        state = state(),
        approved = approved,
        waiting = waitingFor,
        toolsSupported = toolsSupported,
    )

    override fun steer(text: String) {
        pendingSteering += "\n" + text
        if (WorkflowIntent.stopRequested(text)) stopped = true
    }

    override fun recordObservation(observation: WorkflowToolObservation, result: JSONObject?) {
        currentRound = maxOf(currentRound, observation.round)
        val code = observation.failureCode ?: result?.optString("code")?.takeIf(String::isNotBlank)
            ?: if (observation.success == true) "OK" else "VERIFY_FAILED"
        val eventName = when (observation.name) {
            "tool_activate" -> "TOOL_ACTIVATED"
            "tool_search", "tool_describe" -> "TOOL_DISCOVERED"
            else -> "TOOL_FINISHED"
        }
        trace(eventName, code, observation.name)
        if (result?.optBoolean("generated_files_scan_incomplete") == true) trace("SCAN_INCOMPLETE", code, observation.name)
        if (observation.name == "deliver_file" && observation.success == true) trace("DELIVERY_VERIFIED", "OK", observation.name, 1)
        if (observation.effectUnknown) trace("WORKFLOW_BLOCKED", "EFFECT_UNKNOWN", observation.name)
    }

    private fun trace(event: String, code: String = "", tool: String = "", count: Int = 0) {
        host.trace(run, currentRound, event, tool, code, count)
    }

    private fun stop(reason: String) {
        waitingFor = reason
        finalNote = reason
        policy.block(reason)
        trace("WORKFLOW_WAITING", "WAITING_USER")
    }

    override suspend fun afterReply(reply: String): String? {
        host.throwIfStopped()
        if (policy.isBlocked()) return null
        if (policy.mode == RunMode.GOAL && (stopped || policy.reviewOnly)) {
            store.interrupt(policy, "用户要求暂停执行", budget = false, input = false)
            return null
        }
        if (stopped) return null
        val state = state()
        return when (policy.mode) {
            RunMode.PLAN -> {
                if (policy.isPlanReviewStage()) {
                    if (reply.isNotBlank() && !(state.checklist?.reviewOnly == true && policy.owns(state.checklist) && state.checklist != first.checklist)) {
                        saveProposal(reply, state.checklist)
                    }
                }
                null
            }
            RunMode.GOAL -> finishGoal(state.goal, state.plan)
            RunMode.CHAT -> null
            else -> null
        }
    }

    private suspend fun saveProposal(reply: String, previous: PlanDocument?) {
        if (previous != null && !policy.owns(previous) && previous != first.checklist) {
            finalNote = "会话已有更新，保留了较新的方案。"
            return
        }
        val body = reply.trim()
        val steps = WorkflowRequirements.structuredPlan(body)
        if (steps == null) {
            finalNote = "本次回复未形成可执行计划。请补充信息或重新生成包含步骤和核验条件的计划。"
            return
        }
        val original = if (previous != null && !policy.owns(previous) && previous.reviewOnly &&
            WorkflowRequirements.modifiesPlan(request)
        ) {
            listOfNotNull(previous.originalRequest, request).joinToString("\n")
        } else {
            request
        }
        val args = JSONObject()
            .put("action", "set")
            .put("review_only", true)
            .put("steps", steps)
        try {
            commit("plan_manage", args, ReviewedProposal(body, (original + pendingSteering).trim()))
            trace("WORKFLOW_WAITING", "PLAN_REVIEW")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RunSuspendedForApprovalException) {
            throw failure
        } catch (failure: Throwable) {
            if (host.isCancellationThrowable(failure)) throw failure
            finalNote = "计划未能保存，暂时无法在输入框上方审阅或执行。请重新生成计划。"
            trace("PROGRAM_ERROR", "VERIFY_FAILED")
        }
    }

    private fun finishGoal(goal: GoalSpec?, plan: PlanDocument?): String? {
        if (goal == null || !policy.ownsActiveGoal(goal)) return null
        if (goal.state == GoalState.COMPLETED) trace("WORKFLOW_COMPLETED", "OK")
        if (goal.state != GoalState.RUNNING && goal.state != GoalState.VERIFYING) return null
        val ready = plan?.steps?.filter { step ->
            val status = plan.progress[step.id]?.state ?: PlanStepState.PENDING
            (status == PlanStepState.PENDING || status == PlanStepState.RUNNING) &&
                step.dependsOn.all { plan.progress[it]?.state == PlanStepState.DONE }
        }.orEmpty()
        val blocked = ready.isEmpty() && plan?.progress?.values?.any { it.state == PlanStepState.BLOCKED } == true
        val progressed = policy.recordNudgeCheck()
        consecutiveNoProgress = if (progressed) 0 else consecutiveNoProgress + 1
        val reason = when {
            blocked -> "剩余步骤受阻，暂时没有可独立执行的步骤"
            !toolsSupported -> "当前模型无法调用工具核验验收条件"
            consecutiveNoProgress >= 3 -> "连续多轮无新的可核验工具结果，尚未完成逐项验收"
            else -> null
        }
        if (reason != null) {
            store.pauseGoalDirectly(scope, policy, reason)
            finalNote = "目标已暂停，进度已保留。$reason。"
            trace("WORKFLOW_WAITING", "NO_PROGRESS")
            return null
        }
        if (!progressed) trace("WORKFLOW_BLOCKED", "NO_PROGRESS", count = ready.size)
        val next = when {
            plan?.steps.isNullOrEmpty() -> "尚未建立目标步骤。请用 plan_manage(action=\"set\", steps=[...]) 列出步骤并立即用工具推进。"
            ready.isNotEmpty() -> "请继续执行并核验可推进的步骤（" + ready.take(4).joinToString("、") { it.title } +
                "），用 plan_manage(action=\"update_step\", ...) 更新进度。"
            else -> "步骤已标记完成，但目标尚未通过逐项验收。请核对已有回执，仅补做缺失的核验。"
        }
        return next + "全部核验后按验收条件原文和顺序调用 goal_manage(action=\"finish\", summary=\"...\", " +
            "criteria_evidence=[{criterion: 验收条件原文, evidence: [工具回执编号]}])。不重复已执行的操作。" +
            "确有阻塞时调用 goal_manage(action=\"pause\", reason=\"...\")，需要用户决定时调用 request_user_input。"
    }

}
