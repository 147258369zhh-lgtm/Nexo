package io.github.mangi.nexo.ui.screens.tasks

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.fork.tasks.MusePermissionHealth
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal object ProactiveSettingsNavigation {
    fun openNotificationListenerSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun openUsageAccessSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun openAppNotificationSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusePermissionHealthCard(
    health: MusePermissionHealth,
    onRequestCalendar: () -> Unit,
    onOpenNotificationListener: () -> Unit,
    onOpenUsageAccess: () -> Unit,
    onRequestNotifications: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val allReady = health.readyCount == 4
    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (allReady) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = if (allReady) colors.primary else colors.onSurfaceVariantSummary,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (allReady) "感知权限已全部就绪 (4/4)" else "感知权限体检 (${health.readyCount}/4 就绪)",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "主动助手 100% 本地确定性运行，不自动执行操作；点击未授权项可一键前往开启",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                NexoChoiceChip(
                    text = if (health.calendarGranted) "日历 ✓" else "日历 · 去授权",
                    selected = health.calendarGranted,
                    onClick = { if (!health.calendarGranted) onRequestCalendar() },
                )
                NexoChoiceChip(
                    text = if (health.notificationListenerGranted) "通知语义 ✓" else "通知使用权 · 去开启",
                    selected = health.notificationListenerGranted,
                    onClick = onOpenNotificationListener,
                )
                NexoChoiceChip(
                    text = if (health.postNotificationsGranted) "通知推送 ✓" else "通知推送 · 去开启",
                    selected = health.postNotificationsGranted,
                    onClick = { if (!health.postNotificationsGranted) onRequestNotifications() },
                )
                NexoChoiceChip(
                    text = if (health.usageAccessGranted) "习惯统计 ✓" else "使用情况 · 可选",
                    selected = health.usageAccessGranted,
                    onClick = onOpenUsageAccess,
                )
            }
        }
    }
}
