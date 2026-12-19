package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.capability.McpPortableConfigService
import io.github.mangi.nexo.agent.runtime.RunUserInput
import io.github.mangi.nexo.data.repository.McpServerRepository

internal val mcpRuntime = McpRuntime(McpServerRepository) { context, question, timeout ->
    RunUserInput.execute(context, question, timeout)
}
internal val mcpWorkshop = McpWorkshop(McpServerRepository)
internal val McpServerManager = McpServerRepository.operations
internal val McpOAuthAndroidFlow = McpServerRepository.oauth

internal val mcpServerLifecycle = McpServerLifecycleService(deleteRecord = McpServerRepository::delete)
internal val mcpPortableConfig = McpPortableConfigService(
    listServers = McpServerRepository::servers,
    addServer = McpServerRepository::addUnconfigured,
    deleteServer = mcpServerLifecycle::delete,
)
