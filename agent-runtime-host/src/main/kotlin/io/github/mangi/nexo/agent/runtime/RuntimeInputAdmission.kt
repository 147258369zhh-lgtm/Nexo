package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.approval.AgentPermissionState
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.util.concurrent.atomic.AtomicReference

/** Links request provenance and claims any recovered input before binding execution permissions. */
class RuntimeInputAdmission(
    private val appContext: Context,
    private val inputs: () -> RecoveredRunInputStore,
    private val approvals: () -> ApprovalLearningStore,
    private val linkRun: (String, Set<String>, String) -> Unit,
    private val boundary: () -> AgentToolPolicy,
    private val permissions: suspend () -> AgentPermissionState,
) {
    class Binding internal constructor(
        val recoveredInput: RecoveredRunInputStore.Prepared?,
        val approvalStore: ApprovalLearningStore,
        val approvalPolicy: RunPolicySnapshot,
        val approvalSession: RunApprovalSession,
        val currentModel: AtomicReference<ModelConfig>,
    )

    suspend fun bind(
        request: AgentRuntimeWire.RunRequest,
        canonicalRun: RunRequest,
        runController: AgentRunController,
        chatHandoff: AgentUiHandoffPayload?,
    ): Binding {
        val recoveredInput = recover(request, canonicalRun, runController, chatHandoff)
        val approvalStore = approvals()
        val approvalPolicy = approvalStore.activatePolicy(
            runId = canonicalRun.runId.value,
            requested = request.toolPolicy,
            boundary = boundary(),
            permissions = permissions(),
            recoveredRunId = recoveredInput?.originalRunId,
            resumed = request.resumedFromRunId != null,
        )

        val approvalSession = RunApprovalSession(
            approvals(),
            recoveredInput?.messages?.lastOrNull { it.role == "user" }?.content ?: request.prompt,
            canonicalRun.projectId ?: "conversation:${AgentConversationIdentity.fromHandoff(request.handoff, request.runId)}",
        )
        val currentModel = AtomicReference(request.config)
        runController.bindApprovalPolicy(approvalPolicy, session = approvalSession)
        return Binding(recoveredInput, approvalStore, approvalPolicy, approvalSession, currentModel)
    }

    internal fun recover(
        request: AgentRuntimeWire.RunRequest,
        canonicalRun: RunRequest,
        runController: AgentRunController,
        chatHandoff: AgentUiHandoffPayload?,
    ): RecoveredRunInputStore.Prepared? {
        val currentRequestIds = chatHandoff?.promptSourcePluginRequestIds.orEmpty()
        linkRun(canonicalRun.runId.value, currentRequestIds, "prompt")
        linkRun(
            canonicalRun.runId.value,
            request.history.flatMapTo(linkedSetOf()) { it.sourcePluginRequestIds } - currentRequestIds, "history",
        )
        var recoveredInput: RecoveredRunInputStore.Prepared? = null
        if (request.operation == AgentRuntimeWire.OP_RESUME_INPUT) {
            recoveredInput = inputs().use { it.claimExecution(appContext, request.prompt, request.runId) }
            runController.dataBoundary.recordTranscript(recoveredInput.messages)
            runController.recordSourcePlugins(recoveredInput.messages.flatMapTo(linkedSetOf()) { it.sourcePluginIds })
            linkRun(
                canonicalRun.runId.value,
                recoveredInput.messages.flatMapTo(linkedSetOf()) { it.sourcePluginRequestIds }, "recovered_input",
            )
            if (recoveredInput.onDeviceOnly) runController.requireOnDeviceProcessing()
            recoveredInput.takeIf { it.exact }?.let { recovery ->
                require(recovery.providerId == request.config.providerId && recovery.model == request.config.model) {
                    "原工具结果恢复需要原模型绑定；当前模型已变化，本轮未启动模型请求或重放工具"
                }
            }
        }
        if (runController.isOnDeviceOnly) inputs().use {
            it.requireLocalProcessing(canonicalRun.runId.value)
        }
        return recoveredInput
    }
}
