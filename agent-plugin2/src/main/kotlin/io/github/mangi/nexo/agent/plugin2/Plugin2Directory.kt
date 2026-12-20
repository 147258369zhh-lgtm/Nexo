package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class Plugin2PageBlock { SAFE_MODE, APPROVAL, DISABLED, TRIPPED }

fun plugin2PageBlock(record: Plugin2Record, safeMode: Boolean): Plugin2PageBlock? = when {
    safeMode -> Plugin2PageBlock.SAFE_MODE
    !record.approved -> Plugin2PageBlock.APPROVAL
    record.trippedReason != null -> Plugin2PageBlock.TRIPPED
    !record.enabled -> Plugin2PageBlock.DISABLED
    else -> null
}

class Plugin2Directory(
    private val runtime: (Context) -> Plugin2Runtime,
    private val navigate: (String) -> Unit,
    private val failure: (String, String) -> RuntimeException,
) {
    fun listPlugins(context: Context): JSONObject {
        val manager = runtime(context)
        val store = manager.store
        val safeMode = store.isSafeMode()
        return plugin2Inventory(store, store.listRecords(), safeMode, includePrimaryPage = true)
    }

    fun getPlugin(context: Context, pluginId: String): JSONObject {
        require(pluginId.isNotEmpty()) { "需要提供 plugin_id" }
        val manager = runtime(context)
        val store = manager.store
        val safeMode = store.isSafeMode()
        val record = store.findRecord(pluginId)
            ?: throw failure("PLUGIN2_NOT_FOUND", "未安装插件：$pluginId")
        val perms = JSONArray().apply {
            manager.permissionStore.listStates(record).forEach { st ->
                put(
                    JSONObject()
                        .put("capability", st.capability)
                        .put("label", st.label)
                        .put("granted", st.granted)
                        .put("requires_explicit_consent", st.requiresExplicitConsent),
                )
            }
        }
        return plugin2RecordSummary(record, safeMode, includePrimaryPage = true)
            .put("ok", true)
            .put("permissions", perms)
            .put("recent_logs", JSONArray(manager.logsFor(pluginId).takeLast(12).map {
                JSONObject().put("ts", it.timestamp).put("level", it.level).put("message", it.message)
            }))
    }

    fun openPluginPage(context: Context, pluginId: String, pagePath: String = ""): JSONObject {
        require(pluginId.isNotEmpty()) { "需要提供 plugin_id" }
        val manager = runtime(context)
        val store = manager.store
        val safeMode = store.isSafeMode()
        val record = store.findRecord(pluginId)
            ?: throw failure("PLUGIN2_NOT_FOUND", "未安装插件：$pluginId")
        val blockCode = launchBlockReason(record, safeMode)
        if (blockCode != null) {
            throw failure(blockCode.first, blockCode.second)
        }
        val entryPage = resolveEntryPage(record, pagePath)
            ?: throw failure("PLUGIN2_NO_UI_ENTRY", "插件 $pluginId 没有可打开的界面入口")
        val routeKey = if (entryPage.isNotBlank()) "plugin_app:${record.id}|$entryPage" else "plugin_app:${record.id}"
        navigate(routeKey)
        return JSONObject()
            .put("ok", true)
            .put("opened", true)
            .put("plugin_id", record.id)
            .put("app_type", record.manifest.appType)
            .put("page_path", entryPage)
            .put("routeKey", routeKey)
    }

    fun launchBlockReason(record: Plugin2Record, safeMode: Boolean): Pair<String, String>? = when (plugin2PageBlock(record, safeMode)) {
        Plugin2PageBlock.SAFE_MODE -> "PLUGIN2_SAFE_MODE" to "当前已开启全局安全模式，请在「安全与权限」页关闭后启动应用"
        Plugin2PageBlock.APPROVAL -> "PLUGIN2_APPROVAL_REQUIRED" to "该应用包含高敏感权限声明，请在应用详情页确认批准后再启动"
        Plugin2PageBlock.TRIPPED -> "PLUGIN2_TRIPPED" to "该应用已因运行异常暂停：${record.trippedReason}"
        Plugin2PageBlock.DISABLED -> "PLUGIN2_DISABLED" to "该应用已停用，请在应用详情中重新启用"
        null -> null
    }

    internal fun resolveEntryPage(record: Plugin2Record, requestedPage: String): String? {
        val clean = requestedPage.trim().trimStart('/')
        if (clean.isNotEmpty()) {
            if (clean.contains("..") || clean.contains('\\') || clean.any(Char::isISOControl)) {
                throw failure("INVALID_ARGUMENT", "page_path 非法：$requestedPage")
            }
            return clean
        }
        return record.manifest.primaryEntryPage()
    }
}
