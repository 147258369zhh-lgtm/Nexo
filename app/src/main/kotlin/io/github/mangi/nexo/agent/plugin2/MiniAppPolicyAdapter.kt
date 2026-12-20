package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import org.json.JSONObject

internal object MiniAppPolicyAdapter : MiniAppHostPolicy by miniAppPolicy() {
    @Volatile
    internal var approvalPromptForTests: (
        suspend (
            pluginId: String,
            method: String,
            params: JSONObject,
            decision: PolicyDecision.AskUser,
        ) -> Boolean
    )? = null
}

private fun miniAppPolicy() = MiniAppPolicy(
    currentController = RuntimeInvocationScope::controller,
    effectiveMode = AgentPermissionPolicy::effectiveMode,
    sensitivityOf = { it.dataBoundary.sensitivity() },
    runIdOf = { it.executionIdentity?.runId?.value },
    protectedPackages = {
        AgentPermissionPolicy.loadProtectedPackages()
            ?: AgentPermissionPolicy.protectedPackagesUnavailable.let { throw Plugin2InvocationDenied(it.message, it.reasonCode) }
    },
    audit = { context, pluginId, method, kind, code, runId, target, redLine ->
        ApprovalLearningStore(context).auditUnifiedPolicy(
            origin = PolicyOrigin.PLUGIN_RUNTIME.wireValue,
            action = "plugin2:$pluginId:$method",
            decision = kind,
            reasonCode = code,
            runId = runId,
            actor = "plugin2:$pluginId",
            target = target,
            redLine = redLine,
        )
    },
    prompt = { context, controller, pluginId, method, params, decision, risk, effect ->
        val testPrompt = MiniAppPolicyAdapter.approvalPromptForTests
        if (testPrompt != null) {
            testPrompt(pluginId, method, params, decision)
        } else {
            NexoAppControlConfirmation.awaitApproval(
                info = NexoControlCapabilityInfo(
                    id = "plugin2:$pluginId:$method",
                    title = decision.title,
                    category = "plugin2",
                    summary = decision.reason,
                    danger = NexoControlDanger.CONFIRM,
                    parameters = params,
                    canRead = false,
                ),
                parameters = params,
                effect = effect,
                controller = controller,
                policyDecision = decision,
                redLine = decision.redLine,
                origin = PolicyOrigin.PLUGIN_RUNTIME,
                risk = risk,
                approvalContext = context,
            )
        }
    },
)
