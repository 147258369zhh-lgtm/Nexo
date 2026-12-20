package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.data.model.ModelPool

import io.github.mangi.nexo.agent.control.AppControlApprovalQueue
import io.github.zhh_lgtm.nexo.application.api.ReplayVerdict
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.application.diagnostics.RequestAttemptLog
import org.json.JSONObject

/** Binds the shared run lifecycle to this host's approval UI, workflow owner and cloud identity. */
class AgentRunController(
    internal val approvals: AppControlApprovalQueue,
    private val resolveEffect: (String, JSONObject) -> EffectClass,
    internal val replayVerdict: (String) -> ReplayVerdict,
    private val instructionParent: AgentRunController? = null,
) :
    RunLifecycle(instructionParent), ModelBudgetRenewal, AgentLoopHost,
    io.github.mangi.nexo.agent.cloud.CloudCallControl {
    @Volatile var modelPool: ModelPool = if (instructionParent != null) ModelPool.SUBAGENT else ModelPool.BACKGROUND
    @Volatile var onModelAttempt: ((io.github.mangi.nexo.agent.model.ModelConfig) -> Unit)? = null
    @Volatile var preferredAlternates: List<io.github.mangi.nexo.agent.model.ModelConfig> = emptyList()
    override val cloudScopeKey: String get() = conversationId ?: executionTargetId ?: "local"
    override val cloudRunId: String? get() = executionIdentity?.runId?.value
    override val cloudProjectId: String? get() = executionIdentity?.projectId

    @Volatile var approvalPolicy: io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot? = null
        private set
    @Volatile var delegatedToolAllowed: ((String) -> Boolean)? = null
    fun allowsCliTool(name: String): Boolean =
        !isOnDeviceOnly && credentialsActive && approvalPolicy?.toolPolicy?.isAllowed(name) != false &&
            delegatedToolAllowed?.invoke(name) != false && instructionParent?.allowsCliTool(name) != false

    val cliPolicy: io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot? get() = approvalPolicy ?: instructionParent?.approvalPolicy

    val isLocalFullAccess: Boolean
        get() = !isRemoteA2AInbound &&
            (approvalPolicy?.currentMode == io.github.zhh_lgtm.nexo.approval.AgentPermissionMode.FULL_ACCESS ||
                (approvalPolicy == null && instructionParent?.isLocalFullAccess == true))
    @Volatile var approvalReviewer: ((org.json.JSONObject) -> io.github.zhh_lgtm.nexo.approval.ApprovalReview)? = null
        private set
    @Volatile var approvalSession: io.github.mangi.nexo.agent.approval.RunApprovalSession? = null
        private set

    @Synchronized fun bindApprovalPolicy(policy: io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot,
        reviewer: ((org.json.JSONObject) -> io.github.zhh_lgtm.nexo.approval.ApprovalReview)? = null,
        session: io.github.mangi.nexo.agent.approval.RunApprovalSession? = null) {
        check(approvalPolicy == null || approvalPolicy === policy) { "RUN_APPROVAL_POLICY_ALREADY_BOUND" }
        approvalPolicy = policy
        if (reviewer != null) approvalReviewer = reviewer
        if (session != null) approvalSession = session
    }

    override fun recordModelAttempt(line: String) {
        AgentAppContext.resolve()?.let { RequestAttemptLog.append(it, line) }
    }

    override fun toolEffect(name: String, arguments: JSONObject) =
        resolveEffect(name, arguments)

    override suspend fun withToolInvocation(
        invocation: ToolInvocation,
        execute: suspend () -> AgentToolProtocol.ToolResult,
    ) = RuntimeInvocationScope.withToolInvocationSuspend(invocation, execute)

    @Volatile override var workflowPolicy: io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine? = null

    @Volatile private var budgetIncreaseOwner: ((io.github.mangi.nexo.agent.workflow.ApprovedGoalBudgetIncrease) -> Unit)? = null
    @Volatile private var resourceBudgetOwner: ((ApprovedRunBudgetExtension) -> Unit)? = null

    override fun requestRenewal(
        target: io.github.zhh_lgtm.nexo.kernel.api.RunRequest,
        reason: String,
        totals: io.github.zhh_lgtm.nexo.application.api.ModelBudgetTotals,
        reservationMicros: Long?,
    ): Boolean = RunBudgetConfirmation.awaitModel(
        this, target.budget, reason, totals.requests, totals.knownCostMicros, reservationMicros, target.runId,
    )

    @Synchronized internal fun bindResourceBudgetOwner(owner: (ApprovedRunBudgetExtension) -> Unit) {
        check(resourceBudgetOwner == null); resourceBudgetOwner = owner
    }
    internal fun extendResourceBudget(approval: ApprovedRunBudgetExtension) {
        throwIfStopped()
        checkNotNull(resourceBudgetOwner) { "BUDGET_EXTENSION_OWNER_UNAVAILABLE" }(approval)
    }

    @Synchronized internal fun bindBudgetIncreaseOwner(owner: (io.github.mangi.nexo.agent.workflow.ApprovedGoalBudgetIncrease) -> Unit) {
        check(budgetIncreaseOwner == null); budgetIncreaseOwner = owner
    }
    fun increaseApprovedBudget(approval: io.github.mangi.nexo.agent.workflow.ApprovedGoalBudgetIncrease) {
        throwIfStopped()
        checkNotNull(budgetIncreaseOwner) { "BUDGET_INCREASE_OWNER_UNAVAILABLE" }(approval)
    }
}
