package io.github.mangi.nexo.agent.model

import org.json.JSONArray

/** Model-owned ordering and feature gates for the published tool schema. */
data class ModelToolCatalogFlags(
    val terminalTools: Boolean,
    val browserTools: Boolean,
    val deviceDirectTools: Boolean = true,
    val deviceSensitiveReadTools: Boolean = false,
    val deviceSensitiveActionTools: Boolean = false,
    val skillGitHubDiscovery: Boolean = false,
    val skillGitHubInstall: Boolean = false,
    val memoryTools: Boolean = false,
    val memoryWritable: Boolean = true,
    val localWebSearch: Boolean = true,
    val cloudTools: Boolean = true,
    val wirelessAdbAvailable: Boolean = false,
)

class ModelToolCatalogHooks(
    val device: (JSONArray, Boolean, Boolean, Boolean) -> Unit,
    val plugin: (JSONArray) -> Unit,
    val connector: (JSONArray) -> Unit,
    val automation: (JSONArray) -> Unit,
    val file: (JSONArray) -> Unit,
)

object ModelToolCatalogBuilder {
    fun build(
        flags: ModelToolCatalogFlags,
        hooks: ModelToolCatalogHooks,
        project: (JSONArray) -> JSONArray,
    ): JSONArray = project(JSONArray().also { tools ->
        AgentContextAppToolCatalog.appendTo(tools)
        AgentGestureToolCatalog.appendTo(tools)
        AgentTextSystemToolCatalog.appendTo(tools, includeWirelessTextInput = flags.wirelessAdbAvailable)
        hooks.device(tools, flags.deviceDirectTools, flags.deviceSensitiveReadTools, flags.deviceSensitiveActionTools)
        if (flags.browserTools) {
            AgentWebToolCatalog.appendTo(tools, includeSearch = flags.localWebSearch)
            AgentBrowserToolCatalog.appendTo(tools)
        }
        AgentSkillToolCatalog.appendTo(
            tools,
            githubDiscovery = flags.skillGitHubDiscovery,
            githubInstall = flags.skillGitHubInstall,
            runtimePreparation = flags.terminalTools,
        )
        if (flags.memoryTools) AgentMemoryToolCatalog.appendTo(tools, writable = flags.memoryWritable)
        AgentVoiceToolCatalog.appendTo(tools)
        if (flags.cloudTools) AgentCloudToolCatalog.appendTo(tools)
        AgentLearningToolCatalog.appendTo(tools)
        AgentScheduleToolCatalog.appendTo(tools)
        AgentWorkflowToolCatalog.appendTo(tools)
        NexoAppControlToolCatalog.appendTo(tools)
        hooks.plugin(tools)
        hooks.connector(tools)
        hooks.automation(tools)
        if (flags.terminalTools) {
            AgentFileVisionToolCatalog.appendTo(tools)
            AgentTerminalToolCatalog.appendTo(tools)
            hooks.file(tools)
            AgentProjectToolCatalog.appendTo(tools)
        }
    })
}
