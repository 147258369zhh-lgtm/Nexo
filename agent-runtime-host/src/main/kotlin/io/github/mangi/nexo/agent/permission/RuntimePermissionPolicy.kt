package io.github.mangi.nexo.agent.permission

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.AgentPermissionState
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/** Runtime-owned permission policy. Storage and application wiring are injected by the host. */
class RuntimePermissionPolicy(
    private val modeFlowProvider: () -> Flow<AgentPermissionMode>,
    private val modeProvider: suspend () -> AgentPermissionMode,
    private val setModeProvider: suspend (AgentPermissionMode) -> Unit,
    private val protectedPackagesFlowProvider: () -> Flow<Set<String>>,
    private val protectedPackagesProvider: suspend () -> Set<String>,
    private val setProtectedPackagesProvider: suspend (Set<String>) -> Unit,
    private val permissionStateProvider: suspend () -> AgentPermissionState,
    private val controllerProvider: () -> AgentRunController?,
) {
    fun modeFlow(): Flow<AgentPermissionMode> = modeFlowProvider()

    suspend fun mode(): AgentPermissionMode =
        runCatching { modeProvider() }.getOrDefault(AgentPermissionMode.SMART_APPROVAL)

    suspend fun setMode(mode: AgentPermissionMode) = setModeProvider(mode)

    fun protectedPackagesFlow(): Flow<Set<String>> = protectedPackagesFlowProvider()

    suspend fun protectedPackages(): Set<String> = protectedPackagesProvider()

    val protectedPackagesUnavailable = PolicyDecision.Deny(
        "PROTECTED_PACKAGES_UNAVAILABLE", "无法读取受保护应用设置，未执行操作",
    )

    suspend fun loadProtectedPackages(
        read: (suspend () -> Set<String>)? = null,
    ): Set<String>? = try {
        if (read == null) protectedPackages() else read()
    } catch (failure: Exception) {
        if (failure is CancellationException || failure is InterruptedException || failure is RunStopSignal) throw failure
        null
    }

    suspend fun setProtectedPackages(packages: Set<String>) {
        setProtectedPackagesProvider(packages.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet())
    }

    suspend fun effectiveMode(controller: AgentRunController? = controllerProvider()): AgentPermissionMode {
        val state = try {
            permissionStateProvider()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            AgentPermissionState(
                AgentPermissionMode.MANUAL_APPROVAL,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
            )
        }
        return controller?.approvalPolicy?.effectiveMode(state) ?: state.mode
    }
}
