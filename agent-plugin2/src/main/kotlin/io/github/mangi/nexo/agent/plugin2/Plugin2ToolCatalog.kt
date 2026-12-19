package io.github.mangi.nexo.agent.plugin2

import org.json.JSONArray
import org.json.JSONObject

data class Plugin2ToolEntry(
    val qualifiedName: String,
    val plugin: Plugin2Record,
    val tool: Plugin2ToolRef,
    val schemaJson: JSONObject,
)

interface Plugin2ToolRegistry {
    fun findRecord(pluginId: String): Plugin2Record?
    fun isSafeMode(): Boolean
}

object Plugin2ToolCatalog {
    const val TOOL_NAME = "plugin"

    fun qualifyToolName(pluginId: String, toolId: String): String =
        "plugin__${pluginId.replace('.', '_')}__${toolId}"

    fun resolveHandler(record: Plugin2Record, handlerOrTool: String): String =
        record.manifest.contributes.tools.firstOrNull {
            it.id == handlerOrTool || qualifyToolName(record.id, it.id) == handlerOrTool || it.handler == handlerOrTool
        }?.handler ?: handlerOrTool

    /** Active tool schemas belong to one install directory, including same-version replacements. */
    fun isCurrent(entry: Plugin2ToolEntry, store: Plugin2ToolRegistry): Boolean {
        val current = store.findRecord(entry.plugin.id) ?: return false
        return current.installDir == entry.plugin.installDir && current.isOperational(store.isSafeMode())
    }

    fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", TOOL_NAME)
                .put(
                    "description",
                    "创建、验证、离屏渲染自检（inspect）、安装、热重载、在应用内直接打开（open）、回滚、导出和排错 Nexo Mini App（独立界面应用）与 Tool Plugin（无界面工具扩展）。先读内置技能 nexo-plugin-dev。开发或修改完 Mini App 页面后，直接用 action=\"inspect\" 离屏预览截图、DOM 与控制台报错，不要用系统截屏翻找；验证通过后可用 action=\"open\" 一步打开给用户看。工具型需求优先用 template=\"tool-only\"，独立应用需求用 template=\"mini-app\"。Agent 不得自行替用户授予权限或绕过安全模式。",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "action",
                                    JSONObject()
                                        .put("type", "string")
                                        .put(
                                            "enum",
                                            JSONArray(
                                                listOf(
                                                    "list",
                                                    "scaffold",
                                                    "validate",
                                                    "install",
                                                    "reload",
                                                    "rollback",
                                                    "enable",
                                                    "disable",
                                                    "uninstall",
                                                    "open",
                                                    "inspect",
                                                    "audit",
                                                    "logs",
                                                    "permissions",
                                                    "export",
                                                ),
                                            ),
                                        )
                                        .put("description", "操作类型"),
                                )
                                .put(
                                    "plugin_id",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "插件 ID（如 nexo.todo_panel，用于 scaffold/reload/open/inspect/rollback/enable/disable/uninstall/logs）"),
                                )
                                .put(
                                    "page_path",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "可选页面相对路径（open / inspect 使用，如 pages/index.html）"),
                                )
                                .put(
                                    "wait_ms",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "inspect 加载完成后等待渲染稳定的毫秒数（默认 450，范围 0..5000）"),
                                )
                                .put(
                                    "read_image",
                                    JSONObject()
                                        .put("type", "boolean")
                                        .put("description", "inspect 是否返回视口渲染截图给模型查看，默认 true"),
                                )
                                .put(
                                    "title",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "插件显示名称（scaffold 使用）"),
                                )
                                .put(
                                    "template",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray(Plugin2Scaffold.TEMPLATES.toList()))
                                        .put("description", "脚手架模板（mini-app：独立全屏应用 / tool-only：QuickJS 无界面工具 / python-tool：Ubuntu Python 工具 / node-tool：Ubuntu Node 工具 / ui-app / tool-card / style-mod / provider-gateway / hybrid）"),
                                )
                                .put(
                                    "path",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "插件源码目录绝对路径或 dev/ 下相对路径（validate / install 使用）"),
                                )
                                .put("prepared_project", JSONObject().put("type", "string")
                                    .put("description", "安装已由 skills_inspect_github(preparePlugin=true) 验证的项目，提供返回的准备编号和 plugin_id。"))
                                .put("sample", JSONObject().put("type", "object")
                                    .put("properties", JSONObject().put("tool", JSONObject().put("type", "string"))
                                        .put("arguments", JSONObject().put("type", "object")).put("expected", JSONObject()))
                                    .put("required", JSONArray(listOf("tool", "arguments", "expected")))
                                    .put("description", "QuickJS 合成验证样例，适用于 install / reload：已声明工具 ID、合成输入、独立计算的预期 JSON 输出。隔离试跑不提供宿主工具、账号、网络或用户数据。"))
                                .put(
                                    "version",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "目标回滚版本号（可选）"),
                                ),
                        )
                        .put("required", JSONArray(listOf("action"))),
                ),
        )

    fun appendTo(tools: JSONArray) {
        tools.put(schema())
    }
}
