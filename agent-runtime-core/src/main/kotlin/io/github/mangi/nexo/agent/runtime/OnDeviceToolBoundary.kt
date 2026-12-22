package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentConversationToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.subagent.AgentSubagentToolCatalog
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import org.json.JSONArray

object OnDeviceToolBoundary {
    private val allowed = AgentToolPolicy(
        allowedTools = io.github.mangi.nexo.agent.terminal.OnDeviceWorkspaceRead.fileReads.toList() + listOf(
            REQUEST_USER_INPUT_TOOL,
            AgentSubagentToolCatalog.TOOL_NAME,
            AgentConversationToolCatalog.READ_HISTORY,
            "device_status",
            "memory_get",
            "plan_manage",
        ),
        disallowedTools = NexoToolDiscoveryCatalog.NAMES.toList(),
    )

    fun allows(name: String, controller: RunLifecycle?): Boolean =
        controller?.isOnDeviceOnly != true || allowed.isAllowed(name)

    fun filterPublished(tools: JSONArray, controller: RunLifecycle, additionalTools: Set<String> = emptySet()): JSONArray =
        if (controller.isOnDeviceOnly) {
            val policy = AgentToolPolicy(allowedTools = allowed.allowedTools.orEmpty() + additionalTools.toList(), disallowedTools = allowed.disallowedTools)
            policy.filterSchemas(tools)
        } else tools

    fun restrict(policy: AgentToolPolicy, controller: RunLifecycle): AgentToolPolicy =
        if (controller.isOnDeviceOnly) policy.intersect(allowed) else policy
}
