package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.workflow.ApprovedGoalBudgetIncrease
import io.github.zhh_lgtm.nexo.application.api.ExecutionStore
import io.github.zhh_lgtm.nexo.application.api.RunEventListener
import io.github.zhh_lgtm.nexo.kernel.api.*

/** The host owns the private approval proofs and decides which live family receives a grant. */
class NexoExecutionRecorder(
    store: ExecutionStore,
    request: RunRequest,
    now: () -> Long = System::currentTimeMillis,
    listener: RunEventListener = RunEventListener {},
    onTerminal: () -> Unit = {},
    onBudgetRestricted: (RunId, String, RunBudget, GoalId) -> Unit = { _, _, _, _ -> },
    private val onBudgetIncreased: ((ApprovedGoalBudgetIncrease) -> Unit)? = null,
    private val onResourceBudgetExtended: ((ApprovedRunBudgetExtension) -> Unit)? = null,
    independentBudget: RunBudget? = null,
) : RunExecutionRecorder(store, request, now, listener, onTerminal, onBudgetRestricted, independentBudget) {
    @Synchronized fun bindController(controller: AgentRunController) {
        bindLifecycle(controller) { controller.workflowPolicy }
        controller.bindBudgetIncreaseOwner(onBudgetIncreased ?: ::increaseBudget)
        controller.bindResourceBudgetOwner(onResourceBudgetExtended ?: ::extendResourceBudget)
    }

    fun extendResourceBudget(approval: ApprovedRunBudgetExtension) = with(approval) {
        commitResourceExtension(targetRunId, before, after, approvalRunId, capabilityId)
    }

    fun increaseBudget(approval: ApprovedGoalBudgetIncrease) = with(approval) {
        commitGoalIncrease(goalId, before, after, approvalRunId, capabilityId)
    }
}
