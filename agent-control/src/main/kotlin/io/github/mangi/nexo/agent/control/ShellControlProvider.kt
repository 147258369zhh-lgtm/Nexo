package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.zhh_lgtm.nexo.application.api.AppControlNavigation
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import org.json.JSONArray
import org.json.JSONObject

class ShellControlProvider(
    private val storage: SettingsStorage,
    private val navigate: (String) -> Unit,
    private val permissionMode: suspend () -> AgentPermissionMode,
    private val setPermissionMode: suspend (AgentPermissionMode) -> Unit,
    private val clearMemory: () -> String,
) : NexoControlProvider {
    override val providerId = "shell_settings"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        for (page in AppControlNavigation.pages) {
            val parameter = page.parameter
            val schema = JSONObject()
            if (parameter != null) schema.put("type", "object")
                .put("properties", JSONObject().put(parameter, JSONObject().put("type", "string")))
                .put("required", JSONArray().put(parameter))
            add(NexoControlRegistration(
                info = NexoControlCapabilityInfo(id = page.id, title = page.title, category = page.category,
                    summary = page.summary, danger = NexoControlDanger.SAFE, parameters = schema, canRead = false),
                execute = { _, parameters ->
                    val route = page.route(parameter?.let { parameters.optString(it) })
                    navigate(route)
                    JSONObject().put("routeKey", route).put("opened", true)
                },
            ))
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.memory.enabled",
                    title = "记忆开关",
                    category = "设置",
                    summary = "读取或修改全局记忆注入与读写开关",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put(
                                "enabled",
                                JSONObject().put("type", "boolean").put("description", "新的记忆开关状态"),
                            ),
                        )
                        .put("required", org.json.JSONArray().put("enabled")),
                    canRead = true,
                ),
                read = {
                    JSONObject().put("enabled", storage.settings().memoryEnabled)
                },
                rollback = { _, before ->
                    val enabled = before.getBoolean("enabled")
                    storage.setMemoryEnabled(enabled)
                    JSONObject().put("enabled", enabled)
                },
                execute = { _, parameters ->
                    require(parameters.has("enabled")) { "缺少 enabled" }
                    val enabled = parameters.getBoolean("enabled")
                    storage.setMemoryEnabled(enabled)
                    JSONObject().put("enabled", enabled)
                },
            ),
        )
        registerReadOnly(
            id = "state.agent_permission",
            title = "Agent 权限模式",
            category = "权限",
            summary = "读取当前完全访问、智能审批或手动审批模式",
        ) { permissionMode().let { mode -> JSONObject().put("mode", mode.wireValue) } }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.agent_permission",
                    title = "切换 Agent 权限模式",
                    category = "权限",
                    summary = "仅用户可切换审批方式；完全访问在具体授权任务内自动执行，系统和账号真实权限仍有效",
                    danger = NexoControlDanger.CONFIRM,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject().put(
                            "mode", JSONObject().put("type", "string")
                                .put("enum", JSONArray(AgentPermissionMode.entries.map { it.wireValue })),
                        ))
                        .put("required", JSONArray().put("mode"))
                        .put("additionalProperties", false),
                    canRead = true,
                ),
                read = { permissionMode().let { mode -> JSONObject().put("mode", mode.wireValue) } },
                snapshot = { _, _ -> permissionMode().let { mode -> JSONObject().put("mode", mode.wireValue) } },
                rollback = { _, before ->
                    val mode = AgentPermissionMode.entries.first { it.wireValue == before.getString("mode") }
                    setPermissionMode(mode)
                    JSONObject().put("mode", mode.wireValue).put("rolledBack", true)
                },
                execute = { _, parameters ->
                    val wire = parameters.getString("mode")
                    val mode = AgentPermissionMode.entries.firstOrNull { it.wireValue == wire }
                        ?: throw NexoControlException("INVALID_ARGUMENT", "未知的 Agent 权限模式")
                    setPermissionMode(mode)
                    JSONObject().put("mode", mode.wireValue).put("changed", true)
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.memory.clear",
                    title = "清空全局记忆",
                    category = "设置",
                    summary = "删除全局长期记忆文件；项目、会话和会议室作用域不受影响",
                    danger = NexoControlDanger.CONFIRM,
                    parameters = JSONObject(),
                    canRead = false,
                ),
                execute = { _, _ ->
                    val revision = clearMemory()
                    JSONObject().put("cleared", true).put("revision", revision)
                },
            ),
        )
    }
}
