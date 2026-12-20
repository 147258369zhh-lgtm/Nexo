package io.github.mangi.nexo.ui.screens.plugin2

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.plugin2.CapabilityAuditRecord
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissions
import io.github.mangi.nexo.agent.plugin2.NexoAppInspectReport
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusRunning
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.kernel.api.PluginAuditSeverity
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Miuix pre-import static security audit & declarative domain whitelist review dialog
 * for `.nexusapp` / `.zip` / GitHub third-party plugin imports.
 */
@Composable
internal fun Plugin2SecurityAuditDialog(
    report: NexoAppInspectReport,
    onDismiss: () -> Unit,
    onConfirmInstall: () -> Unit,
) {
    val audit = report.auditReport
    val trustTier = audit?.trustTier ?: PluginTrustTier.THIRD_PARTY_IMPORTED
    val riskScore = audit?.riskScore ?: 0
    val riskColor = when {
        audit?.hasBlockingFindings == true || riskScore >= 60 -> StatusError
        riskScore >= 25 -> StatusWarning
        else -> StatusSuccess
    }
    val trustLabel = if (trustTier == PluginTrustTier.PERSONAL_TRUSTED) {
        "自建可信 · 统一能力总线"
    } else {
        "第三方导入 · 严格声明围栏"
    }

    WindowDialog(
        show = true,
        title = if (report.ok) "安全审计与确认安装：${report.name} v${report.version}" else "安装包校验未通过",
        summary = if (report.ok) {
            "ID: ${report.pluginId} · 类型: ${report.appType} · ${report.fileCount} 个文件"
        } else {
            report.errors.joinToString("\n")
        },
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (report.ok) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(smoothShape(12.dp))
                        .background(riskColor.copy(alpha = 0.12f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(trustLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = riskColor)
                        Text(
                            if (trustTier.isThirdParty) {
                                "强制免 Root PRoot 隔离 · 独立 Cookie 罐 · 仅允许访问已声明外网域名"
                            } else {
                                "受统一策略引擎与四条硬红线约束"
                            },
                            fontSize = 11.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    Text(
                        "风险分 $riskScore",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = riskColor,
                    )
                }
            }

            if (report.permissions.isNotEmpty()) {
                Text("申请的能力权限：", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                report.permissions.forEach { perm ->
                    Text(
                        "• ${MiniAppPermissions.labelFor(perm)} ($perm)",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            val domains = audit?.declaredDomains?.ifEmpty { report.allowedDomains } ?: report.allowedDomains
            if (domains.isNotEmpty()) {
                Text("声明的外网域名白名单：", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    domains.joinToString(" · "),
                    fontSize = 12.sp,
                    color = StatusRunning,
                )
            }

            val findings = audit?.findings.orEmpty().filter { it.severity != PluginAuditSeverity.INFO }
            if (findings.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    "静态代码审计告警 (${findings.size})：",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = riskColor,
                )
                findings.take(6).forEach { f ->
                    val color = when (f.severity) {
                        PluginAuditSeverity.CRITICAL, PluginAuditSeverity.HIGH -> StatusError
                        PluginAuditSeverity.WARN -> StatusWarning
                        PluginAuditSeverity.INFO -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                    }
                    val location = f.line?.let { "${f.file}:$it" } ?: f.file
                    Text(
                        "• [${f.severity.name}] ${f.summary}（$location）",
                        fontSize = 11.sp,
                        color = color,
                    )
                }
                if (findings.size > 6) {
                    Text(
                        "其余 ${findings.size - 6} 项可在安装前通过 plugin(action=\"audit\") 查看详情。",
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            } else if (report.ok) {
                Text(
                    "静态代码扫描未发现未声明域名、敏感路径或宿主机逃逸特征。",
                    fontSize = 12.sp,
                    color = StatusSuccess,
                )
            }

            audit?.aiReviewSummary?.takeIf(String::isNotBlank)?.let { aiNote ->
                HorizontalDivider()
                Text("AI 辅助安全审查摘要：", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text(aiNote, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }

            if (report.hasDataExport) {
                Text(
                    "含非密钥迁入数据 (`data_export.json`)，不会包含宿主凭据。",
                    fontSize = 12.sp,
                    color = StatusRunning,
                )
            }

            MiuixDialogActions(
                confirmText = if (audit?.hasBlockingFindings == true) "知晓高危风险并继续安装" else "确认安装",
                confirmEnabled = report.ok,
                destructive = audit?.hasBlockingFindings == true,
                onCancel = onDismiss,
                onConfirm = onConfirmInstall,
            )
        }
    }
}

@Composable
internal fun Plugin2AuditLogRowCard(entry: CapabilityAuditRecord) {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val statusColor = if (entry.allowed) StatusSuccess else StatusError
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                NexoSingleLineText(
                    "${entry.appName} · ${entry.method}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${fmt.format(Date(entry.timestamp))} · ${entry.capability} · ${entry.durationMs}ms · ${entry.detail}",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                if (entry.allowed) "允许" else "拦截",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = statusColor,
                modifier = Modifier
                    .clip(smoothShape(999.dp))
                    .background(statusColor.copy(alpha = 0.14f))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            )
        }
    }
}
