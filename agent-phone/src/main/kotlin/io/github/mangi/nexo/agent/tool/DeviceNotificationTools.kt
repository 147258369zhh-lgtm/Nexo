package io.github.mangi.nexo.agent.tool

import android.app.Notification
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.phone.PhoneOperation
import org.json.JSONArray
import org.json.JSONObject

internal class DeviceNotificationTools(
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean,
    private val colorOs: () -> Boolean,
    private val colorOsMemoryTools: AgentColorOsMemoryTools,
    private val notificationHistory: DeviceNotificationAccess,
) {
    fun searchPersonalOrders(args: JSONObject): AgentToolProtocol.ToolResult {
        val limit = args.optInt("limit", 10).coerceIn(1, 30)
        val query = args.optString("query").trim()
        val memoryResult =
            if (!rootAvailable()) {
                JSONObject()
                    .put("ok", false)
                    .put("code", "ROOT_REQUIRED")
                    .put("message", "系统记忆来源需要设备 Root 权限；仍可查询已授权的通知历史")
            } else if (!colorOs()) {
                JSONObject()
                    .put("ok", false)
                    .put("code", "DEVICE_UNSUPPORTED")
                    .put("message", "此设备不支持系统记忆来源；仍可查询已授权的通知历史")
            } else
                runCatching {
                    JSONObject(colorOsMemoryTools.searchOrders(args).content)
                }
                    .getOrElse {
                        if (it is java.util.concurrent.CancellationException) throw it
                        JSONObject().put("ok", false).put("code", "COLOROS_MEMORY_QUERY_FAILED")
                    }
        val notificationResult =
            if (notificationHistory.isEnabled()) {
                runCatching {
                    val raw =
                        JSONObject(
                            notificationHistory.search(
                                query = query,
                                packageName = "",
                                maxAgeHours = 168,
                                limit = 50,
                            )
                        )
                    if (query.isBlank()) {
                        val filtered = JSONArray()
                        val items = raw.optJSONArray("items") ?: JSONArray()
                        for (index in 0 until items.length()) {
                            val item = items.getJSONObject(index)
                            val text =
                                listOf("title", "text", "sub_text").joinToString(" ") {
                                    item.optString(it)
                                }
                            if (ORDER_KEYWORDS.any(text::contains)) filtered.put(item)
                            if (filtered.length() >= limit) break
                        }
                        raw.put("items", filtered).put("count", filtered.length())
                    }
                    raw
                }
                    .getOrElse {
                        if (it is java.util.concurrent.CancellationException) throw it
                        JSONObject()
                            .put("ok", false)
                            .put("code", "NOTIFICATION_HISTORY_QUERY_FAILED")
                    }
            } else {
                JSONObject()
                    .put("ok", false)
                    .put("code", "NOTIFICATION_HISTORY_ACCESS_REQUIRED")
                    .put("message", "授予通知使用权后可从新通知中识别订单状态")
            }
        return AgentToolProtocol.ToolResult(
            content =
                JSONObject()
                    .put("ok", memoryResult.optBoolean("ok") || notificationResult.optBoolean("ok"))
                    .put("tool", "search_personal_orders")
                    .put("system_memory", memoryResult)
                    .put("notification_history", notificationResult)
                    .toString(),
            sensitive = true,
        )
    }

    fun recentNotifications(args: JSONObject): String {
        val limit = args.optInt("limit", 10).coerceIn(1, 20)
        val packageFilter = args.optString("package_name").trim()
        if (!rootAvailable()) return listenerNotifications(packageFilter, limit)
        val listed = root.execute("cmd notification list", maxOutputBytes = 256 * 1024)
        if (!listed.ok) return deviceRootError(listed)
        val items = JSONArray()
        listed.stdout
            .lineSequence()
            .map(String::trim)
            .filter { it.isNotBlank() && (!packageFilter.isNotBlank() || "|$packageFilter|" in it) }
            .take(limit)
            .forEach { key ->
                val detail =
                    root.execute(
                        "cmd notification get ${DeviceToolContract.quote(key)}",
                        maxOutputBytes = 128 * 1024,
                    )
                if (!detail.ok) return@forEach
                val text = detail.stdout
                items.put(
                    JSONObject()
                        .put(
                            "package_name",
                            NOTIFICATION_PACKAGE.find(text)?.groupValues?.get(1).orEmpty(),
                        )
                        .put("title", notificationExtra(text, "android.title"))
                        .put("text", notificationExtra(text, "android.text"))
                        .put("sub_text", notificationExtra(text, "android.subText"))
                )
            }
        return PhoneOperation.ok("recent_notifications")
            .put("items", items)
            .put("count", items.length())
            .toString()
    }

    private fun listenerNotifications(packageFilter: String, limit: Int): String {
        if (!notificationHistory.isEnabled()) {
            return PhoneOperation.failure("NOTIFICATION_ACCESS_REQUIRED", "请先在权限健康页授予 Nexo 通知使用权").toString()
        }
        val notifications =
            notificationHistory.currentNotifications()
                ?: return PhoneOperation.failure("NOTIFICATION_LISTENER_UNAVAILABLE", "通知服务尚未连接，请稍后重试").toString()
        val items = JSONArray()
        notifications
            .asSequence()
            .filter { packageFilter.isBlank() || it.packageName == packageFilter }
            .sortedByDescending { it.postTime }
            .take(limit)
            .forEach { notification ->
                val extras = notification.notification.extras
                items.put(
                    JSONObject()
                        .put("package_name", notification.packageName)
                        .put(
                            "title",
                            extras
                                .getCharSequence(Notification.EXTRA_TITLE)
                                ?.toString()
                                .orEmpty()
                                .take(8_000),
                        )
                        .put(
                            "text",
                            extras
                                .getCharSequence(Notification.EXTRA_TEXT)
                                ?.toString()
                                .orEmpty()
                                .take(8_000),
                        )
                        .put(
                            "sub_text",
                            extras
                                .getCharSequence(Notification.EXTRA_SUB_TEXT)
                                ?.toString()
                                .orEmpty()
                                .take(8_000),
                        )
                )
            }
        return PhoneOperation.ok("recent_notifications")
            .put("source", "notification_listener")
            .put("items", items)
            .put("count", items.length())
            .toString()
    }

    private fun notificationExtra(source: String, key: String): String? =
        Regex("""(?m)^\s*${Regex.escape(key)}=[^(]+\((.*)\)\s*$""")
            .find(source)
            ?.groupValues
            ?.get(1)
            ?.takeUnless { it == "null" }

    private companion object {
        val ORDER_KEYWORDS =
            listOf(
                "订单",
                "外卖",
                "取餐",
                "配送",
                "骑手",
                "送达",
                "商家",
                "快递",
                "车票",
                "机票",
                "酒店",
                "电影票",
            )
        val NOTIFICATION_PACKAGE = Regex("""NotificationRecord\([^:]+:\s+pkg=([^\s]+)""")
    }
}
