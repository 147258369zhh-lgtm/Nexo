package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import org.json.JSONObject

/**
 * Unifies [MiniAppCapabilityBroker] capability checks under [PolicyEngine] (`origin = PLUGIN_RUNTIME`):
 * - Preserves forbidden host escape blocking (`root`/`shell`/`adb`/etc.) as [PolicyDecision.Deny].
 * - Preserves per-app [MiniAppPermissionStore] grant enforcement with `settingsRoute = "plugin2/<id>"`.
 * - Enforces all 4 Option B Hard Red Lines even in FULL_ACCESS mode.
 * - Unifies audit logging into `ApprovalAuditJournal`.
 */
internal object MiniAppPolicyAdapter {

    @Volatile
    internal var approvalPromptForTests: (
        suspend (
            pluginId: String,
            method: String,
            params: JSONObject,
            decision: PolicyDecision.AskUser,
        ) -> Boolean
    )? = null

    suspend fun checkAndEnforce(
        context: Context,
        pluginId: String,
        appName: String,
        method: String,
        capability: String?,
        params: JSONObject,
        permissionGranted: Boolean,
        permissionDeclared: Boolean,
        permissionMode: AgentPermissionMode? = null,
        trustTier: PluginTrustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
        runSessionGranted: Boolean = false,
        dataSensitivityOverride: DataSensitivity? = null,
    ): PolicyDecision {
        val controller = RuntimeInvocationScope.controller
        val mode = permissionMode ?: AgentPermissionPolicy.effectiveMode(controller)
        val baseSensitivity = controller?.dataBoundary?.sensitivity() ?: DataSensitivity.NORMAL
        val sensitivity = if (dataSensitivityOverride == DataSensitivity.PRIVATE_READ_ONLY ||
            baseSensitivity == DataSensitivity.PRIVATE_READ_ONLY
        ) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            DataSensitivity.NORMAL
        }
        val protectedPackages = AgentPermissionPolicy.loadProtectedPackages()
            ?: AgentPermissionPolicy.protectedPackagesUnavailable.let { throw Plugin2InvocationDenied(it.message, it.reasonCode) }
        val decision = MiniAppMethodPolicy.evaluate(
            pluginId = pluginId,
            appName = appName,
            method = method,
            capability = capability,
            params = params,
            permissionGranted = permissionGranted,
            permissionDeclared = permissionDeclared,
            permissionMode = mode,
            dataSensitivity = sensitivity,
            trustTier = trustTier,
            protectedPackages = protectedPackages,
            runSessionGranted = runSessionGranted,
        )
        val runId = controller?.executionIdentity?.runId?.value
        try {
            val (kind, code, redLine) = when (decision) {
                is PolicyDecision.Allow -> Triple("allow", decision.reasonCode, null)
                is PolicyDecision.AskUser -> Triple("ask_user", decision.reasonCode, decision.redLine)
                is PolicyDecision.Deny -> Triple("deny", decision.reasonCode, null)
            }
            ApprovalLearningStore(context).auditUnifiedPolicy(
                origin = PolicyOrigin.PLUGIN_RUNTIME.wireValue,
                action = "plugin2:$pluginId:$method",
                decision = kind,
                reasonCode = code,
                runId = runId,
                actor = "plugin2:$pluginId",
                target = capability ?: method,
                redLine = redLine,
            )
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException ||
                failure is io.github.zhh_lgtm.nexo.run.RunStopSignal
            ) throw failure
            android.util.Log.w("NexoPolicy", "Plugin policy audit failed (" + failure.javaClass.simpleName + ")")
        }
        // Enforce PolicyDecision.AskUser in BOTH SMART_APPROVAL and MANUAL_APPROVAL
        // (including non-red-line network.fetch / fs.write / fs.delete / storage.clear / workspace.writeText).
        // Dedicated single-call approval methods (network.getResource / tools.invoke) still prompt here
        // whenever a Hard Red Line triggers.
        if (decision is PolicyDecision.AskUser &&
            MiniAppMethodPolicy.needsHostPrompt(method, decision)
        ) {
            val risk = MiniAppMethodPolicy.classifyRisk(method)
            val effect = MiniAppMethodPolicy.effectFor(risk)
            val testPrompt = approvalPromptForTests
            val approved = if (testPrompt != null) {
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
            if (!approved) {
                if (decision.redLine != null) {
                    throw Plugin2InvocationDenied("用户拒绝了插件红线操作（${decision.redLine?.displayLabel}）", "PLUGIN2_RED_LINE_DENIED")
                }
                throw Plugin2InvocationDenied("用户拒绝了插件操作（$method）", "PLUGIN2_APPROVAL_DENIED")
            }
        }
        return decision
    }
}
