package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.run.workflow.WorkflowRequirements
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.runtime.WorkflowCommand
import io.github.mangi.nexo.application.diagnostics.WorkflowTrace
import io.github.zhh_lgtm.nexo.application.api.WorkflowStateEngine
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal data class ReviewedProposal(val text: String, val request: String)

/**
 * Clean single-owner lifecycle controller per top-level run.
 *
 * - CHAT: zero workflow interference or regex delivery blocks; model may voluntarily track steps via `plan_manage`.
 * - PLAN: two-phase (Read-Only Research & Plan -> explicit user approval via button -> Execute).
 * - GOAL: starts RUNNING immediately with durable checkpoints, high budgets, and gentle anti-premature-stop nudges.
 */
internal class WorkflowCoordinator(
    private val context: Context,
    private val controller: AgentRunController,
    private val policy: WorkflowRunPolicy,
    private val request: String,
    private val toolsSupported: Boolean,
) {
    private val store = GoalPlanNotepadStore.get(context)
    private val scope = policy.scope
    private val run = policy.runId
    private fun state() = store.executionSnapshot(scope)
    private var first = state()
    private var currentRound = 0
    private var pendingSteering = ""
    private var goalNudges = 0
    private var hasPrepared = false
    private var approved: PlanDocument? = null
    private var stopped = false
    private var waitingFor: String? = null
    var finalNote: String? = null
        private set

    suspend fun prepare(command: WorkflowCommand?, recovery: Boolean) {
        check(!hasPrepared && controller.workflowPolicy === policy && scope == first.scopeId)
        hasPrepared = true
        policy.bind(this)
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
                    policy.resumeAllowed && saved != null -> {
                        if (saved.steps.none { saved.progress[it.id]?.state != PlanStepState.DONE }) changed()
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
        val criteria = WorkflowRequirements.criteria(objective)
        val args = JSONObject()
            .put("action", "create")
            .put("objective", objective)
            .put("completion_criteria", JSONArray(criteria))
            .put("start_immediately", true)
        val created = commit("goal_manage", args)
        created.optJSONObject("goal")?.let { goalJson ->
            policy.activateGoal(
                io.github.zhh_lgtm.nexo.kernel.api.GoalId(goalJson.getString("goal_id")),
                goalJson.getLong("revision"),
            )
        }
    }

    suspend fun onGoalCreated(): JSONObject {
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
            stop("目标的累计预算已用尽。请先在卡片中调高预算，再继续现有成果。")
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
        controller.throwIfStopped()
        val result = RuntimeInvocationScope.withControllerSuspend(controller) {
            WorkflowToolExecutor.coordinate(context, scope, tool, args, proposal)
        }
        if (!result.optBoolean("ok")) {
            val code = result.optString("code", "WORKFLOW_ERROR")
            if (code in setOf("GOAL_REVISION_CONFLICT", "PLAN_REVISION_CONFLICT", "GOAL_EXECUTION_CHANGED")) changed()
            trace("PROGRAM_ERROR", code)
            throw AgentModelFailure(code, false, result.optString("message", "保存任务状态失败，已停止新的操作。"))
        }
        return result
    }

    fun instruction(): String = WorkflowInstructions.forRun(
        policy = policy,
        state = state(),
        approved = approved,
        waiting = waitingFor,
        toolsSupported = toolsSupported,
    )

    fun steer(text: String) {
        pendingSteering += "\n" + text
        if (WorkflowIntent.stopRequested(text)) stopped = true
    }

    fun record(event: AgentEvent.ToolFinished, result: JSONObject?) {
        currentRound = maxOf(currentRound, event.round)
        val code = event.failureCode ?: result?.optString("code")?.takeIf(String::isNotBlank)
            ?: if (event.success == true) "OK" else "VERIFY_FAILED"
        val eventName = when (event.name) {
            "tool_activate" -> "TOOL_ACTIVATED"
            "tool_search", "tool_describe" -> "TOOL_DISCOVERED"
            else -> "TOOL_FINISHED"
        }
        trace(eventName, code, event.name)
        if (result?.optBoolean("generated_files_scan_incomplete") == true) trace("SCAN_INCOMPLETE", code, event.name)
        if (event.name == "deliver_file" && event.success == true) trace("DELIVERY_VERIFIED", "OK", event.name, 1)
        if (event.effectUnknown) trace("WORKFLOW_BLOCKED", "EFFECT_UNKNOWN", event.name)
    }

    private fun trace(event: String, code: String = "", tool: String = "", count: Int = 0) {
        WorkflowTrace.record(context, run, currentRound, event, tool, code, count)
    }

    private fun stop(reason: String) {
        waitingFor = reason
        policy.block(reason)
        trace("WORKFLOW_WAITING", "WAITING_USER")
    }

    suspend fun afterReply(reply: String): String? {
        controller.throwIfStopped()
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
                    if (reply.isNotBlank()) saveProposal(reply, state.checklist)
                }
                null
            }
            RunMode.GOAL -> finishGoal(state.goal, state.plan ?: state.checklist, reply)
            RunMode.CHAT -> null // Zero workflow interception or regex delivery overrides in Chat mode.
            else -> null
        }
    }

    private suspend fun saveProposal(reply: String, previous: PlanDocument?) {
        if (previous != null && !policy.owns(previous) && previous != first.checklist) {
            finalNote = "会话已有更新，保留了较新的方案。"
            return
        }
        val body = reply.trim()
        val original = if (previous != null && !policy.owns(previous) && previous.reviewOnly &&
            WorkflowRequirements.modifiesPlan(request)
        ) {
            listOfNotNull(previous.originalRequest, request).joinToString("\n")
        } else {
            request
        }
        val ownedCurrent = previous?.takeIf(policy::owns)
        val args = JSONObject()
            .put("action", "set")
            .put("review_only", true)
            .put("steps", WorkflowRequirements.projection(body, ownedCurrent))
        try {
            commit("plan_manage", args, ReviewedProposal(body, (original + pendingSteering).trim()))
            trace("WORKFLOW_WAITING", "PLAN_REVIEW")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: io.github.mangi.nexo.agent.runtime.AgentRunCancelledException) {
            throw failure
        } catch (failure: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
            throw failure
        } catch (_: Exception) {
            trace("PROGRAM_ERROR", "VERIFY_FAILED")
        }
    }

    private fun finishGoal(goal: GoalSpec?, plan: PlanDocument?, reply: String): String? {
        if (goal == null || !policy.ownsActiveGoal(goal.goalId)) return null
        if (goal.state in setOf(GoalState.COMPLETED, GoalState.CANCELLED, GoalState.FAILED, GoalState.PAUSED, GoalState.WAITING_USER, GoalState.BUDGET_PAUSED)) {
            if (goal.state == GoalState.COMPLETED) trace("WORKFLOW_COMPLETED", "OK")
            return null
        }
        val unfinishedActionable = plan?.steps.orEmpty().filter { step ->
            val st = plan?.progress?.get(step.id)?.state ?: PlanStepState.PENDING
            st == PlanStepState.PENDING || st == PlanStepState.RUNNING
        }
        val hasBlocked = plan?.steps.orEmpty().any { step ->
            plan?.progress?.get(step.id)?.state == PlanStepState.BLOCKED
        }
        // Gentle anti-premature-stop nudge (Decision 2A): only nudge when explicitly unfinished steps remain
        // and the agent made real progress since the last nudge.
        if (unfinishedActionable.isNotEmpty() && toolsSupported && goalNudges < MAX_GOAL_NUDGES && policy.recordNudgeCheck()) {
            goalNudges++
            trace("WORKFLOW_BLOCKED", "NO_PROGRESS", count = unfinishedActionable.size)
            val names = unfinishedActionable.take(4).joinToString("、") { it.title }
            return "持久目标尚有未完成的步骤（$names）。请直接继续推进并核验结果，完成后调用 goal_manage(action=\"finish\", summary=\"...\") 结案；如遇到客观无法绕过的阻塞或需要用户决定，请调用 goal_manage(action=\"pause\", reason=\"...\") 或 request_user_input。"
        }
        if (unfinishedActionable.isEmpty() && !hasBlocked && reply.isNotBlank() &&
            store.completeGoalDirectly(scope, policy, reply.take(1_200))) {
            trace("WORKFLOW_COMPLETED", "OK")
            return null
        }
        // Gracefully pause and keep the full reply + progress instead of crashing with runtime_failed.
        store.pauseGoalDirectly(scope, policy, "目标尚有未完成或受阻项，进度已保留")
        trace("WORKFLOW_WAITING", "NO_PROGRESS")
        return null
    }

    private companion object {
        const val MAX_GOAL_NUDGES = 2
    }
}
