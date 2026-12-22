package io.github.mangi.nexo.data.repository

import android.content.Context
import android.util.Log
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine
import io.github.mangi.nexo.agent.workflow.WorkflowToolReadOnlyPolicy
import io.github.zhh_lgtm.nexo.kernel.api.*
import org.json.JSONObject

/** Repair a missed workflow interrupt, including a crash after the ledger transaction committed. */
internal class InterruptedWorkflowRecovery(context: Context, private val ledger: NexoExecutionStore) {
    private val workflows = GoalPlanNotepadStore.get(context)

    fun reconcile(liveRoots: Set<RunId>) {
        // Group by conversation before touching files. An active or suspended successor can still
        // own the previous checkpoint, especially while resuming an approval or user question.
        val scopes = ledger.readableDatabase.query(
            """WITH RECURSIVE busy(run_id) AS (
                   SELECT run_id FROM execution_runs
                   WHERE state NOT IN ('SUCCEEDED','FAILED','CANCELLED','INTERRUPTED')
                   UNION SELECT l.parent_run_id FROM busy b JOIN execution_run_links l ON l.run_id=b.run_id
                   WHERE l.parent_run_id IS NOT NULL
               )
               SELECT l.session_id FROM execution_runs r
               JOIN execution_run_links l ON l.run_id=r.run_id
               WHERE r.state='INTERRUPTED' AND l.parent_run_id IS NULL AND l.session_id IS NOT NULL
               EXCEPT SELECT l.session_id FROM busy b JOIN execution_run_links l ON l.run_id=b.run_id""",
        ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
        for (scope in scopes) {
            try {
                synchronized(workflows) { reconcileScope(scope, liveRoots) }
            } catch (failure: Exception) {
                // An unreadable snapshot must be retained and must not block unrelated recovery.
                Log.w("WorkflowRecovery", "Skipped workflow recovery: ${failure.javaClass.simpleName}")
            }
        }
    }

    private fun reconcileScope(scope: String, liveRoots: Set<RunId>) {
        val snapshot = workflows.executionSnapshot(scope)
        val goal = snapshot.goal
        if (goal != null && goal.sessionId.value == scope &&
            goal.state in setOf(GoalState.RUNNING, GoalState.VERIFYING)
        ) {
            owner(scope, goal.executionRunId, RunMode.GOAL, liveRoots)?.let { policy ->
                policy.activateGoal(goal.goalId, goal.revision)
                workflows.interrupt(policy, "", budget = false, input = false)
            }
        }
        val plan = snapshot.checklist ?: return
        if (!plan.reviewOnly && plan.progress.values.any { it.state == PlanStepState.RUNNING }) {
            owner(scope, plan.executionRunId, RunMode.PLAN, liveRoots)?.let { policy ->
                workflows.interrupt(policy, "", budget = false, input = false)
            }
        }
    }

    private fun owner(scope: String, id: String?, mode: RunMode, liveRoots: Set<RunId>): WorkflowRunPolicyEngine? {
        if (id == null) return null
        val run = RunId(id)
        if (run in liveRoots) return null
        val saved = ledger.find(run) ?: return null
        val request = saved.admittedRequest
        if (saved.state != RunState.INTERRUPTED || request.parentRunId != null ||
            request.sessionId?.value != scope || request.source !in setOf(RunSource.CHAT, RunSource.GOAL) ||
            request.mode != mode && request.mode != RunMode.CHAT
        ) return null
        val resumable = ledger.readableDatabase.query(
            """SELECT 1 FROM execution_items WHERE run_id=? AND completed_at IS NULL
               AND kind IN ('USER_INPUT_REQUEST','APPROVAL') LIMIT 1""",
            arrayOf(id),
        ).use { it.moveToFirst() }
        if (resumable) return null
        return WorkflowRunPolicyEngine(
            mode, id, scope, reviewOnly = true,
            snapshot = { workflows.executionSnapshot(scope) }, readOnlyPolicy = NoTools,
        )
    }

    // Only the existing interruption path is permitted. No coordinator, tool or replay is attached.
    private object NoTools : WorkflowToolReadOnlyPolicy {
        override val workflowReadActions = emptySet<String>()
        override fun isVisibleInReadOnlyStage(
            toolId: String, descriptor: ToolDescriptor?, allowWorkflowTools: Boolean, allowSubagent: Boolean,
        ) = false

        override fun isProvenReadOnlyCall(
            toolId: String, arguments: JSONObject, descriptor: ToolDescriptor?, allowFixedTerminalRead: Boolean,
        ) = false
    }
}
