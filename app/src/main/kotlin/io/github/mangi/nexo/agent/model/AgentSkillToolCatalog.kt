package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import io.github.mangi.nexo.agent.model.AgentModelSkillToolCatalog

internal object AgentSkillToolCatalog {
    fun appendTo(
        tools: JSONArray,
        githubDiscovery: Boolean = false,
        githubInstall: Boolean = false,
        runtimePreparation: Boolean = false,
    ) = AgentModelSkillToolCatalog.appendTo(tools, githubDiscovery, githubInstall, runtimePreparation)
}
