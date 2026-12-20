package io.github.mangi.nexo.fork.tasks

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONObject

data class ProactiveActionCopy(
    val primaryButtonLabel: String,
    val sourceLabel: String,
    val effectHint: String,
)

data class MusePermissionHealth(
    val calendarGranted: Boolean,
    val notificationListenerGranted: Boolean,
    val usageAccessGranted: Boolean,
    val postNotificationsGranted: Boolean,
) {
    val readyCount: Int
        get() = listOf(
            calendarGranted,
            notificationListenerGranted,
            usageAccessGranted,
            postNotificationsGranted,
        ).count { it }
}

/**
 * Translates raw proactive proposal action types into clear, human-centric copy so the user
 * immediately understands where a card came from and exactly what tapping the primary button does.
 */
fun describeProactiveAction(proposal: ProactiveProposalEntity): ProactiveActionCopy {
    val payload = runCatching { JSONObject(proposal.actionPayloadJson) }.getOrDefault(JSONObject())
    val primaryLabel = when (proposal.actionType) {
        ProactiveActions.ACTION_COPY_CODE -> {
            val code = payload.optString("code").trim()
            if (code.isNotEmpty()) "复制取件码 ${code.take(12)}" else "复制取件码"
        }
        ProactiveActions.ACTION_OPEN_DIGEST -> "查看简报全文"
        ProactiveActions.ACTION_PREPARE_MEETING_BRIEF -> "去聊聊会前准备"
        ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF -> "查看出行清单"
        ProactiveActions.ACTION_REVIEW_BILL -> "去核对账单"
        ProactiveActions.ACTION_CREATE_REMINDER_TASK -> "加入定时提醒"
        ProactiveActions.ACTION_CREATE_ROUTINE_TASK -> "设为每日提醒"
        ProactiveActions.ACTION_COMMITMENT_FOLLOW_UP -> "去跟进待办"
        ProactiveActions.ACTION_STATUS_ALERT -> "排查任务异常"
        ProactiveActions.ACTION_PROACTIVE_CHECK_IN -> "进入今日轻聊"
        ProactiveActions.ACTION_SCREENSHOT_QUICK_ACTIONS -> "识别截屏信息"
        ProactiveActions.ACTION_LOCAL_REVIEW_ONLY -> {
            val pluginId = payload.optString("pluginId").trim()
                .ifBlank { proposal.sourcePackage?.removePrefix("plugin2:")?.trim().orEmpty() }
            if (pluginId.isNotEmpty()) "打开插件页面" else "查看详情"
        }
        else -> "去对话处理"
    }
    val sourceLabel = when {
        proposal.sourcePackage?.startsWith("plugin2:") == true -> "来源：插件 2.0 监控"
        !proposal.sourcePackage.isNullOrBlank() -> "来源：系统通知捕获"
        proposal.parsedCategory() == ProactiveProposalCategory.DIGEST -> "来源：定时晨晚报"
        proposal.parsedCategory() == ProactiveProposalCategory.MEETING -> "来源：系统日历"
        proposal.parsedCategory() == ProactiveProposalCategory.COMMITMENT -> "来源：本地待办任务"
        proposal.parsedCategory() == ProactiveProposalCategory.STATUS_ALERT -> "来源：后台任务监控"
        proposal.parsedCategory() == ProactiveProposalCategory.ROUTINE -> "来源：本地习惯分析"
        proposal.parsedCategory() == ProactiveProposalCategory.NOTEBOOK -> "来源：记事本整理"
        else -> "来源：本地情境感知"
    }
    val effectHint = when (proposal.actionType) {
        ProactiveActions.ACTION_COPY_CODE -> "仅复制到剪贴板"
        ProactiveActions.ACTION_OPEN_DIGEST -> "只读展开简报内容"
        ProactiveActions.ACTION_REVIEW_BILL -> "仅带入对话核对，绝不执行支付"
        ProactiveActions.ACTION_CREATE_REMINDER_TASK,
        ProactiveActions.ACTION_CREATE_ROUTINE_TASK,
        -> "写入本地自动任务，受审批模式保护"
        ProactiveActions.ACTION_LOCAL_REVIEW_ONLY -> "跳转本地页面只读查看"
        else -> "填入对话输入框，由你决定是否发送"
    }
    return ProactiveActionCopy(
        primaryButtonLabel = primaryLabel,
        sourceLabel = sourceLabel,
        effectHint = effectHint,
    )
}

fun AutomationTriggerEngine.inspectProactivePermissions(context: Context): MusePermissionHealth {
    val app = context.applicationContext ?: context
    val calendarGranted = ContextCompat.checkSelfPermission(
        app,
        Manifest.permission.READ_CALENDAR,
    ) == PackageManager.PERMISSION_GRANTED
    val listeners = runCatching {
        Settings.Secure.getString(app.contentResolver, "enabled_notification_listeners").orEmpty()
    }.getOrDefault("")
    val notificationListenerGranted = listeners.contains(app.packageName)
    val usageAccessGranted = runCatching { hasUsageAccess(app) }.getOrDefault(false)
    val postNotificationsGranted = runCatching {
        val nm = app.getSystemService(NotificationManager::class.java)
        val channelOk = nm?.areNotificationsEnabled() != false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            channelOk && ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            channelOk
        }
    }.getOrDefault(false)
    return MusePermissionHealth(
        calendarGranted = calendarGranted,
        notificationListenerGranted = notificationListenerGranted,
        usageAccessGranted = usageAccessGranted,
        postNotificationsGranted = postNotificationsGranted,
    )
}
