package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.permission.RuntimePermissionPolicy
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import org.json.JSONObject

class RuntimeControlAuthorization(
    private val permissions: RuntimePermissionPolicy,
    private val approvals: AppControlApprovalQueue,
) : ControlAuthorization {
    override fun hasActiveController(): Boolean = RuntimeInvocationScope.controller != null

    override suspend fun effectiveMode(): AgentPermissionMode = permissions.effectiveMode()

    override suspend fun authorizeAppControl(
        context: Context,
        info: NexoControlCapabilityInfo,
        parameters: JSONObject,
        permissionMode: AgentPermissionMode,
        settingsOrigin: SettingsControlOrigin?,
        isUndo: Boolean,
    ): Boolean {
        val controller = RuntimeInvocationScope.controller
        val runId = controller?.executionIdentity?.runId?.value ?: controller?.approvalPolicy?.runId.orEmpty()
        val dataSensitivity = controller?.dataBoundary?.sensitivity() ?: DataSensitivity.NORMAL
        val explicitIntent = controller?.approvalSession?.task.orEmpty()
        val protectedPackages = permissions.loadProtectedPackages()
            ?: permissions.protectedPackagesUnavailable.let { throw NexoControlException(it.reasonCode, it.message) }
        val decision = NexoControlPolicy.evaluateAppControl(
            info = info,
            parameters = parameters,
            permissionMode = permissionMode,
            settingsOrigin = settingsOrigin,
            hasActiveAgentController = controller != null,
            dataSensitivity = dataSensitivity,
            explicitUserIntentText = explicitIntent,
            runSessionGranted = controller?.approvalSession?.isGrantedForThisRun(runId, info.id) == true,
            protectedPackages = protectedPackages,
        )
        audit(context, if (settingsOrigin?.actor == SettingsActorKind.REMOTE_AGENT) PolicyOrigin.A2A_REMOTE else PolicyOrigin.LOCAL_USER, info.id, decision, runId)
        return when (decision) {
            is PolicyDecision.Allow -> true
            is PolicyDecision.Deny -> throw NexoControlException(decision.reasonCode, decision.message)
            is PolicyDecision.AskUser -> {
                val payload = JSONObject(parameters.toString()).put("approval_mode", permissionMode.wireValue)
                val approved = approvals.awaitApproval(
                    info = info,
                    parameters = payload,
                    effect = when (info.danger) {
                        NexoControlDanger.SAFE -> EffectClass.READ
                        NexoControlDanger.WRITE -> EffectClass.REVERSIBLE_WRITE
                        NexoControlDanger.CONFIRM -> EffectClass.HIGH_RISK
                    },
                    controller = controller,
                    policyDecision = decision,
                    redLine = decision.redLine,
                    origin = if (settingsOrigin?.actor == SettingsActorKind.REMOTE_AGENT) PolicyOrigin.A2A_REMOTE else PolicyOrigin.LOCAL_USER,
                    risk = when (info.danger) {
                        NexoControlDanger.SAFE -> PolicyRisk.READ_ONLY
                        NexoControlDanger.WRITE -> PolicyRisk.STANDARD_WRITE
                        NexoControlDanger.CONFIRM -> PolicyRisk.HIGH_RISK_IRREVERSIBLE
                    },
                    approvalContext = context,
                )
                if (!approved) {
                    throw NexoControlException(
                        "USER_CANCELLED",
                        if (isUndo) "用户已取消撤销" else "用户已取消操作，未修改任何数据",
                    )
                }
                true
            }
        }
    }

    suspend fun authorizeConnector(
        context: Context,
        protocol: String,
        capabilityId: String,
        rawArguments: JSONObject,
        permissionMode: AgentPermissionMode,
    ): Boolean {
        val controller = RuntimeInvocationScope.controller
        val runId = controller?.executionIdentity?.runId?.value ?: controller?.approvalPolicy?.runId.orEmpty()
        val origin = if (controller?.isRemoteA2AInbound == true) PolicyOrigin.A2A_REMOTE else PolicyOrigin.LOCAL_USER
        val dataSensitivity = controller?.dataBoundary?.sensitivity() ?: DataSensitivity.NORMAL
        val explicitIntent = controller?.approvalSession?.task.orEmpty()
        val protectedPackages = permissions.loadProtectedPackages()
            ?: permissions.protectedPackagesUnavailable.let { throw NexoControlException(it.reasonCode, it.message) }
        val decision = NexoControlPolicy.evaluateConnector(
            protocol = protocol,
            capabilityId = capabilityId,
            rawArguments = rawArguments,
            permissionMode = permissionMode,
            origin = origin,
            dataSensitivity = dataSensitivity,
            explicitUserIntentText = explicitIntent,
            runSessionGranted = controller?.approvalSession?.isGrantedForThisRun(runId, "connector_call:$protocol") == true,
            protectedPackages = protectedPackages,
        )
        audit(context, origin, "connector_call:$protocol:$capabilityId", decision, runId)
        return when (decision) {
            is PolicyDecision.Allow -> true
            is PolicyDecision.Deny -> throw NexoControlException(decision.reasonCode, decision.message)
            is PolicyDecision.AskUser -> {
                approvals.awaitApproval(
                    info = NexoControlCapabilityInfo(
                        id = "connector_call:$protocol",
                        title = decision.title.ifBlank { "执行外部连接操作" },
                        category = "connections",
                        summary = "将通过 $protocol 执行 $capabilityId；请确认目标与参数。",
                        danger = NexoControlDanger.CONFIRM,
                        parameters = rawArguments,
                        canRead = false,
                    ),
                    parameters = rawArguments,
                    effect = if (NexoControlPolicy.isExternalConnector(protocol)) EffectClass.EXTERNAL_SIDE_EFFECT else EffectClass.HIGH_RISK,
                    controller = controller,
                    policyDecision = decision,
                    redLine = decision.redLine,
                    origin = origin,
                    risk = if (NexoControlPolicy.isExternalConnector(protocol)) PolicyRisk.EXTERNAL_EGRESS else PolicyRisk.HIGH_RISK_IRREVERSIBLE,
                    approvalContext = context,
                )
            }
        }
    }

    private fun audit(
        context: Context,
        origin: PolicyOrigin,
        action: String,
        decision: PolicyDecision,
        runId: String,
    ) {
        val (decisionKind, reasonCode, redLine) = when (decision) {
            is PolicyDecision.Allow -> Triple("allow", decision.reasonCode, null)
            is PolicyDecision.AskUser -> Triple("ask_user", decision.reasonCode, decision.redLine)
            is PolicyDecision.Deny -> Triple("deny", decision.reasonCode, null)
        }
        runCatching {
            ApprovalLearningStore(context).auditUnifiedPolicy(
                origin = origin.wireValue,
                action = action,
                decision = decisionKind,
                reasonCode = reasonCode,
                runId = runId.takeIf(String::isNotBlank),
                target = action,
                redLine = redLine,
            )
        }
    }
}
