package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.connector.ConnectorToolCatalog
import io.github.mangi.nexo.agent.plugin2.Plugin2ToolCatalog
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.fork.tasks.AgentAutomationTools
import org.json.JSONArray

/** Android/domain adapter for the model-owned tool schema ordering. */
internal object AgentToolCatalog {
    fun build(
        terminalTools: Boolean,
        browserTools: Boolean,
        deviceDirectTools: Boolean = true,
        deviceSensitiveReadTools: Boolean = false,
        deviceSensitiveActionTools: Boolean = false,
        skillGitHubDiscovery: Boolean = false,
        skillGitHubInstall: Boolean = false,
        memoryTools: Boolean = false,
        memoryWritable: Boolean = true,
        capabilities: AgentToolCapabilities = AgentToolCapabilities(rootAvailable = true),
        localWebSearch: Boolean = true,
        cloudTools: Boolean = true,
    ): JSONArray = ModelToolCatalogBuilder.build(
        flags = ModelToolCatalogFlags(
            terminalTools = terminalTools,
            browserTools = browserTools,
            deviceDirectTools = deviceDirectTools,
            deviceSensitiveReadTools = deviceSensitiveReadTools,
            deviceSensitiveActionTools = deviceSensitiveActionTools,
            skillGitHubDiscovery = skillGitHubDiscovery,
            skillGitHubInstall = skillGitHubInstall,
            memoryTools = memoryTools,
            memoryWritable = memoryWritable,
            localWebSearch = localWebSearch,
            cloudTools = cloudTools,
            wirelessAdbAvailable = capabilities.wirelessAdbAvailable,
        ),
        hooks = ModelToolCatalogHooks(
            device = AgentDeviceToolCatalog::appendTo,
            plugin = Plugin2ToolCatalog::appendTo,
            connector = ConnectorToolCatalog(AgentToolSchema::function)::appendTo,
            automation = { tools -> tools.put(AgentAutomationTools.schema()) },
            file = AgentFileToolCatalog::appendTo,
        ),
        project = capabilities::project,
    )
}
