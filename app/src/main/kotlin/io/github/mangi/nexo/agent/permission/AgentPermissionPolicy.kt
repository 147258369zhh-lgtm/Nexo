package io.github.mangi.nexo.agent.permission

import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.datastore.SettingsDataStore

@Volatile
private var protectedPackagesProviderOverride: (() -> Set<String>)? = null

internal val AgentPermissionPolicy = RuntimePermissionPolicy(
    modeFlowProvider = { SettingsDataStore.agentPermissionModeFlow() },
    modeProvider = { SettingsDataStore.agentPermissionMode() },
    setModeProvider = { SettingsDataStore.setAgentPermissionMode(it) },
    protectedPackagesFlowProvider = { SettingsDataStore.agentProtectedPackagesFlow() },
    protectedPackagesProvider = {
        protectedPackagesProviderOverride?.invoke() ?: SettingsDataStore.agentProtectedPackages()
    },
    setProtectedPackagesProvider = { SettingsDataStore.setAgentProtectedPackages(it) },
    permissionStateProvider = { SettingsDataStore.agentPermissionState() },
    controllerProvider = RuntimeInvocationScope::controller,
)

internal fun setProtectedPackagesProviderForTests(provider: (() -> Set<String>)?) {
    protectedPackagesProviderOverride = provider?.let { read ->
        { read().mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet() }
    }
}
