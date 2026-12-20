package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.device.toolCapabilities
import io.github.mangi.nexo.agent.model.AgentToolCatalog
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray

internal fun NexoRunHosts(
    native: CapabilityDirectory,
    bindings: List<RunHostBinding>,
    localHosts: List<RunLocalHostBinding> = emptyList(),
    captureResult: (AgentToolProtocol.ToolCall, AgentToolProtocol.ToolResult) -> AgentToolProtocol.ToolResult = { _, result -> result },
    beforeDispatch: suspend (AgentToolProtocol.ToolCall) -> AgentToolProtocol.ToolResult? = { null },
): NexoRunHosts = NexoRunHosts(
    native = native,
    bindings = bindings,
    localHosts = localHosts,
    currentController = RuntimeInvocationScope::controller,
    withRecipientCheck = RuntimeInvocationScope::withEgressRecipientCheckSuspend,
    captureResult = captureResult,
    beforeDispatch = beforeDispatch,
)

internal val NexoToolDescriptors = NativeToolDescriptors(
    catalog = ::nativeToolCatalog,
    requirementFor = { AgentToolRequirements.find(it) },
    isControlReadOnly = { NexoAppControlRegistry.isSafeReadOnly(it) },
)

private fun nativeToolCatalog(): JSONArray {
    val allCapabilities = AgentToolCapabilities(
        rootAvailable = true,
        lsposedAvailable = true,
        accessibilityAvailable = true,
        accessibilityRecoveryAvailable = true,
        wirelessAdbAvailable = true,
        notificationsAllowed = true,
        usageAllowed = true,
        locationAllowed = true,
        colorOs = true,
        calendarReadable = true,
        calendarWritable = true,
        flashlightAvailable = true,
        hotspotAvailable = true,
        nfcAvailable = true,
        nightLightAvailable = true,
    )
    return AgentToolCatalog.build(
        terminalTools = true,
        browserTools = true,
        deviceDirectTools = true,
        deviceSensitiveReadTools = true,
        deviceSensitiveActionTools = true,
        skillGitHubDiscovery = true,
        skillGitHubInstall = true,
        memoryTools = true,
        capabilities = allCapabilities,
        localWebSearch = true,
        cloudTools = true,
    )
}

private val directoryLock = Any()
private var cachedDirectory: Pair<Context, NexoCapabilityDirectory>? = null

internal fun appCapabilityDirectory(context: Context): NexoCapabilityDirectory = synchronized(directoryLock) {
    val app = context.applicationContext
    cachedDirectory?.takeIf { it.first === app }?.second ?: NexoCapabilityDirectory(
        tools = NexoToolDescriptors,
        custodian = { appSecretCustodian(app) },
        registrations = { appCapabilityBus(app, it).registrations() },
        captureAvailability = { toolCapabilities.capture(app)::unavailableCode },
        cloud = cloudCapabilityCache(app),
    ).also { cachedDirectory = app to it }
}

internal fun cloudCapabilityCache(context: Context) = CloudCapabilityCache(
    currentGeneration = { CloudToolsSettingsRepository.cacheGeneration() },
    providers = { ProviderRepository.cachedProviders() },
    load = { runBlocking(Dispatchers.IO) { CloudToolsSettingsRepository.resolveRuntimeConfig(context) } },
)
