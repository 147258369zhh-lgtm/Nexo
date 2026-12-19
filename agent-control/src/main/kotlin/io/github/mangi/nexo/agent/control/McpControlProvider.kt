package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.data.model.McpServerSetting
import org.json.JSONArray
import org.json.JSONObject

class McpControlProvider(
    private val initialize: (Context) -> Unit,
    private val servers: suspend () -> List<McpServerSetting>,
    private val serverById: suspend (String) -> McpServerSetting?,
    private val update: suspend (McpServerSetting, McpServerSetting) -> Unit,
    private val setToolEnabled: suspend (String, String, Boolean) -> Unit,
    private val stopLocal: suspend (String) -> Boolean,
    private val refresh: suspend (String) -> McpServerSetting,
    private val delete: suspend (String) -> Unit,
) : NexoControlProvider {
    override val providerId = "mcp_servers"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.mcp_servers",
            title = "MCP 服务",
            category = "智能",
            summary = "读取 MCP 服务、启用状态、工具目录与授权状态，不暴露凭据",
        ) { context ->
            initialize(context)
            JSONObject().put(
                "servers",
                JSONArray().also { array ->
                    servers().forEach { server ->
                        array.put(
                            JSONObject()
                                .put("id", server.id)
                                .put("name", server.name)
                                .put("enabled", server.enabled)
                                .put("protocolMode", server.protocolMode)
                                .put("authorizationType", server.authorizationType)
                                .put("activeToolCount", server.activeTools.size)
                                .put("toolCount", server.tools.size)
                                .put(
                                    "tools",
                                    JSONArray(server.tools.map { tool ->
                                        JSONObject()
                                            .put("name", tool.name)
                                            .put("title", tool.title)
                                            .put("enabled", tool.name in server.enabledToolNames)
                                            .put("readOnly", tool.readOnlyHint ?: JSONObject.NULL)
                                            .put("destructive", tool.destructiveHint ?: JSONObject.NULL)
                                    }),
                                ),
                        )
                    }
                },
            )
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.mcp_server",
                    title = "MCP 状态与运行位置",
                    category = "智能",
                    summary = "修改 MCP 服务启用状态和本地运行环境；不会读取或修改认证凭据",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("serverId", JSONObject().put("type", "string").put("minLength", 1))
                                .put("enabled", JSONObject().put("type", "boolean"))
                                .put("executionTarget", JSONObject().put("type", "string").put("enum", JSONArray(listOf("android", "debian"))))
                                .put("linuxBackend", JSONObject().put("type", "string").put("enum", JSONArray(listOf("chroot", "proot")))),
                        )
                        .put("required", JSONArray(listOf("serverId")))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                snapshot = { context, parameters ->
                    initialize(context)
                    val server = serverById(parameters.optString("serverId"))
                        ?: throw NexoControlException("MCP_SERVER_NOT_FOUND", "MCP 服务不存在")
                    JSONObject().put("serverId", server.id).put("enabled", server.enabled)
                        .put("executionTarget", server.executionTarget).put("linuxBackend", server.linuxBackend)
                },
                rollback = { context, before ->
                    initialize(context)
                    val server = serverById(before.getString("serverId"))
                        ?: throw NexoControlException("MCP_SERVER_NOT_FOUND", "MCP 服务已不存在，无法回滚")
                    val enabled = before.getBoolean("enabled")
                    val target = before.optString("executionTarget", "android")
                    val backend = before.optString("linuxBackend", "chroot")
                    check(stopLocal(server.id)) {
                        "MCP 本地服务未能停止，已保留当前设置"
                    }
                    update(server, server.copy(enabled = enabled, executionTarget = target, linuxBackend = backend,
                        lastProtocolVersion = null, toolsExpireAt = null))
                    JSONObject().put("serverId", server.id).put("enabled", enabled).put("executionTarget", target)
                        .put("linuxBackend", backend).put("rolledBack", true)
                },
                execute = { context, parameters ->
                    initialize(context)
                    val server = serverById(parameters.getString("serverId"))
                        ?: throw NexoControlException("MCP_SERVER_NOT_FOUND", "MCP 服务不存在")
                    require(parameters.has("enabled") || parameters.has("executionTarget") || parameters.has("linuxBackend")) { "请提供需要修改的 MCP 设置" }
                    val enabled = if (parameters.has("enabled")) parameters.getBoolean("enabled") else server.enabled
                    val target = parameters.optString("executionTarget", server.executionTarget)
                    val backend = parameters.optString("linuxBackend", server.linuxBackend)
                    require(target in setOf("android", "debian") && backend in setOf("chroot", "proot")) { "MCP 运行位置无效" }
                    val changed = target != server.executionTarget || backend != server.linuxBackend
                    require(!changed || server.transportType == io.github.mangi.nexo.data.model.McpTransportType.STDIO || server.launchCommand.isNotBlank()) { "远程 MCP 不需要配置本地运行位置" }
                    if (!enabled || changed) check(stopLocal(server.id)) {
                        "MCP 本地服务未能停止，未保存设置"
                    }
                    update(server, server.copy(enabled = enabled, executionTarget = target, linuxBackend = backend,
                        lastProtocolVersion = if (changed) null else server.lastProtocolVersion,
                        toolsExpireAt = if (changed) null else server.toolsExpireAt))
                    JSONObject().put("serverId", server.id).put("enabled", enabled).put("executionTarget", target).put("linuxBackend", backend)
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.mcp_server.refresh",
                    title = "刷新 MCP 工具目录",
                    category = "智能",
                    summary = "连接已有 MCP 服务并更新实际发现的工具，不读取或返回认证凭据",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject().put("type", "object")
                        .put("properties", JSONObject().put("serverId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 256)))
                        .put("required", JSONArray().put("serverId")).put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    initialize(context)
                    val server = refresh(parameters.getString("serverId"))
                    JSONObject().put("serverId", server.id).put("toolCount", server.tools.size)
                        .put("enabledToolCount", server.activeTools.size)
                        .put("tools", JSONArray(server.tools.map { tool -> JSONObject()
                            .put("name", tool.name).put("title", tool.title)
                            .put("enabled", tool.name in server.enabledToolNames) }))
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.mcp_tool",
                    title = "授权或停用 MCP 工具",
                    category = "智能",
                    summary = "只允许切换该 MCP 服务已发现的工具，不允许借此新增外部服务",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("serverId", JSONObject().put("type", "string").put("minLength", 1))
                                .put("toolName", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 256))
                                .put("enabled", JSONObject().put("type", "boolean")),
                        )
                        .put("required", JSONArray(listOf("serverId", "toolName", "enabled")))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                snapshot = { context, parameters ->
                    initialize(context)
                    val serverId = parameters.optString("serverId")
                    val toolName = parameters.optString("toolName")
                    val server = serverById(serverId)
                        ?: throw NexoControlException("MCP_SERVER_NOT_FOUND", "MCP 服务不存在")
                    if (server.tools.none { it.name == toolName }) {
                        throw NexoControlException("MCP_TOOL_NOT_FOUND", "该 MCP 服务未发现指定工具")
                    }
                    JSONObject().put("serverId", serverId).put("toolName", toolName)
                        .put("enabled", toolName in server.enabledToolNames)
                },
                rollback = { context, before ->
                    initialize(context)
                    val serverId = before.getString("serverId")
                    val toolName = before.getString("toolName")
                    val enabled = before.getBoolean("enabled")
                    setToolEnabled(serverId, toolName, enabled)
                    JSONObject().put("serverId", serverId).put("toolName", toolName)
                        .put("enabled", enabled).put("rolledBack", true)
                },
                execute = { context, parameters ->
                    initialize(context)
                    val serverId = parameters.getString("serverId")
                    val toolName = parameters.getString("toolName")
                    val server = serverById(serverId)
                        ?: throw NexoControlException("MCP_SERVER_NOT_FOUND", "MCP 服务不存在")
                    if (server.tools.none { it.name == toolName }) {
                        throw NexoControlException("MCP_TOOL_NOT_FOUND", "该 MCP 服务未发现指定工具")
                    }
                    val enabled = parameters.getBoolean("enabled")
                    setToolEnabled(serverId, toolName, enabled)
                    JSONObject().put("serverId", serverId).put("toolName", toolName).put("enabled", enabled)
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "mcp_server.delete",
                    title = "删除 MCP 服务",
                    category = "智能",
                    summary = "删除 MCP 配置及其加密凭据；此操作不可撤销",
                    danger = NexoControlDanger.CONFIRM,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("serverId", JSONObject().put("type", "string").put("minLength", 1)),
                        )
                        .put("required", JSONArray().put("serverId"))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    initialize(context)
                    val serverId = parameters.getString("serverId")
                    delete(serverId)
                    JSONObject().put("serverId", serverId).put("deleted", true)
                },
            ),
        )
    }
}
