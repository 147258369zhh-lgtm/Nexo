package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.workflow.WorkflowStoreEngine
import io.github.zhh_lgtm.nexo.run.RunAdmissionRegistry
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.SessionId

/** Holds the session's admission fence from the first version check through the atomic goal write. */
class RuntimeGoalEditor<R : RuntimeRunHandle<*>>(
    private val reserve: (String, String?) -> RunAdmissionRegistry.GoalEditReservation<R>,
    private val workflows: WorkflowStoreEngine,
    private val requireSettled: (SessionId, Collection<RunId>) -> Unit,
    private val cancel: (R) -> Unit,
    private val canCommit: () -> Boolean,
) {
    fun save(request: RuntimeGoalEditCommand.Request) {
        val sessionId = NexoRunMapper.canonicalSessionId(request.conversationId)
        fun requireLiveCommand() {
            check(canCommit() && request.remainingMs() > 0) { RuntimeGoalEditCommand.BUSY }
        }
        requireLiveCommand()
        reserve(sessionId.value, request.expectedRunId).use { reservation ->
            if (!workflows.ownerGoalEditHasChanges(request.conversationId, request.edit)) return
            requireLiveCommand()
            reservation.run?.let { run ->
                cancel(run)
                check(run.awaitFinished(request.remainingMs())) { RuntimeGoalEditCommand.BUSY }
            }
            requireLiveCommand()
            val drained = listOfNotNull(request.expectedRunId?.let(NexoRunMapper::canonicalRunId))
            requireSettled(sessionId, drained)
            requireLiveCommand()
            // Re-check id, revision and prior budget under the workflow store's write lock.
            workflows.editDrainedOwnerGoal(request.conversationId, request.edit, beforeReplace = ::requireLiveCommand)
        }
    }
}
