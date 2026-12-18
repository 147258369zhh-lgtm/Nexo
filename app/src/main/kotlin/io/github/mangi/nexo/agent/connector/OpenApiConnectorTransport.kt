package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorRunTool
import io.github.mangi.nexo.agent.capability.ApiConnectorService
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.ApiToolExecutor
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class OpenApiConnectorTransport(
    context: Context,
    private val connectorId: String,
    private val security: ConnectorSecurityManager,
    private val allowPrivateEndpoints: Boolean = false,
) : ConnectorTransport {
    private val appContext = context.applicationContext
    private val service = ApiConnectorService(appContext, allowPrivateEndpoints = allowPrivateEndpoints)

    override val descriptor: ConnectorDescriptor
        get() {
            val connector = service.connectors().firstOrNull { it.id == connectorId }
            return ConnectorDescriptor(
                id = connectorId,
                name = connector?.name ?: "OpenAPI",
                kind = ConnectorKind.OPENAPI,
                transport = "rest",
                capabilities = connector?.actions.orEmpty().map { action ->
                    ConnectorCapability(
                        id = action.name,
                        title = action.name,
                        description = action.description,
                        inputSchemaJson = action.inputSchemaJson,
                        readOnly = action.method == "GET",
                        destructive = action.destructive,
                    )
                },
                configured = connector != null,
            )
        }

    override suspend fun probe(): ConnectorHealth = withContext(Dispatchers.IO) {
        val connector = service.connectors().firstOrNull { it.id == connectorId }
        when {
            connector == null -> ConnectorHealth(false, "OpenAPI 连接不存在")
            !connector.enabled -> ConnectorHealth(false, "OpenAPI 连接已停用")
            !service.credentialAvailable(connector) -> ConnectorHealth(false, "OpenAPI 凭据不可用")
            connector.activeActions.isEmpty() -> ConnectorHealth(false, "尚未启用任何 OpenAPI 操作")
            else -> ConnectorHealth(true, "${connector.activeActions.size} 个操作已启用")
        }
    }

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult = withContext(Dispatchers.IO) {
        security.authorize(descriptor, request, confirmed = request.arguments.optBoolean("confirmed"))
        val connector = service.connectors().firstOrNull { it.id == connectorId }
            ?: throw IllegalArgumentException("OpenAPI 连接不存在")
        val action = connector.actions.firstOrNull { it.name == request.capabilityId && it.enabled }
            ?: throw IllegalArgumentException("OpenAPI 操作未启用")
        val modelName = ApiConnectorSnapshot.modelToolName(connector.id, action.name)
        val snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool(modelName, connector, action)))
        val forwardedArguments = JSONObject(request.arguments.toString()).apply { remove("confirmed") }
        val result = ApiToolExecutor(appContext, snapshot, allowPrivateEndpoints = allowPrivateEndpoints).use { executor ->
            executor.execute(
                AgentToolProtocol.ToolCall(
                    id = UUID.randomUUID().toString(),
                    name = modelName,
                    argumentsJson = forwardedArguments.toString(),
                ),
            )
        }
        // ApiToolExecutor owns this envelope; its ok field is execution status, not remote business data.
        val payload = runCatching { JSONObject(result.content) }.getOrElse { JSONObject().put("content", result.content) }
        ConnectorResult(
            json = payload,
            text = result.content,
            success = payload.optBoolean("ok", false),
            errorCode = payload.optString("code").takeIf(String::isNotBlank),
            errorMessage = payload.optString("message").takeIf(String::isNotBlank),
        )
    }
}
