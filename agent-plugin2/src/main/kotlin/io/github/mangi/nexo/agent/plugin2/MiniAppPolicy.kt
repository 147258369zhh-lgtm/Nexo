package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

/** Keep one invocation owner across permission reads, audit and the approval wait. */
class MiniAppPolicy<C : Any>(
    private val currentController: () -> C?,
    private val effectiveMode: suspend (C?) -> AgentPermissionMode,
    private val sensitivityOf: (C) -> DataSensitivity?,
    private val runIdOf: (C) -> String?,
    private val protectedPackages: suspend () -> Set<String>,
    private val audit: Audit,
    private val prompt: Prompt<C>,
) : MiniAppHostPolicy {
    fun interface Audit {
        fun record(
            context: Context, pluginId: String, method: String, kind: String, reason: String,
            runId: String?, target: String, redLine: HardRedLine?,
        )
    }

    fun interface Prompt<C> {
        suspend fun confirm(
            context: Context, controller: C?, pluginId: String, method: String, params: JSONObject,
            decision: PolicyDecision.AskUser, risk: PolicyRisk, effect: EffectClass,
        ): Boolean
    }

    override suspend fun checkAndEnforce(
        context: Context,
        pluginId: String,
        appName: String,
        method: String,
        capability: String?,
        params: JSONObject,
        permissionGranted: Boolean,
        permissionDeclared: Boolean,
        permissionMode: AgentPermissionMode?,
        trustTier: PluginTrustTier,
        runSessionGranted: Boolean,
        dataSensitivityOverride: DataSensitivity?,
    ): PolicyDecision {
        val controller = currentController()
        val mode = permissionMode ?: effectiveMode(controller)
        val baseSensitivity = controller?.let(sensitivityOf) ?: DataSensitivity.NORMAL
        val sensitivity = if (dataSensitivityOverride == DataSensitivity.PRIVATE_READ_ONLY ||
            baseSensitivity == DataSensitivity.PRIVATE_READ_ONLY
        ) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            DataSensitivity.NORMAL
        }
        val protectedPackages = protectedPackages()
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
        val runId = controller?.let(runIdOf)
        try {
            val (kind, code, redLine) = when (decision) {
                is PolicyDecision.Allow -> Triple("allow", decision.reasonCode, null)
                is PolicyDecision.AskUser -> Triple("ask_user", decision.reasonCode, decision.redLine)
                is PolicyDecision.Deny -> Triple("deny", decision.reasonCode, null)
            }
            audit.record(context, pluginId, method, kind, code, runId, capability ?: method, redLine)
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
            val approved = prompt.confirm(context, controller, pluginId, method, params, decision, risk, effect)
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
