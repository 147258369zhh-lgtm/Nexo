package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentDeviceToolCatalog
import io.github.mangi.nexo.agent.model.AgentFileToolCatalog
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentProjectToolCatalog
import io.github.mangi.nexo.agent.model.AgentTerminalToolCatalog
import io.github.mangi.nexo.agent.subagent.AgentSubagentToolCatalog
import org.json.JSONArray

/** Preserve the initial request ceiling and honor a subsequent switch-off before dispatch. */
internal object RuntimeToolGroups {
    private val filesystem by lazy {
        (AgentTerminalToolCatalog.names + AgentFileToolCatalog.names + AgentProjectToolCatalog.names +
            setOf("read_image", "skills_prepare_runtime")) - setOf("download_media")
    }
    private val direct by lazy { deviceTools(direct = true) }
    private val reads by lazy { deviceTools(reads = true) + setOf("search_coloros_notes", "search_coloros_memories") }
    private val actions by lazy { deviceTools(actions = true) }

    private fun deviceTools(direct: Boolean = false, reads: Boolean = false, actions: Boolean = false): Set<String> {
        val tools = JSONArray()
        AgentDeviceToolCatalog.appendTo(tools, direct, reads, actions)
        return (0 until tools.length()).mapTo(mutableSetOf()) {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
    }

    fun allowed(name: String, config: ModelConfig, current: () -> AgentRuntimePolicy.Permissions): Boolean =
        when (name) {
            in filesystem -> config.terminalTools && current().terminalTools
            "web_search", "fetch_url", "browser_use", "download_media" -> config.browserTools && current().browserTools
            in AgentSubagentToolCatalog.names -> config.subagentTools && current().subagentTools
            in direct -> config.deviceDirectTools && current().deviceDirectTools
            in reads -> config.deviceSensitiveReadTools && current().deviceSensitiveReadTools
            in actions -> config.deviceSensitiveActionTools && current().deviceSensitiveActionTools
            else -> true
        }
}
