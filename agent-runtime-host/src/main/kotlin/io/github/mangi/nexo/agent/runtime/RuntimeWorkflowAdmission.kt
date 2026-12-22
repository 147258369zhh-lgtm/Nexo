package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.workflow.WorkflowCoordinator
import io.github.mangi.nexo.agent.workflow.WorkflowIntent
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine
import io.github.mangi.nexo.agent.workflow.WorkflowStoreEngine
import io.github.mangi.nexo.agent.workflow.goalRevisionKey
import io.github.mangi.nexo.data.repository.ExecutionLedger
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowStepRecovery

/** Validates conversation recovery against durable workflow state before attaching its policy. */
class RuntimeWorkflowAdmission(
    private val appContext: Context,
    private val workflow: () -> WorkflowStoreEngine,
    private val ledger: () -> ExecutionLedger,
    private val autoEscalation: () -> Boolean,
    private val policyFactory: PolicyFactory,
    private val recordTrace: (Context, String, Int, String, String, String, Int) -> Unit,
) {
    fun interface PolicyFactory {
        fun create(
            mode: RunMode,
            runId: String,
            scope: String,
            reviewOnly: Boolean,
            resumeAllowed: Boolean,
            allowAutoEscalation: Boolean,
            requirePlanReview: Boolean,
            snapshot: () -> WorkflowSnapshot,
        ): WorkflowRunPolicyEngine
    }

    class Binding internal constructor(
        val safeInputReplay: Boolean,
        val workflowPolicy: WorkflowRunPolicyEngine?,
        val simpleChatMode: Boolean,
        val workflowModeInstruction: String?,
    )

    suspend fun bind(
        request: AgentRuntimeWire.RunRequest,
        canonicalRun: RunRequest,
        runController: AgentRunController,
        uiPayload: AgentUiHandoffPayload?,
        meetingId: String?,
        recoveredInput: RecoveredRunInputStore.Prepared?,
    ): Binding {
        val conversationId = uiPayload?.conversationId?.takeIf { it.isNotBlank() }
        val safeInputReplay = canReplay(recoveredInput, canonicalRun, conversationId)
        val command = uiPayload?.workflowCommand
        val approvalResume = request.resumeFromApproval || !request.resumedFromRunId.isNullOrBlank()
        val explicitWorkflowResume = command != null || (WorkflowContinuationCheck.isExplicit(request.prompt) &&
            conversationId != null && WorkflowContinuationCheck.continuationMode(request.prompt,
                workflow().executionSnapshot(conversationId)) == canonicalRun.mode &&
            canonicalRun.mode in setOf(RunMode.PLAN, RunMode.GOAL))
        val workflowReviewOnly = recoveredInput?.workflowReviewOnly == true ||
            uiPayload?.reviewRequested == true || WorkflowIntent.reviewOnly(request.prompt)
        val workflowPolicy = conversationId?.takeIf { request.operation == AgentRuntimeWire.OP_CHAT || safeInputReplay }
            ?.let { scope ->
                val store = workflow()
                if (command != null && !approvalResume && !safeInputReplay &&
                    (canonicalRun.mode != command.mode || !command.matches(store.executionSnapshot(scope)))) {
                    throw AgentModelFailure("WORKFLOW_VERSION_CHANGED", false,
                        "任务已经更新，请确认当前版本后再继续。")
                }
                if (WorkflowContinuationCheck.requiresLedger(canonicalRun.mode, explicitWorkflowResume, workflowReviewOnly, recoveredInput != null || approvalResume) {
                        store.executionSnapshot(scope)
                    }) {
                    verifyLedger(store, scope, canonicalRun)
                }
                val autoEscalate = canonicalRun.mode == RunMode.CHAT && autoEscalation()
                policyFactory.create(
                    mode = canonicalRun.mode, runId = canonicalRun.runId.value, scope = scope,
                    reviewOnly = workflowReviewOnly,
                    resumeAllowed = recoveredInput != null || explicitWorkflowResume || approvalResume,
                    requirePlanReview = requiresPlanReview(
                        canonicalRun.mode, workflowReviewOnly, command != null,
                        safeInputReplay, approvalResume,
                    ),
                    allowAutoEscalation = autoEscalate,
                ) { store.executionSnapshot(scope) }.also { policy ->
                    if (policy.mode in setOf(RunMode.PLAN, RunMode.GOAL) && safeInputReplay) {
                        store.resumeChecklistInput(policy, NexoRunMapper.canonicalRunId(requireNotNull(recoveredInput).originalRunId).value)
                    } else if (policy.mode in setOf(RunMode.PLAN, RunMode.GOAL) && approvalResume) {
                        val previousRunIds = previousRunIds(request)
                        if (previousRunIds.isNotEmpty()) {
                            store.resumeApprovalCheckpoint(policy, previousRunIds)
                        }
                    }
                }
            }
        runController.workflowPolicy = workflowPolicy
        if (workflowPolicy != null && workflowPolicy.mode in setOf(RunMode.CHAT, RunMode.PLAN, RunMode.GOAL)) {
            WorkflowCoordinator(appContext, runController, workflowPolicy,
                request.prompt, request.config.supportsTools, recordTrace).prepare(command, safeInputReplay || approvalResume)
        }
        val simpleChatMode = canonicalRun.mode == RunMode.SIMPLE
        val workflowModeInstruction = buildWorkflowInstruction(simpleChatMode, uiPayload, meetingId, recoveredInput, safeInputReplay, workflowPolicy)
        return Binding(safeInputReplay, workflowPolicy, simpleChatMode, workflowModeInstruction)
    }

    private fun canReplay(
        recoveredInput: RecoveredRunInputStore.Prepared?,
        canonicalRun: RunRequest,
        conversationId: String?,
    ): Boolean {
        val exactWorkflowInput = recoveredInput?.takeIf { it.exact && it.uncertainTools.isEmpty() && it.workflowMode != null }
        if (exactWorkflowInput != null) check(exactWorkflowInput.workflowMode == canonicalRun.mode.name) {
            "WORKFLOW_MODE_CHANGED_DURING_INPUT_RECOVERY"
        }
        return exactWorkflowInput != null && if (canonicalRun.mode == RunMode.GOAL) {
            val scope = checkNotNull(conversationId) { "GOAL_SCOPE_MISMATCH" }
            val saved = workflow().executionSnapshot(scope)
            exactWorkflowInput.workflowGoalRevision?.let {
                check(it == goalRevisionKey(saved.goal)) { "GOAL_CHANGED_DURING_INPUT_RECOVERY" }
                true
            } ?: false
        } else true
    }

    private fun verifyLedger(store: WorkflowStoreEngine, scope: String, canonicalRun: RunRequest) {
        WorkflowContinuationCheck.verify {
            val state = store.executionSnapshot(scope)
            val plan = if (canonicalRun.mode == RunMode.GOAL) state.plan else state.checklist
            val receipts = WorkflowStepRecovery.requiredReceipts(plan)
            val ledger = ledger()
            val sessionId = NexoRunMapper.canonicalSessionId(scope)
            plan?.executionRunId?.let(NexoRunMapper::canonicalRunId)?.takeUnless { it == canonicalRun.runId }
                ?.let { ledger.closeSettledWorkflowOrphan(sessionId, it, canonicalRun.runId, System.currentTimeMillis()) }
            ledger.requireGoalEditSettled(sessionId, emptyList(), excludingRoot = canonicalRun.runId, requiredToolReceipts = receipts)
        }
    }

    internal fun previousRunIds(request: AgentRuntimeWire.RunRequest): Set<String> = buildSet {
        request.resumedFromRunId?.takeIf(String::isNotBlank)?.let {
            add(it)
            add(NexoRunMapper.canonicalRunId(it).value)
        }
        if (request.runId.contains("-resume-")) {
            val immediateParent = request.runId.substringBeforeLast("-resume-")
            if (immediateParent.isNotBlank()) {
                add(immediateParent)
                add(NexoRunMapper.canonicalRunId(immediateParent).value)
            }
        }
    }

    private fun buildWorkflowInstruction(
        simpleChatMode: Boolean,
        uiPayload: AgentUiHandoffPayload?,
        meetingId: String?,
        recoveredInput: RecoveredRunInputStore.Prepared?,
        safeInputReplay: Boolean,
        workflowPolicy: WorkflowRunPolicyEngine?,
    ): String? {
        if (simpleChatMode) return null
        if (recoveredInput != null && !safeInputReplay) return "旧记录无法可靠恢复，仅核对现有结果，不重做之前的操作。"
        return workflowPolicy?.instruction()
            ?: "缺少必要的用户决定时单独调用 request_user_input，普通回答不能作为权限审批。"
                .takeIf { uiPayload != null || meetingId != null }
    }
}

// Recovery transfers the checkpoint, never consent. Only grantPlan may restore a previously adopted plan.
internal fun requiresPlanReview(
    mode: RunMode,
    reviewOnly: Boolean,
    hasVersionedCommand: Boolean,
    safeInputReplay: Boolean,
    approvalResume: Boolean,
): Boolean = reviewOnly || (mode == RunMode.PLAN &&
    (!hasVersionedCommand || safeInputReplay || approvalResume))
