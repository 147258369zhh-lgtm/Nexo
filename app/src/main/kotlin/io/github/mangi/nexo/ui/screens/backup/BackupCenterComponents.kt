package io.github.mangi.nexo.ui.screens.backup

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.repository.AutoBackupSchedule
import io.github.mangi.nexo.data.repository.AutoBackupSettings
import io.github.mangi.nexo.data.repository.NexoBackupProgress
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.BackupScanReport
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.text.DateFormat
import java.text.NumberFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun formatBackupExportResult(
    summary: NexoBackupSummary,
    scanReport: BackupScanReport? = null,
): String {
    val parts = buildList {
        add("导出成功")
        summary.selectedModules.size.takeIf { it > 0 }?.let { add("$it 个模块") }
        add("${summary.conversationCount} 个会话")
        add("${summary.providerCount} 个服务商")
        appendConnectorAndPluginSummary(summary, scanReport)
    }
    return parts.joinToString(" · ")
}

internal fun formatBackupInspectMetrics(
    summary: NexoBackupSummary,
): String {
    val parts = buildList {
        add("${summary.conversationCount} 个会话")
        add("${summary.messageCount} 条消息")
        add("${summary.providerCount} 个服务商")
        appendConnectorAndPluginSummary(summary, scanReport = null)
    }
    return parts.joinToString(" · ")
}

internal fun formatBackupImportResult(
    summary: NexoBackupSummary,
): String {
    if (summary.restartRequired) return "备份已校验并暂存，请重启完成恢复"
    val parts = buildList {
        add("恢复完成")
        add("${summary.conversationCount} 个会话")
        add("${summary.providerCount} 个服务商")
        appendConnectorAndPluginSummary(summary, scanReport = null)
    }
    return parts.joinToString(" · ")
}

private fun MutableList<String>.appendConnectorAndPluginSummary(
    summary: NexoBackupSummary,
    scanReport: BackupScanReport?,
) {
    val pluginCount = summary.moduleItemCounts[BackupModuleId.NEXO_PLUGINS]
        ?: scanReport?.module(BackupModuleId.NEXO_PLUGINS)?.itemCount
    if (BackupModuleId.NEXO_PLUGINS in summary.selectedModules || (pluginCount ?: 0) > 0) {
        add("${pluginCount ?: 0} 个插件")
    }
    val skillsMcpSelected = BackupModuleId.SKILLS_AND_MCP in summary.selectedModules
    val skillsMcpCount = summary.moduleItemCounts[BackupModuleId.SKILLS_AND_MCP]
    val scanDetail = scanReport?.module(BackupModuleId.SKILLS_AND_MCP)?.detail?.takeIf(String::isNotBlank)
    when {
        skillsMcpSelected && scanDetail != null -> add(scanDetail)
        skillsMcpSelected || (skillsMcpCount ?: 0) > 0 ->
            add("Skill/MCP/连接器/邮箱/网盘 ${skillsMcpCount ?: 0} 项")
    }
}

@Composable
internal fun EtaMigrationGuideCard(
    onOpenImport: () -> Unit,
    enabled: Boolean,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(
        Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
        colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NexoIconTile(NexoIcons.DriveFileMove, tone = NexoIconTone.SYSTEM, size = 34.dp, glyphSize = 18.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "从 Eta 迁移",
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "支持导入旧版 Eta 加密迁移包",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            NexoCompactAction(
                text = "导入",
                enabled = enabled,
                onClick = onOpenImport,
            )
        }
    }
}

@Composable
internal fun BackupProgressBanner(context: Context, progress: NexoBackupProgress, onCancel: () -> Unit) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val size = if (progress.bytes > 0) {
        Formatter.formatShortFileSize(context, progress.bytes) +
            (progress.totalBytes?.let { " / ${Formatter.formatShortFileSize(context, it)}" } ?: "")
    } else null
    val summary = listOfNotNull(
        progress.files.takeIf { it > 0 }?.let { "已处理 $it 项" },
        progress.records.takeIf { it > 0 }?.let { "已写入 ${NumberFormat.getIntegerInstance().format(it)} 条记录" },
        size,
    ).joinToString(" · ").ifBlank { backupPhaseDetail(progress.phase) }
    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            InfiniteProgressIndicator(size = 22.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    backupPhaseLabel(progress.phase),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    summary,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            NexoCompactAction(text = "取消", onClick = onCancel)
        }
    }
}

@Composable
internal fun BackupActionTile(
    title: String,
    caption: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    @Suppress("UNUSED_PARAMETER") tone: NexoIconTone,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier, colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NexoCompactAction(text = title, icon = icon, enabled = enabled, onClick = onClick, modifier = Modifier.fillMaxWidth())
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            ) {
                if (busy) InfiniteProgressIndicator(size = 14.dp)
                Text(
                    caption,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun BackupGroup(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tone: NexoIconTone,
    status: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(
        Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
        colors = CardDefaults.defaultColors(colors.surfaceContainer, colors.onSurface),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(icon, tone = tone, size = 34.dp, glyphSize = 18.dp)
                Text(
                    title,
                    Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                NexoStatusPill(status)
            }
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), content = content)
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun BackupOverviewCard(
    auto: AutoBackupSettings,
    autoStatus: String,
    autoEncrypted: Boolean,
    autoPasswordRequired: Boolean,
    lastSuccess: Long,
    directoryGranted: Boolean,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val configured = auto.tree.isNotBlank()
    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NexoIconTile(NexoIcons.Backup, tone = NexoIconTone.DATA, size = 42.dp, glyphSize = 22.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("自动备份", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (configured) "每 ${auto.days} 天 · ${auto.hour.toString().padStart(2, '0')}:00" else "待选择备份目录",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                NexoStatusPill(
                    text = when {
                        configured && !directoryGranted -> "授权失效"
                        auto.enabled && configured -> "已启用"
                        configured -> "已配置"
                        else -> "待配置"
                    },
                    tone = when {
                        configured && !directoryGranted -> NexoStatusTone.Danger
                        auto.enabled && configured -> NexoStatusTone.Positive
                        else -> NexoStatusTone.Neutral
                    },
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TagChip(backupDirectoryLabel(auto.tree), if (configured) TagChipTone.Emphasized else TagChipTone.Normal)
                TagChip("${auto.options.selectedModules.size} 个模块")
                if (autoEncrypted) TagChip("已加密") else if (autoPasswordRequired) TagChip("待设密码", TagChipTone.Emphasized)
                if (auto.chargingOnly) TagChip("仅充电")
                if (auto.unmeteredOnly) TagChip("非计费网络")
            }
            if (autoStatus.isNotBlank()) {
                Text(autoStatus, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            if (lastSuccess > 0) {
                Text(
                    "上次成功：${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(lastSuccess))}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (auto.enabled && directoryGranted) {
                val now = ZonedDateTime.now()
                val next = if (AutoBackupSchedule.isOverdue(auto, lastSuccess, now)) "等待系统安排" else {
                    AutoBackupSchedule.nextAttempt(auto, lastSuccess, now).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                }
                Text("预计下次：$next", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
    }
}

internal fun backupDirectoryGrantValid(context: Context, tree: String): Boolean {
    if (tree.isBlank()) return false
    val uri = Uri.parse(tree)
    return context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }
}

@Composable
internal fun BackupStatusBanner(status: String) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val kind = backupStatusKind(status)
    val tone = when (kind) {
        BackupStatusKind.ERROR -> NexoStatusTone.Danger
        BackupStatusKind.SUCCESS -> NexoStatusTone.Positive
        BackupStatusKind.PENDING, BackupStatusKind.CANCELED -> NexoStatusTone.Neutral
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        NexoStatusPill(
            text = when (kind) {
                BackupStatusKind.ERROR -> "未完成"
                BackupStatusKind.SUCCESS -> "已完成"
                BackupStatusKind.CANCELED -> "已取消"
                BackupStatusKind.PENDING -> "处理中"
            },
            tone = tone,
        )
        Text(status, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.weight(1f))
    }
}

internal enum class BackupStatusKind { SUCCESS, ERROR, CANCELED, PENDING }

internal fun backupStatusKind(status: String): BackupStatusKind = when {
    status.contains("已取消") -> BackupStatusKind.CANCELED
    listOf("失败", "错误", "无法", "无效", "不通过", "未通过", "未完成", "回退", "中断", "不可用").any(status::contains) -> BackupStatusKind.ERROR
    status.contains("暂存") || status.contains("待重启") -> BackupStatusKind.PENDING
    status.contains("成功") || status.contains("完成") || status.contains("已恢复") -> BackupStatusKind.SUCCESS
    else -> BackupStatusKind.PENDING
}

internal fun isBackupStatusPositive(status: String): Boolean = backupStatusKind(status) == BackupStatusKind.SUCCESS

internal fun backupDirectoryLabel(tree: String): String {
    if (tree.isBlank()) return "选择可写文件夹后启用自动备份"
    val documentId = runCatching { Uri.parse(tree).lastPathSegment.orEmpty() }.getOrDefault("")
    return documentId.substringAfter(':', documentId).trim('/').split('/').filter(String::isNotBlank)
        .joinToString(" / ").ifBlank { "已选择备份文件夹" }
}

internal fun isExportOperation(operation: BackupOperation?): Boolean = operation == BackupOperation.EXPORT

internal fun isImportOperation(operation: BackupOperation?): Boolean =
    operation == BackupOperation.IMPORT || operation == BackupOperation.INSPECT

@Composable
internal fun PasswordInput(value: String, change: (String) -> Unit, required: Boolean = false) {
    TextField(
        value = value,
        onValueChange = change,
        label = if (required) "备份密码" else "密码（可选）",
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
    )
}

internal fun backupPhaseDetail(phase: String): String = when (phase) {
    "checking_runtime" -> "正在确认没有运行中的任务，避免产生不一致备份"
    "checkpoint_databases" -> "正在准备一致性数据库逻辑快照"
    "prepare_export", "stage_export" -> "正在准备所选模块的逻辑数据与配置"
    "export_conversations" -> "正在写入会话列表"
    "export_messages" -> "正在写入消息与分支记录"
    "export_checkpoints" -> "正在写入上下文检查点"
    "export_roleplay" -> "正在写入角色与消息来源"
    "logical_snapshot", "validate_logical_data" -> "正在生成并校验可跨机恢复的逻辑快照"
    "private_data" -> "正在打包所选模块的用户文件（自动跳过 Linux 镜像与模型权重）"
    "portable_secrets" -> "正在内存中加密打包登录与连接凭据"
    "manifest", "verify_manifest", "verify_file" -> "正在计算 SHA-256 校验值，确保文件完整"
    "validate_database" -> "正在检查数据库架构版本与完整性"
    "copy_document" -> "打包完成，正在写入目标位置"
    "copy_export" -> "正在写入兼容备份数据"
    "export_complete" -> "备份数据已经生成，正在完成文件写入"
    "extract", "read_document" -> "正在把备份读取到暂存空间"
    "safety_snapshot" -> "正在保存恢复前的安全快照"
    "stage_restore" -> "正在暂存已校验的恢复数据"
    else -> "操作仍在进行；可取消后重新选择范围"
}

internal fun backupPhaseLabel(phase: String): String = when (phase) {
    "checking_runtime" -> "检查运行中的任务"
    "checkpoint_databases" -> "准备数据库快照"
    "prepare_export", "stage_export" -> "准备导出数据"
    "export_conversations" -> "打包会话"
    "export_messages" -> "打包消息"
    "export_checkpoints" -> "打包上下文"
    "export_roleplay" -> "打包角色数据"
    "logical_snapshot", "validate_logical_data" -> "校验逻辑快照"
    "private_data" -> "打包模块资源"
    "portable_secrets" -> "加密迁移凭据"
    "manifest", "verify_manifest", "verify_file" -> "校验备份文件"
    "validate_database" -> "检查数据库版本"
    "copy_document" -> "写入目标文件"
    "copy_export" -> "写入兼容数据"
    "export_complete" -> "完成导出"
    "extract", "read_document" -> "读取并解包备份"
    "read_document" -> "读取所选文件"
    "safety_snapshot" -> "保存恢复前的安全快照"
    "stage_restore" -> "暂存恢复数据"
    "inspect_complete" -> "校验完成"
    else -> when {
        phase.startsWith("read_") -> "读取备份记录"
        phase.startsWith("restore_") || phase.startsWith("clear_") || phase.startsWith("activate_") -> "恢复数据与配置"
        phase.startsWith("validate_") -> "校验数据关联"
        else -> "正在处理备份"
    }
}
