package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentConversationToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.subagent.AgentSubagentToolCatalog
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import org.json.JSONArray

internal object OnDeviceToolBoundary {
    val fileReads = setOf("read_file", "stat_file", "list_directory", "glob_files", "grep_files", "file_sha256")
    private val allowed = AgentToolPolicy(
        allowedTools = fileReads.toList() + listOf(
            RunUserInput.TOOL,
            AgentSubagentToolCatalog.TOOL_NAME,
            AgentConversationToolCatalog.READ_HISTORY,
            "device_status",
            "memory_get",
            "plan_manage",
            "notepad_manage",
        ),
        disallowedTools = NexoToolDiscoveryCatalog.NAMES.toList(),
    )

    fun allows(name: String, controller: AgentRunController?): Boolean =
        controller?.isOnDeviceOnly != true || allowed.isAllowed(name)

    fun filterPublished(tools: JSONArray, controller: AgentRunController): JSONArray =
        if (controller.isOnDeviceOnly) allowed.filterSchemas(tools) else tools

    fun restrict(policy: AgentToolPolicy, controller: AgentRunController): AgentToolPolicy =
        if (controller.isOnDeviceOnly) policy.intersect(allowed) else policy
}
