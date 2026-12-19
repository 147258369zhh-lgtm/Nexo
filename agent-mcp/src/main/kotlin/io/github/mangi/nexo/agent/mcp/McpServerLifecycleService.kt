package io.github.mangi.nexo.agent.mcp


/** Coordinates the app-owned process with the durable MCP record and encrypted credential. */
class McpServerLifecycleService(
    private val stopProcess: suspend (String) -> Boolean = McpProcessManager::stopAndAwait,
    private val deleteRecord: suspend (String) -> Unit,
) {
    suspend fun delete(serverId: String) {
        check(stopProcess(serverId)) { "MCP 本地服务未能停止，已保留连接配置供重试" }
        deleteRecord(serverId)
    }
}
