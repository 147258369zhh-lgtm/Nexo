package io.github.mangi.nexo.agent.permission

import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalRules
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

internal object AgentPermissionPolicy {
    @Volatile
    private var protectedPackagesProviderOverride: (() -> Set<String>)? = null

    fun modeFlow(): Flow<AgentPermissionMode> = SettingsDataStore.agentPermissionModeFlow()

    suspend fun mode(): AgentPermissionMode =
        runCatching { SettingsDataStore.agentPermissionMode() }.getOrDefault(AgentPermissionMode.SMART_APPROVAL)

    suspend fun setMode(mode: AgentPermissionMode) = SettingsDataStore.setAgentPermissionMode(mode)

    fun protectedPackagesFlow(): Flow<Set<String>> = SettingsDataStore.agentProtectedPackagesFlow()

    suspend fun protectedPackages(): Set<String> {
        protectedPackagesProviderOverride?.let { override ->
            return override().mapNotNull(::normalizePackageName).toSet()
        }
        return SettingsDataStore.agentProtectedPackages()
    }

    val protectedPackagesUnavailable = PolicyDecision.Deny(
        "PROTECTED_PACKAGES_UNAVAILABLE", "无法读取受保护应用设置，未执行操作",
    )

    suspend fun loadProtectedPackages(
        read: (suspend () -> Set<String>)? = null,
    ): Set<String>? = try {
        if (read == null) protectedPackages() else read()
    } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException ||
            failure is io.github.zhh_lgtm.nexo.run.RunStopSignal
        ) throw failure
        null
    }

    suspend fun setProtectedPackages(packages: Set<String>) {
        SettingsDataStore.setAgentProtectedPackages(packages.mapNotNull(::normalizePackageName).toSet())
    }

    internal fun setProtectedPackagesProviderForTests(provider: (() -> Set<String>)?) {
        protectedPackagesProviderOverride = provider
    }

    private fun normalizePackageName(raw: String): String? =
        raw.trim().lowercase().takeIf(String::isNotEmpty)

    suspend fun effectiveMode(
        controller: io.github.mangi.nexo.agent.runtime.AgentRunController? =
            io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.controller,
    ): AgentPermissionMode {
        val state = try {
            SettingsDataStore.agentPermissionState()
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            io.github.zhh_lgtm.nexo.approval.AgentPermissionState(
                AgentPermissionMode.MANUAL_APPROVAL,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
            )
        }
        return controller?.approvalPolicy?.effectiveMode(state) ?: state.mode
    }

    fun evaluate(request: PolicyRequest, mode: AgentPermissionMode): PolicyDecision =
        PolicyEngine.evaluate(request, mode)

    fun requiresManualApproval(
        mode: AgentPermissionMode,
        effect: EffectClass,
        toolName: String,
        arguments: JSONObject,
        protectedRootRequest: Boolean = false,
        protectedPackages: Set<String> = emptySet(),
        explicitUserIntentText: String = "",
        origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
    ): Boolean = ApprovalRules.requiresManualApproval(
        mode = mode,
        effect = effect,
        toolName = toolName,
        arguments = arguments,
        protectedRootRequest = protectedRootRequest,
        protectedPackages = protectedPackages,
        explicitUserIntentText = explicitUserIntentText,
        origin = origin,
    )

    fun requiresManualAppControl(
        mode: AgentPermissionMode,
        isWrite: Boolean,
        isConfirm: Boolean,
        capabilityId: String,
        arguments: JSONObject,
        protectedPackages: Set<String> = emptySet(),
        explicitUserIntentText: String = "",
        origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
    ): Boolean = ApprovalRules.requiresManualAppControl(
        mode = mode,
        isWrite = isWrite,
        isConfirm = isConfirm,
        capabilityId = capabilityId,
        arguments = arguments,
        protectedPackages = protectedPackages,
        explicitUserIntentText = explicitUserIntentText,
        origin = origin,
    )

    fun isFinancialRequest(
        toolName: String,
        arguments: JSONObject,
        protectedPackages: Set<String> = emptySet(),
    ): Boolean = ApprovalRules.isFinancialRequest(toolName, arguments, protectedPackages)

    fun isRootRequest(toolName: String, arguments: JSONObject): Boolean =
        ApprovalRules.isRootRequest(toolName, arguments)

    fun isSecurityBoundaryRequest(toolName: String): Boolean =
        ApprovalRules.isSecurityBoundaryRequest(toolName)
}
