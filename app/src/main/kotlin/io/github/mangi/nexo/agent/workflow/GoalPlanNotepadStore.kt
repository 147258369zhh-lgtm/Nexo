package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.run.workflow.WorkflowStateFiles
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowPlanJsonCodec
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowStepRecovery
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowDocumentCodec.goalJson
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowDocumentCodec.parseGoal
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowDocumentCodec.planJson
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowDocumentCodec.parsePlan
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowDocumentCodec.notepadJson
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowDocumentCodec.parseNotepad
import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.GoalTransition
import io.github.zhh_lgtm.nexo.application.api.WorkflowActor
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.application.api.WorkflowStateEngine
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalCompletionNote
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import kotlinx.coroutines.flow.map
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Issued by the local confirmation path, never deserialized from model arguments. */
internal data class WorkflowLocalApproval(val scopeId: String, val stateHash: String)

/** Durable Goal, Plan and conversation Notepad state for one conversation/project scope. */
internal class GoalPlanNotepadStore private constructor(private val appContext: Context) {
    private val states = WorkflowStateFiles(appContext.filesDir)

    fun observeSnapshot(scopeId: String) = states.observe(scopeId, ::snapshot)

    @Synchronized
    fun snapshot(scopeId: String): WorkflowSnapshot = decode(scopeId, states.readForDisplay(scopeId))

    @Synchronized
    fun executionSnapshot(scopeId: String): WorkflowSnapshot = decode(scopeId, states.readForExecution(scopeId))

    /** The persisted goal is authoritative for this run; the in-process latch is the fast path. */
    @Synchronized
    fun isTerminalGoal(scopeId: String, goalId: GoalId): Boolean = runCatching {
        executionSnapshot(scopeId).goal?.let { it.goalId == goalId && it.state in terminalGoalStates } == true
    }.getOrDefault(false)

    /** Paused goals keep their checkpoint and plan, but no new effectful work may start. */
    @Synchronized
    fun isPausedGoal(scopeId: String, goalId: GoalId): Boolean = runCatching {
        executionSnapshot(scopeId).goal?.let { it.goalId == goalId && WorkflowStateEngine.isPaused(it.state) } == true
    }.getOrDefault(false)

    /** Persist the user's workflow mode without creating a goal or plan implicitly. */
    @Synchronized
    fun setMode(scopeId: String, mode: WorkflowMode): WorkflowSnapshot {
        val current = executionSnapshot(scopeId)
        if (current.mode == mode) return current
        val updated = current.copy(mode = mode, updatedAt = System.currentTimeMillis())
        write(scopeId, updated)
        return updated
    }

    /** Validate before asking the current run to stop; the persisted version is checked again at commit. */
    @Synchronized
    fun ownerGoalEditChangesContent(scopeId: String, edit: OwnerGoalEdit): Boolean {
        val goal = executionSnapshot(scopeId).goal ?: error("GOAL_NOT_FOUND")
        return projectOwnerGoalEdit(goal, edit).contentDiffersFrom(goal)
    }

    @Synchronized
    fun ownerGoalEditHasChanges(scopeId: String, edit: OwnerGoalEdit): Boolean {
        val goal = executionSnapshot(scopeId).goal ?: error("GOAL_NOT_FOUND")
        return projectOwnerGoalEdit(goal, edit) != goal
    }

    /** Owner edit is not a model tool. The initiating surface must settle any active run first. */
    @Synchronized
    fun editOwnerGoal(scopeId: String, edit: OwnerGoalEdit): WorkflowSnapshot = commitOwnerGoalEdit(scopeId, edit, false)

    /** Called only by the Runtime owner while it holds admission and has verified the old ledger. */
    @Synchronized
    fun editDrainedOwnerGoal(scopeId: String, edit: OwnerGoalEdit, beforeReplace: () -> Unit): WorkflowSnapshot =
        commitOwnerGoalEdit(scopeId, edit, true, beforeReplace)

    private fun commitOwnerGoalEdit(
        scopeId: String,
        edit: OwnerGoalEdit,
        drained: Boolean,
        beforeReplace: () -> Unit = {},
    ): WorkflowSnapshot {
        val current = executionSnapshot(scopeId)
        val goal = current.goal ?: error("GOAL_NOT_FOUND")
        val revised = projectOwnerGoalEdit(goal, edit)
        val revisedBudget = revised.budget
        val contentChanged = revised.contentDiffersFrom(goal)
        check(drained || !contentChanged || goal.state !in activeExecutionStates) { "GOAL_EDIT_STILL_RUNNING" }
        if (!contentChanged && revisedBudget == goal.budget) return current
        val nextState = when {
            contentChanged -> GoalState.DRAFT
            goal.state == GoalState.BUDGET_PAUSED -> afterBudgetEdit(goal, revisedBudget)
            drained && goal.state in activeExecutionStates -> GoalState.PAUSED
            else -> goal.state
        }
        val updated = current.copy(
            goal = revised.copy(
                revision = goal.revision + 1,
                state = nextState,
                completionNote = if (contentChanged) null else goal.completionNote,
                executionRunId = if (contentChanged) null else goal.executionRunId,
                planId = if (contentChanged) null else goal.planId),
            plan = if (contentChanged) null else current.plan,
            ownerBudgetGoalId = if (revisedBudget != goal.budget) goal.goalId else current.ownerBudgetGoalId,
            updatedAt = System.currentTimeMillis(),
        )
        write(scopeId, updated, beforeReplace)
        return updated
    }

    private fun projectOwnerGoalEdit(goal: GoalSpec, edit: OwnerGoalEdit): GoalSpec {
        check(goal.goalId == edit.goalId && goal.revision == edit.revision && goal.budget == edit.originalBudget) {
            "GOAL_EDIT_CONFLICT"
        }
        val objective = edit.objective.trim()
        val criteria = edit.criteria.map(String::trim).filter(String::isNotEmpty).distinct()
        require(objective.length in 1..1200 && criteria.size in 1..30 && criteria.all { it.length <= 500 }) {
            "GOAL_EDIT_INVALID"
        }
        return goal.copy(objective = objective, completionCriteria = criteria, budget = edit.budget.applyTo(goal.budget))
    }

    private fun GoalSpec.contentDiffersFrom(other: GoalSpec): Boolean =
        objective != other.objective || completionCriteria != other.completionCriteria

    private fun afterBudgetEdit(goal: GoalSpec, next: RunBudget): GoalState {
        if (goal.state != GoalState.BUDGET_PAUSED || next == goal.budget) return goal.state
        val old = goal.budget
        val increased = (next.hardRounds ?: 0) > (old.hardRounds ?: 0) ||
            (next.hardToolCalls ?: 0) > (old.hardToolCalls ?: 0) ||
            (next.hardDurationMs ?: 0L) > (old.hardDurationMs ?: 0L) ||
            (next.costLimitMicros ?: 0L) > (old.costLimitMicros ?: 0L)
        if (!increased) return goal.state
        val session = io.github.mangi.nexo.agent.runtime.NexoRunMapper.canonicalSessionId(goal.sessionId.value)
        val used = io.github.mangi.nexo.data.repository.NexoExecutionStore.get(appContext)
            .goalUsage(session, goal.goalId, next.costCurrency)
        return if (used.remaining(next) != null) GoalState.PAUSED else goal.state
    }

    @Synchronized
    fun goalManage(scopeId: String, arguments: JSONObject, approval: WorkflowLocalApproval? = null,
        policy: WorkflowRunPolicy? = null): JSONObject = runCatching {
        val action = arguments.optString("action", "status")
        val current = executionSnapshot(scopeId)
        if (action in setOf("update", "pause", "finish")) {
            val goal = current.goal ?: error("GOAL_NOT_FOUND")
            val requested = arguments.optString("goal_id").trim()
            check(requested.isEmpty() || requested == goal.goalId.value) { "GOAL_SCOPE_MISMATCH" }
            if (arguments.has("expected_revision")) {
                check(arguments.getLong("expected_revision") == goal.revision) { "GOAL_REVISION_CONFLICT" }
            }
            if (policy != null) {
                check(policy.scope == scopeId) { "WORKFLOW_SCOPE_REQUIRED" }
                if (policy.activeGoalSnapshot() != null) {
                    check(policy.ownsActiveGoal(goal)) { "GOAL_EXECUTION_CHANGED" }
                }
            }
        }
        when (action) {
            "status" -> stateJson(current).put("ok", true).also { json ->
                current.checklist?.let { checklist ->
                    json.put("checklist", planJson(checklist))
                    json.put("checklist_revision", checklist.revision)
                    if (current.plan == null) json.put("current_revision", checklist.revision)
                }
            }
            "create" -> {
                val existingGoal = current.goal
                if (existingGoal != null && existingGoal.state !in terminalGoalStates) {
                    error("GOAL_ALREADY_ACTIVE")
                }
                val now = System.currentTimeMillis()
                val startImmediately = arguments.optBoolean("start_immediately", false) && policy != null
                val criteria = arguments.optJSONArray("completion_criteria").stringList()
                val objective = arguments.optString("objective").trim().also {
                    require(it.isNotBlank()) { "objective 不能为空" }
                }
                val goal = GoalSpec(
                    goalId = GoalId("goal-${UUID.randomUUID()}"),
                    sessionId = SessionId(scopeId),
                    objective = objective,
                    constraints = arguments.optJSONArray("constraints").stringList(),
                    completionCriteria = criteria.ifEmpty { listOf(objective) },
                    state = if (startImmediately) GoalState.RUNNING else GoalState.DRAFT,
                    budget = parseBudget(arguments),
                    executionRunId = if (startImmediately) policy?.runId else null,
                )
                write(scopeId, current.copy(goal = goal, plan = null, ownerBudgetGoalId = null, updatedAt = now))
                if (startImmediately) policy?.activateGoal(goal.goalId, goal.revision)
                stateJson(snapshot(scopeId)).put("ok", true)
            }
            "update" -> {
                val goal = current.goal ?: error("GOAL_NOT_FOUND")
                check(goal.state !in terminalGoalStates) { "GOAL_ALREADY_TERMINAL" }
                val objective = if (arguments.has("objective")) {
                    arguments.optString("objective").trim().ifBlank { goal.objective }
                } else goal.objective
                val constraints = if (arguments.has("constraints")) {
                    arguments.optJSONArray("constraints").stringList()
                } else goal.constraints
                val criteria = if (arguments.has("completion_criteria")) {
                    arguments.optJSONArray("completion_criteria").stringList().ifEmpty { goal.completionCriteria }
                } else goal.completionCriteria
                val updated = goal.copy(
                    objective = objective,
                    constraints = constraints,
                    completionCriteria = criteria,
                    revision = goal.revision + 1,
                )
                write(scopeId, current.copy(goal = updated, updatedAt = System.currentTimeMillis()))
                if (policy != null && updated.state == GoalState.RUNNING) {
                    policy.activateGoal(updated.goalId, updated.revision)
                }
                stateJson(snapshot(scopeId)).put("ok", true)
            }
            "finish" -> {
                val goal = current.goal ?: error("GOAL_NOT_FOUND")
                if (goal.state == GoalState.COMPLETED) return@runCatching stateJson(current).put("ok", true)
                check(goal.state !in terminalGoalStates) { "GOAL_ALREADY_TERMINAL" }
                val summary = arguments.optString("summary").trim().take(4_000)
                val missing = arguments.optJSONArray("missing_items").stringList()
                check(policy != null && policy.scope == scopeId && policy.ownsActiveGoal(goal)) { "GOAL_EXECUTION_CHANGED" }
                check(goal.state in activeExecutionStates) { "GOAL_NOT_RUNNING" }
                val refs = policy.completionReferences(goal, emptyList())
                check(refs != null && (goal.state != GoalState.VERIFYING || refs.isNotEmpty())) { "GOAL_EVIDENCE_REQUIRED" }
                val note = GoalCompletionNote(
                    coreCriteriaVerified = true,
                    missingNoncriticalItems = missing,
                    impact = summary,
                    evidence = refs,
                )
                val completed = goal.copy(
                    state = GoalState.COMPLETED,
                    completionNote = note,
                    executionRunId = policy.runId,
                )
                write(scopeId, current.copy(goal = completed, updatedAt = System.currentTimeMillis()))
                stateJson(snapshot(scopeId)).put("ok", true)
            }
            "pause" -> {
                val goal = current.goal ?: error("GOAL_NOT_FOUND")
                if (goal.state in terminalGoalStates) return@runCatching stateJson(current).put("ok", true)
                val paused = goal.copy(state = GoalState.PAUSED)
                write(scopeId, current.copy(goal = paused, updatedAt = System.currentTimeMillis()))
                stateJson(snapshot(scopeId)).put("ok", true).put("reason", arguments.optString("reason").trim())
            }
            "revise" -> {
                val goal = current.goal ?: error("GOAL_NOT_FOUND")
                require(goal.goalId.value == arguments.optString("goal_id")) { "goal_id 不匹配" }
                check(goal.state !in terminalGoalStates) { "GOAL_ALREADY_TERMINAL" }
                check(goal.state !in activeExecutionStates) { "GOAL_PAUSE_REQUIRED" }
                require(arguments.has("expected_revision")) { "expected_revision 不能为空" }
                require(goal.revision == arguments.getLong("expected_revision")) { "GOAL_REVISION_CONFLICT" }
                if (policy?.mode == RunMode.GOAL) {
                    check(current.plan?.progress.orEmpty().isEmpty()) { "GOAL_EDIT_REQUIRES_OWNER" }
                }
                val objective = if (arguments.has("objective")) {
                    arguments.optString("objective").trim().also { require(it.isNotBlank()) { "objective 不能为空" } }
                } else goal.objective
                val constraints = if (arguments.has("constraints")) {
                    arguments.optJSONArray("constraints").stringList()
                } else goal.constraints
                val completionCriteria = if (arguments.has("completion_criteria")) {
                    arguments.optJSONArray("completion_criteria").stringList()
                } else goal.completionCriteria
                // A revision is a new immutable goal version. Old plan approval and old checkpoints
                // no longer identify this task; explicitly return to plan approval.
                val revised = goal.copy(
                    objective = objective,
                    constraints = constraints,
                    completionCriteria = completionCriteria,
                    revision = goal.revision + 1,
                    completionNote = null,
                    executionRunId = null,
                    planId = null,
                    state = GoalState.WAITING_PLAN_APPROVAL,
                )
                write(scopeId, current.copy(goal = revised, plan = null, updatedAt = System.currentTimeMillis()))
                stateJson(snapshot(scopeId)).put("ok", true)
            }
            "transition" -> {
                val goal = current.goal ?: error("GOAL_NOT_FOUND")
                require(goal.goalId.value == arguments.optString("goal_id")) { "goal_id 不匹配" }
                val transition = parseTransition(arguments.optString("transition"))
                if (arguments.has("expected_revision")) check(goal.revision == arguments.getLong("expected_revision")) {
                    "GOAL_REVISION_CONFLICT"
                }
                if (policy != null && transition !in approvalTransitions && transition != GoalTransition.StartPlanning &&
                    transition != GoalTransition.Pause && goal.executionRunId != null) {
                    check(goal.executionRunId == policy.runId) { "GOAL_EXECUTION_CHANGED" }
                }
                val documented = if (transition == GoalTransition.Complete) {
                    val note = parseCompletionNote(arguments)
                    val committed = if (policy?.mode == RunMode.GOAL) {
                        check(policy.scope == scopeId) { "WORKFLOW_SCOPE_REQUIRED" }
                        val refs = policy.completionReferences(goal, note.evidence)
                        check(!refs.isNullOrEmpty()) { "GOAL_EVIDENCE_REQUIRED" }
                        note.copy(evidence = refs)
                    } else note
                    goal.copy(completionNote = committed)
                } else goal
                if (transition in approvalTransitions) {
                    check(approval != null && approval.scopeId == scopeId) { "LOCAL_APPROVAL_REQUIRED" }
                    check(approval.stateHash == fingerprint(current)) { "WORKFLOW_CHANGED_SINCE_APPROVAL" }
                }
                val changed = WorkflowStateEngine.transition(documented, transition)
                val next = if (policy != null && transition in approvalTransitions)
                    changed.copy(executionRunId = policy.runId) else changed
                write(scopeId, current.copy(goal = next, updatedAt = System.currentTimeMillis()))
                stateJson(snapshot(scopeId)).put("ok", true)
            }
            else -> error("UNKNOWN_GOAL_ACTION")
        }
    }.getOrElse { failure -> failureJson(failure) }

    @Synchronized
    fun increaseBudget(approval: ApprovedGoalBudgetIncrease): JSONObject {
        val current = executionSnapshot(approval.scope)
        check(fingerprint(current) == approval.stateHash) { "WORKFLOW_CHANGED_SINCE_APPROVAL" }
        val goal = checkNotNull(current.goal)
        check(goal.goalId == approval.goalId && goal.budget == approval.before) { "GOAL_SCOPE_MISMATCH" }
        write(approval.scope, current.copy(goal = goal.copy(budget = approval.after, state = afterBudgetEdit(goal, approval.after)),
            ownerBudgetGoalId = goal.goalId, updatedAt = System.currentTimeMillis()))
        return stateJson(executionSnapshot(approval.scope)).put("ok", true)
    }

    @Synchronized
    fun planManage(scopeId: String, arguments: JSONObject): JSONObject = runCatching {
        val action = arguments.optString("action", "status")
        val current = executionSnapshot(scopeId)
        when (action) {
            "status" -> stateJson(current).put("ok", true).also { json ->
                current.checklist?.let { checklist ->
                    json.put("checklist", planJson(checklist))
                    json.put("checklist_revision", checklist.revision)
                    if (current.plan == null) json.put("current_revision", checklist.revision)
                }
            }
            "replace" -> {
                val goalId = arguments.optString("goal_id").takeIf(String::isNotBlank)?.let(::GoalId)
                require(goalId == null || goalId == current.goal?.goalId) { "GOAL_SCOPE_MISMATCH" }
                check(current.plan?.executionRunId == null) { "CHECKLIST_ADOPT_REQUIRED" }
                check(current.goal?.state !in activeExecutionStates) { "GOAL_PAUSE_REQUIRED" }
                val planId = arguments.optString("plan_id").takeIf(String::isNotBlank)?.let(::PlanId)
                    ?: PlanId("plan-${UUID.randomUUID()}")
                require(arguments.has("expected_revision")) { "expected_revision 不能为空" }
                val expected = arguments.getLong("expected_revision")
                require((current.plan?.revision ?: 0L) == expected) { "PLAN_REVISION_CONFLICT" }
                val steps = WorkflowPlanJsonCodec.parsePlanSteps(arguments.getJSONArray("steps"))
                val plan = PlanDocument(
                    planId = planId,
                    goalId = goalId ?: current.goal?.goalId,
                    revision = (current.plan?.revision ?: 0L) + 1,
                    steps = steps,
                )
                val goal = current.goal?.copy(planId = plan.planId)
                write(scopeId, current.copy(goal = goal, plan = plan, updatedAt = System.currentTimeMillis()))
                stateJson(snapshot(scopeId)).put("ok", true)
            }
            else -> error("UNKNOWN_PLAN_ACTION")
        }
    }.getOrElse { failure ->
        val result = failureJson(failure)
        if (result.optString("code") in setOf("UNKNOWN_PLAN_ACTION", "PLAN_REVISION_CONFLICT")) {
            result.put("current_revision", executionSnapshot(scopeId).plan?.revision ?: 0)
                .put("hint", "Use action=replace to prepare the goal's plan with the current revision. Progress and adopt are checklist-only.")
        }
        result
    }

    @Synchronized
    fun checklistManage(scopeId: String, args: JSONObject, owner: WorkflowRunPolicy,
        reviewedProposal: ReviewedProposal? = null): JSONObject = runCatching {
        val current = executionSnapshot(scopeId)
        val goalMode = owner.mode == RunMode.GOAL
        val goal = current.goal
        val old = if (goalMode) current.plan else current.checklist
        val action = args.optString("action", "status").trim().lowercase()
        if (action == "status") return@runCatching checklistResult(current, old)
        check(owner.scope == scopeId) { "WORKFLOW_SCOPE_REQUIRED" }
        if (goalMode) {
            check(goal != null && !owner.reviewOnly && !WorkflowStateEngine.isTerminal(goal.state)) { "GOAL_REQUIRED" }
            check(old == null || (old.goalId == goal.goalId && old.planId == goal.planId)) { "GOAL_SCOPE_MISMATCH" }
        }
        val next = owner.checklist.apply(
            old, args, owner.mode,
            review = owner.isPlanReviewStage(),
            canAdopt = !owner.reviewOnly && owner.resumeAllowed,
            goalId = if (goalMode) goal?.goalId else null,
            verifyLegacyGoal = goalMode && owner.mustVerifyLegacyGoal(goal),
            proposal = reviewedProposal?.text,
            request = reviewedProposal?.request,
        ) { id, step -> owner.evidenceRef(id, step, goal) }
        if (next == old) return@runCatching checklistResult(current, old)
        val now = System.currentTimeMillis()
        val saved = if (goalMode) current.copy(plan = next, goal = goal?.copy(planId = next.planId), updatedAt = now)
            else current.copy(checklist = next, updatedAt = now)
        write(scopeId, saved)
        owner.checklist.committed(old, next, args, owner::clearStepEvidence)
        owner.refreshVisibility()
        checklistResult(saved, next)
    }.getOrElse { failure ->
        val result = failureJson(failure)
        val state = executionSnapshot(scopeId)
        val current = if (owner.mode == RunMode.GOAL) state.plan else state.checklist
        val code = result.optString("code")
        result.put("current_revision", current?.revision ?: 0)
            .put("hint", when (code) {
                "CHECKLIST_REQUIRED" -> "Call plan_manage(action=\"set\", steps=[...]) first."
                "CHECKLIST_STEP_UNKNOWN" -> "Check step_id via plan_manage(action=\"status\")."
                "UNKNOWN_PLAN_ACTION" -> "Use status, set, or update_step."
                else -> "Read plan_manage status before retrying."
            })
    }

    @Synchronized
    fun goalSnapshotJson(scopeId: String): JSONObject? = executionSnapshot(scopeId).goal?.let(::goalJson)

    @Synchronized
    fun activateGoalImmediately(scopeId: String, owner: WorkflowRunPolicy): JSONObject = runCatching {
        val current = executionSnapshot(scopeId)
        val goal = current.goal ?: error("GOAL_NOT_FOUND")
        check(goal.state !in terminalGoalStates) { "GOAL_ALREADY_TERMINAL" }
        check(goal.state != GoalState.BUDGET_PAUSED) { "WORKFLOW_GOAL_BUDGET_PAUSED" }
        val updated = goal.copy(state = GoalState.RUNNING, executionRunId = owner.runId)
        write(scopeId, current.copy(goal = updated, updatedAt = System.currentTimeMillis()))
        owner.activateGoal(updated.goalId, updated.revision)
        stateJson(snapshot(scopeId)).put("ok", true)
    }.getOrElse { failure -> failureJson(failure) }

    @Synchronized
    fun completeGoalDirectly(scopeId: String, owner: WorkflowRunPolicy, summary: String): Boolean {
        val current = executionSnapshot(scopeId)
        val goal = current.goal ?: return false
        if (scopeId != owner.scope || goal.state !in activeExecutionStates || !owner.ownsActiveGoal(goal)) return false
        if (current.plan?.steps?.any { current.plan?.progress?.get(it.id)?.state != PlanStepState.DONE } == true) return false
        val refs = owner.completionReferences(goal, emptyList()) ?: return false
        if (goal.state == GoalState.VERIFYING && refs.isEmpty()) return false
        val note = GoalCompletionNote(
            coreCriteriaVerified = true,
            missingNoncriticalItems = emptyList(),
            impact = summary.take(4_000),
            evidence = refs,
        )
        write(
            scopeId,
            current.copy(
                goal = goal.copy(state = GoalState.COMPLETED, completionNote = note, executionRunId = owner.runId),
                updatedAt = System.currentTimeMillis(),
            ),
        )
        return true
    }

    @Synchronized
    fun pauseGoalDirectly(scopeId: String, owner: WorkflowRunPolicy, @Suppress("UNUSED_PARAMETER") detail: String) {
        val current = executionSnapshot(scopeId)
        val goal = current.goal ?: return
        if (scopeId != owner.scope || goal.state !in activeExecutionStates || !owner.ownsActiveGoal(goal)) return
        write(
            scopeId,
            current.copy(
                goal = goal.copy(state = GoalState.PAUSED, executionRunId = owner.runId),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun checklistResult(state: WorkflowSnapshot, plan: PlanDocument?): JSONObject =
        stateJson(state.copy(plan = plan)).put("ok", true).put("current_revision", plan?.revision ?: 0)

    @Synchronized
    fun resumeChecklistInput(owner: WorkflowRunPolicy, originalRunId: String) {
        val current = executionSnapshot(owner.scope)
        val goalMode = owner.mode == RunMode.GOAL
        val plan = (if (goalMode) current.plan else current.checklist) ?: return
        check(plan.executionRunId == originalRunId) { "WORKFLOW_INPUT_CHECKPOINT_CHANGED" }
        val updated = WorkflowStepRecovery.resumeInput(plan, owner.runId)
        val now = System.currentTimeMillis()
        write(owner.scope, if (goalMode) current.copy(plan = updated, updatedAt = now)
            else current.copy(checklist = updated, updatedAt = now))
        owner.refreshVisibility()
    }

    /**
     * Transfers in-flight step ownership after a 0-thread Pending Approval Inbox suspension
     * (the suspended call never dispatched, so the active running step remains live).
     */
    @Synchronized
    fun resumeApprovalCheckpoint(owner: WorkflowRunPolicy, previousRunIds: Set<String>) {
        val current = executionSnapshot(owner.scope)
        val goalMode = owner.mode == RunMode.GOAL
        val plan = if (goalMode) current.plan else current.checklist
        val ownedBySuspendedParent = plan != null && plan.executionRunId in previousRunIds
        if (plan != null && plan.executionRunId in previousRunIds && plan.executionRunId != owner.runId) {
            val updated = plan.copy(executionRunId = owner.runId, revision = plan.revision + 1)
            val now = System.currentTimeMillis()
            write(
                owner.scope,
                if (goalMode) current.copy(plan = updated, updatedAt = now)
                else current.copy(checklist = updated, updatedAt = now),
            )
        }
        if (goalMode) {
            val goal = current.goal
            val trustedOwner = goal?.executionRunId in previousRunIds || goal?.executionRunId == owner.runId ||
                (goal?.executionRunId == null && (ownedBySuspendedParent || plan?.executionRunId == owner.runId))
            if (goal != null && goal.state in activeExecutionStates && trustedOwner) {
                val latest = executionSnapshot(owner.scope)
                write(owner.scope, latest.copy(goal = goal.copy(executionRunId = owner.runId), updatedAt = System.currentTimeMillis()))
                owner.activateGoal(goal.goalId, goal.revision)
            }
        }
        owner.refreshVisibility()
    }

    /** A stopped run never leaves its current step falsely looking live. Do not replay effects. */
    @Synchronized
    fun interrupt(owner: WorkflowRunPolicy, detail: String, budget: Boolean, input: Boolean) {
        val current = executionSnapshot(owner.scope)
        val now = System.currentTimeMillis()
        if (owner.mode == RunMode.GOAL) {
            val goal = current.goal ?: return
            if (!owner.ownsActiveGoal(goal.goalId) || goal.state !in activeExecutionStates) return
            val state = when {
                input -> GoalState.WAITING_USER
                budget -> GoalState.BUDGET_PAUSED
                else -> GoalState.PAUSED
            }
            val plan = current.plan?.takeIf(owner::owns)
            // A trusted outstanding user question may continue the same checkpoint; all other
            // interruptions turn an in-flight write into verification only.
            val updated = if (input) plan else plan?.let { interruptStep(it, detail) }
            write(owner.scope, current.copy(goal = goal.copy(state = state), plan = updated ?: current.plan, updatedAt = now))
        } else {
            val plan = current.checklist?.takeIf(owner::owns) ?: return
            // Even when interrupted by unanswered/cancelled user input, revert any RUNNING checklist step
            // so the plan never stays falsely locked in RUNNING on the next turn.
            val updated = interruptStep(
                plan,
                if (input) "等待用户确认已取消或超时，可调整计划或重新确认" else detail,
            )
            if (updated != plan) write(owner.scope, current.copy(checklist = updated, updatedAt = now))
        }
        owner.refreshVisibility()
    }

    /** Clears the persisted checklist or terminal goal for a scope cleanly. */
    @Synchronized
    fun clearChecklist(scopeId: String) {
        if (scopeId.isBlank()) return
        val current = executionSnapshot(scopeId)
        val clearGoal = current.goal?.state in terminalGoalStates
        if (current.checklist == null && !clearGoal) return
        write(
            scopeId,
            current.copy(
                checklist = null,
                goal = if (clearGoal) null else current.goal,
                plan = if (clearGoal) null else current.plan,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    @Synchronized
    fun deleteScope(scopeId: String) = states.deleteScope(scopeId)

    private fun interruptStep(plan: PlanDocument, detail: String): PlanDocument {
        val step = plan.steps.firstOrNull { plan.progress[it.id]?.state == PlanStepState.RUNNING } ?: return plan
        val progress = if (step.effectClass == EffectClass.READ) plan.progress - step.id else plan.progress +
            (step.id to WorkflowStepRecovery.blocked(plan.progress[step.id], step.effectClass,
                detail.take(600).ifBlank { "运行中断，请核对该步骤的结果" }))
        return plan.copy(revision = plan.revision + 1, progress = progress)
    }

    @Synchronized
    fun notepadManage(scopeId: String, arguments: JSONObject, actor: WorkflowActor = WorkflowActor.AGENT): JSONObject = runCatching {
        val action = arguments.optString("action", "read")
        val current = executionSnapshot(scopeId)
        when (action) {
            "read" -> notepadJson(current.notepadRevision).put("ok", true)
            "replace", "append" -> {
                if (actor != WorkflowActor.USER) {
                    check(current.goal?.state !in pausedGoalStates) { "GOAL_PAUSED_SIDE_EFFECT_DENIED" }
                    val expected = arguments.optLong("expected_revision", -1L)
                    require(expected >= 0) { "expected_revision 不能为空" }
                    require((current.notepadRevision?.revision ?: 0L) == expected) { "NOTEPAD_REVISION_CONFLICT" }
                }
                val value = arguments.optString("content", "")
                val content = if (action == "append") {
                    listOfNotNull(current.notepadRevision?.content?.takeIf(String::isNotBlank), value.takeIf(String::isNotBlank))
                        .joinToString("\n\n")
                } else {
                    value
                }
                val revision = WorkflowStateEngine.appendNotepadRevision(
                    current.notepadRevision,
                    content,
                    actor,
                    System.currentTimeMillis(),
                )
                write(scopeId, current.copy(notepadRevision = revision, updatedAt = revision.createdAt))
                notepadJson(revision).put("ok", true)
            }
            else -> error("UNKNOWN_NOTEPAD_ACTION")
        }
    }.getOrElse { failure -> failureJson(failure) }

    fun fingerprint(snapshot: WorkflowSnapshot): String = MessageDigest.getInstance("SHA-256")
        .digest(encode(snapshot).toString().toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun parseBudget(arguments: JSONObject): RunBudget {
        fun positive(name: String, default: Long): Long {
            if (!arguments.has(name)) return default
            val number = arguments.opt(name) as? Number ?: error("INVALID_GOAL_BUDGET")
            val value = number.toLong()
            require(value > 0 && number.toDouble() == value.toDouble()) { "INVALID_GOAL_BUDGET" }
            return value
        }
        fun integer(name: String, default: Int): Int = positive(name, default.toLong()).also {
            require(it <= Int.MAX_VALUE) { "INVALID_GOAL_BUDGET" }
        }.toInt()
        val rounds = integer("hard_rounds", 20)
        val tools = integer("hard_tool_calls", 300)
        val duration = positive("hard_duration_ms", 60 * 60_000L)
        return RunBudget(
            softRounds = integer("soft_rounds", minOf(10, rounds)), hardRounds = rounds,
            softToolCalls = integer("soft_tool_calls", minOf(100, tools)), hardToolCalls = tools,
            softDurationMs = positive("soft_duration_ms", minOf(15 * 60_000L, duration)), hardDurationMs = duration,
            costLimitMicros = if (arguments.has("cost_limit_micros")) positive("cost_limit_micros", 1) else null,
            costCurrency = arguments.optString("cost_currency", "USD").uppercase(java.util.Locale.ROOT),
        )
    }

    private fun write(scopeId: String, snapshot: WorkflowSnapshot, beforeReplace: () -> Unit = {}) {
        states.write(scopeId, encode(snapshot), beforeReplace)
    }

    private fun encode(snapshot: WorkflowSnapshot): JSONObject = JSONObject()
        .put("version", 1)
        .put("scope_id", snapshot.scopeId)
        .put("mode", snapshot.mode.name)
        .put("updated_at", snapshot.updatedAt)
        .put("goal", snapshot.goal?.let(::goalJson) ?: JSONObject.NULL)
        .put("plan", snapshot.plan?.let(::planJson) ?: JSONObject.NULL)
        .put("checklist", snapshot.checklist?.let(::planJson) ?: JSONObject.NULL)
        .put("owner_budget_goal_id", snapshot.ownerBudgetGoalId?.value ?: JSONObject.NULL)
        .put("notepad", snapshot.notepadRevision?.let(::notepadJson) ?: JSONObject.NULL)

    private fun decode(scopeId: String, root: JSONObject): WorkflowSnapshot = WorkflowSnapshot(
        scopeId = scopeId,
        mode = runCatching { WorkflowMode.valueOf(root.optString("mode")) }.getOrDefault(WorkflowMode.CHAT),
        goal = root.optJSONObject("goal")?.let(::parseGoal),
        plan = root.optJSONObject("plan")?.let(::parsePlan),
        notepadRevision = root.optJSONObject("notepad")?.let(::parseNotepad),
        updatedAt = root.optLong("updated_at"),
        checklist = root.optJSONObject("checklist")?.let(::parsePlan),
        ownerBudgetGoalId = (root.opt("owner_budget_goal_id") as? String)?.takeIf(String::isNotBlank)?.let(::GoalId),
    )

    private fun stateJson(snapshot: WorkflowSnapshot): JSONObject = JSONObject()
        .put("scope_id", snapshot.scopeId)
        .put("mode", snapshot.mode.name)
        .put("goal", snapshot.goal?.let(::goalJson) ?: JSONObject.NULL)
        .put("plan", snapshot.plan?.let(::planJson) ?: JSONObject.NULL)
        .put("notepad", notepadJson(snapshot.notepadRevision))
        .put("updated_at", snapshot.updatedAt)

    private fun parseTransition(value: String): GoalTransition = when (value) {
        "start_planning" -> GoalTransition.StartPlanning
        "start_running" -> GoalTransition.StartRunning
        "start_verification" -> GoalTransition.StartVerification
        "pause" -> GoalTransition.Pause
        "pause_for_budget" -> GoalTransition.PauseForBudget
        "wait_for_user" -> GoalTransition.WaitForUser
        "resume" -> GoalTransition.Resume
        "complete" -> GoalTransition.Complete
        "fail" -> GoalTransition.Fail
        "cancel" -> GoalTransition.Cancel
        else -> error("UNKNOWN_GOAL_TRANSITION")
    }

    private fun parseCompletionNote(arguments: JSONObject): GoalCompletionNote {
        val completion = arguments.optJSONObject("completion")
            ?: error("GOAL_COMPLETION_NOTE_REQUIRED")
        return GoalCompletionNote(
            coreCriteriaVerified = completion.optBoolean("core_criteria_verified", false),
            missingNoncriticalItems = completion.optJSONArray("missing_noncritical_items").stringList(),
            impact = completion.optString("impact").take(4_000),
            evidence = completion.optJSONArray("evidence").stringList(),
        )
    }

    private fun failureJson(failure: Throwable): JSONObject = JSONObject()
        .put("ok", false)
        .put("code", (failure.message ?: "WORKFLOW_ERROR").substringBefore(':'))
        .put("message", failure.message ?: failure.javaClass.simpleName)

    private fun JSONArray?.stringList(): List<String> = buildList {
        if (this@stringList == null) return@buildList
        for (index in 0 until length()) optString(index).trim().takeIf(String::isNotBlank)?.let(::add)
    }

    companion object {
        /** Starting or resuming needs a local confirmation; completion is a verified conclusion. */
        private val approvalTransitions = setOf(GoalTransition.StartRunning, GoalTransition.Resume)
        private val terminalGoalStates = setOf(GoalState.COMPLETED, GoalState.FAILED, GoalState.CANCELLED)
        private val pausedGoalStates = setOf(GoalState.PAUSED, GoalState.BUDGET_PAUSED)
        private val activeExecutionStates = setOf(GoalState.RUNNING, GoalState.VERIFYING)

        @Volatile private var instance: GoalPlanNotepadStore? = null

        fun get(context: Context): GoalPlanNotepadStore = synchronized(this) {
            val app = context.applicationContext
            instance?.takeIf { it.appContext === app } ?: GoalPlanNotepadStore(app).also { instance = it }
        }
    }
}
