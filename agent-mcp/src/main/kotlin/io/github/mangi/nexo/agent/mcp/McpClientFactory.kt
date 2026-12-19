package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import org.json.JSONObject

class McpClientFactory(private val appContext: () -> Context) {
    suspend fun ensureReady(server: McpServerSetting, checkActive: () -> Unit = {}) {
        if (server.launchCommand.isNotBlank()) {
            McpProcessManager.ensureReady(appContext(), server, checkActive)
        }
    }

    fun create(
        server: McpServerSetting,
        bearerToken: String?,
        elicitation: ((JSONObject) -> JSONObject)? = null,
        recovery: McpRequestRecovery? = null,
        credential: McpCredential? = null,
    ): McpClient = when (server.transportType) {
        McpTransportType.STDIO -> {
            val local = if (server.authorizationType == McpAuthorizationType.STDIO_ENV) {
                (credential as? McpCredential.StdioEnvironment)?.also { validateMcpStdioEnvironment(server, it) }
                    ?: error("请配置本地 MCP 环境变量")
            } else {
                require(server.authorizationType == McpAuthorizationType.NONE && credential == null && bearerToken == null) {
                    "认证方式不适用于本地 MCP"
                }
                null
            }
            McpStdioClient(server, elicitation, recovery, environment = local, appContext = appContext)
        }
        else -> McpHttpClient(server, bearerToken, elicitation, recovery, credential)
    }
}
