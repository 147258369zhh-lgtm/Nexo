package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.control.NexoControlProvider
import io.github.mangi.nexo.agent.control.NexoControlRegistration
import org.json.JSONArray
import org.json.JSONObject

/** Exposes Plugin2 / Mini App discovery, diagnostics, and direct in-app launch to nexo_control. */
class Plugin2ControlProvider(
    private val listPlugins: (Context) -> JSONObject,
    private val getPlugin: (Context, String) -> JSONObject,
    private val openPluginPage: (Context, String, String) -> JSONObject,
    private val executeTool: suspend (Context, JSONObject) -> String,
) : NexoControlProvider {
    override val providerId: String = "plugin2"

    override fun capabilities(): List<NexoControlRegistration> = listOf(
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.list",
                title = "列出已安装插件与 Mini App",
                category = "插件",
                summary = "返回全部已安装 Plugin2 插件、Mini App、运行状态与本地开发草稿目录",
                danger = NexoControlDanger.SAFE,
                parameters = JSONObject().put("type", "object").put("properties", JSONObject()),
                canRead = true,
            ),
            read = { context -> listPlugins(context) },
            execute = { context, _ -> listPlugins(context) },
        ),
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.get",
                title = "查询单个插件详情",
                category = "插件",
                summary = "按 plugin_id 查询插件或 Mini App 的状态、主入口页、工具与权限状态",
                danger = NexoControlDanger.SAFE,
                parameters = pluginIdSchema(includeOptionalPagePath = false),
                canRead = false,
            ),
            execute = { context, params -> getPlugin(context, params.optString("plugin_id").trim()) },
        ),
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.open",
                title = "打开插件或 Mini App 界面",
                category = "插件",
                summary = "校验状态与权限策略后，直接在 Nexo 内打开指定插件或 Mini App 界面（不绕过安全模式或审批）",
                danger = NexoControlDanger.SAFE,
                parameters = pluginIdSchema(includeOptionalPagePath = true),
                canRead = false,
            ),
            execute = { context, params ->
                openPluginPage(
                    context,
                    params.optString("plugin_id").trim(),
                    params.optString("page_path").trim(),
                )
            },
        ),
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.permissions",
                title = "查看插件权限状态",
                category = "插件",
                summary = "按 plugin_id 读取已安装插件或 Mini App 的能力授权状态",
                danger = NexoControlDanger.SAFE,
                parameters = pluginIdSchema(includeOptionalPagePath = false),
                canRead = false,
            ),
            execute = { context, params ->
                JSONObject(executeTool(
                    context,
                    JSONObject().put("action", "permissions").put("plugin_id", params.optString("plugin_id").trim()),
                ))
            },
        ),
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.logs",
                title = "查看插件运行与网页日志",
                category = "插件",
                summary = "按 plugin_id 读取插件沙盒和 WebView 控制台日志",
                danger = NexoControlDanger.SAFE,
                parameters = pluginIdSchema(includeOptionalPagePath = false),
                canRead = false,
            ),
            execute = { context, params ->
                JSONObject(executeTool(
                    context,
                    JSONObject().put("action", "logs").put("plugin_id", params.optString("plugin_id").trim()),
                ))
            },
        ),
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.reload",
                title = "热重载本地开发插件",
                category = "插件",
                summary = "按 plugin_id 从 dev/ 目录重新校验并热重载插件",
                danger = NexoControlDanger.CONFIRM,
                parameters = pluginIdSchema(includeOptionalPagePath = false),
                canRead = false,
            ),
            execute = { context, params ->
                JSONObject(executeTool(
                    context,
                    JSONObject().put("action", "reload").put("plugin_id", params.optString("plugin_id").trim()),
                ))
            },
        ),
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.inspect",
                title = "离屏检查插件页面",
                category = "插件",
                summary = "采集插件页面 DOM、控制台错误与布局指标，并向 ArtifactBus 注册 PLUGIN_PAGE 句柄",
                danger = NexoControlDanger.SAFE,
                parameters = pluginIdSchema(includeOptionalPagePath = true),
                canRead = false,
            ),
            execute = { context, params ->
                JSONObject(executeTool(
                    context,
                    JSONObject()
                        .put("action", "inspect")
                        .put("plugin_id", params.optString("plugin_id").trim())
                        .put("page_path", params.optString("page_path").trim())
                        .put("read_image", params.optBoolean("read_image", false)),
                ))
            },
        ),
        NexoControlRegistration(
            info = NexoControlCapabilityInfo(
                id = "plugins.audit",
                title = "静态安全审计插件代码",
                category = "插件",
                summary = "扫描插件未声明外部域名、敏感路径访问、动态执行与宿主逃逸特征",
                danger = NexoControlDanger.SAFE,
                parameters = pluginIdSchema(includeOptionalPagePath = false),
                canRead = false,
            ),
            execute = { context, params ->
                JSONObject(executeTool(
                    context,
                    JSONObject().put("action", "audit").put("plugin_id", params.optString("plugin_id").trim()),
                ))
            },
        ),
    )

    private fun pluginIdSchema(includeOptionalPagePath: Boolean): JSONObject {
        val props = JSONObject().put("plugin_id", JSONObject().put("type", "string").put("minLength", 1))
        if (includeOptionalPagePath) {
            props.put("page_path", JSONObject().put("type", "string"))
        }
        return JSONObject()
            .put("type", "object")
            .put("properties", props)
            .put("required", JSONArray().put("plugin_id"))
    }
}
