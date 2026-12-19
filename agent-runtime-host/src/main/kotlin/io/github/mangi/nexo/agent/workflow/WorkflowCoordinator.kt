package io.github.mangi.nexo.agent.workflow

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.runtime.WorkflowCommand
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONObject

/** Host adapter binding [WorkflowCoordinatorCore] to [AgentRunController], [WorkflowToolExecutor], and the runtime trace sink. */
class WorkflowCoordinator(
    context: Context,
    controller: AgentRunController,
    policy: WorkflowRunPolicyEngine,
    request: String,
    toolsSupported: Boolean,
    recordTrace: (Context, String, Int, String, String, String, Int) -> Unit,
) : WorkflowCoordinatorCore(
    store = GoalPlanNotepadStore.get(context),
    policy = policy,
    request = request,
    toolsSupported = toolsSupported,
    host = object : WorkflowCoordinatorHost {
        override fun verifyPolicyAttached(policy: WorkflowRunPolicyEngine) {
            check(controller.workflowPolicy === policy)
        }

        override fun throwIfStopped() = controller.throwIfStopped()

        override fun isCancellationThrowable(error: Throwable): Boolean = error is AgentRunCancelledException

        override suspend fun coordinateTool(
            scope: String,
            tool: String,
            args: JSONObject,
            proposal: ReviewedProposal?,
        ): JSONObject = RuntimeInvocationScope.withControllerSuspend(controller) {
            WorkflowToolExecutor.coordinate(context, scope, tool, args, proposal)
        }

        override fun trace(runId: String, round: Int, event: String, tool: String, code: String, count: Int) {
            recordTrace(context, runId, round, event, tool, code, count)
        }
    },
) {
    suspend fun prepare(command: WorkflowCommand?, recovery: Boolean) {
        val matcher = command?.let { cmd ->
            object : WorkflowCommandMatcher {
                override val mode: RunMode = cmd.mode
                override fun matches(snapshot: WorkflowSnapshot): Boolean = cmd.matches(snapshot)
            }
        }
        prepareCore(matcher, recovery)
    }
}
