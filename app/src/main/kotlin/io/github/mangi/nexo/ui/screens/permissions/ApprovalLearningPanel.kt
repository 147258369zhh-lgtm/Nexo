package io.github.mangi.nexo.ui.screens.permissions

import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceRecord
import io.github.mangi.nexo.agent.overlay.toolDisplayName
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val APPROVAL_VALIDITY_DAY_OPTIONS: List<Int> = listOf(1, 7, 30)

private const val INITIAL_VISIBLE_PREFERENCES = 3
private const val EXPANDED_VISIBLE_CAP = 30

internal fun validityDaysToOptionIndex(days: Int): Int =
    APPROVAL_VALIDITY_DAY_OPTIONS.indexOf(days).takeIf { it >= 0 } ?: 1

internal fun optionIndexToValidityDays(index: Int): Int =
    APPROVAL_VALIDITY_DAY_OPTIONS.getOrElse(index) { 7 }

private val EXTRA_TOOL_LABELS: Map<String, String> = mapOf(
    "delete_file" to "删除文件",
    "copy_file" to "复制文件",
    "move_file" to "移动文件",
    "make_directory" to "新建文件夹",
    "deliver_file" to "发送文件",
    "read_image" to "读取图片",
    "file_sha256" to "校验文件",
    "download_media" to "下载媒体",
    "cloud_document" to "云端文档",
    "cloud_media" to "云端媒体",
    "voice_synthesize" to "语音合成",
    "schedule_create" to "创建定时任务",
    "schedule_list" to "查看定时任务",
    "schedule_pause" to "暂停定时任务",
    "schedule_delete" to "删除定时任务",
    "automation_manage" to "管理自动化",
    "nexo_control" to "应用内控制",
    "plugin" to "运行插件",
    "connector_call" to "调用连接器",
    "goal_manage" to "管理目标",
    "plan_manage" to "管理计划",
    "notepad_manage" to "管理便签",
    "character_memory_get" to "读取角色记忆",
    "character_memory_write" to "写入角色记忆",
    "project_workspace_status" to "工作区状态",
    "project_workspace_publish" to "发布工作区",
)

internal fun approvalToolLabel(resources: Resources, rawTool: String): String {
    val cleanId = rawTool.removePrefix("runtime_tool:").trim()
    if (cleanId.isEmpty()) return "未知操作"
    val fromCatalog = toolDisplayName(resources, cleanId)
    if (fromCatalog != cleanId) return fromCatalog
    EXTRA_TOOL_LABELS[cleanId]?.let { return it }
    if (cleanId.startsWith("plugin__")) return "插件操作"
    return cleanId
}

private fun formatCompactRemaining(remainingMs: Long): String {
    if (remainingMs <= 0L) return "已到期"
    val hours = remainingMs / (60L * 60L * 1000L)
    if (hours < 1L) return "剩余不足 1 小时"
    if (hours < 24L) return "剩余 ${hours} 小时"
    val days = (hours + 23L) / 24L
    return "剩余 ${days} 天"
}

/** Repository-backed management stays on the existing permissions approval page. */
@Composable
internal fun ApprovalLearningPanel() {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val store = remember(appContext) { ApprovalLearningStore(appContext) }
    val coroutineScope = rememberCoroutineScope()
    val revision by ApprovalLearningStore.changes.collectAsStateWithLifecycle()
    var enabled by remember { mutableStateOf(true) }
    var days by remember { mutableIntStateOf(7) }
    var preferences by remember { mutableStateOf(emptyList<ApprovalPreferenceRecord>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var expandedAll by rememberSaveable { mutableStateOf(false) }
    var pendingRevokeTarget by remember { mutableStateOf<ApprovalPreferenceRecord?>(null) }

    val validityLabels = remember { APPROVAL_VALIDITY_DAY_OPTIONS.map { "${it} 天" } }

    LaunchedEffect(revision) {
        withContext(Dispatchers.IO) { runCatching { Triple(store.learningEnabled(), store.validityDays(), store.list()) } }
            .onSuccess {
                enabled = it.first
                days = it.second
                preferences = it.third
            }
            .onFailure { error = "审批偏好暂时无法读取；不会使用未验证的偏好" }
    }

    fun mutate(action: () -> Unit) {
        coroutineScope.launch {
            error = withContext(Dispatchers.IO) {
                runCatching(action).exceptionOrNull()?.let { "审批偏好未保存，请重试" }
            }
        }
    }

    val nowMs = System.currentTimeMillis()
    val visibleLimit = if (expandedAll) EXPANDED_VISIBLE_CAP else INITIAL_VISIBLE_PREFERENCES
    val visiblePreferences = preferences.take(visibleLimit)

    NexoSettingsSectionTitle("审批偏好")
    NexoSettingsGroup {
        Column {
            SwitchPreference(
                title = "学习真实批准偏好",
                checked = enabled,
                summary = "满 3 次自动放行 · 红线除外",
                onCheckedChange = { next -> mutate { store.setLearningEnabledFromUi(next) } },
            )
            NexoSettingsDropdownPreference(
                title = "偏好有效期",
                items = validityLabels,
                selectedIndex = validityDaysToOptionIndex(days),
                onSelectedIndexChange = { index ->
                    val nextDays = optionIndexToValidityDays(index)
                    if (nextDays != days) {
                        mutate { store.setValidityDaysFromUi(nextDays) }
                    }
                },
            )
            error?.let {
                Text(
                    text = it,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    color = MiuixTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (preferences.isEmpty()) {
                Text(
                    text = "暂无已学习记录",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            visiblePreferences.forEach { preference ->
                val expired = preference.expiresAt <= nowMs
                val (statusLabel, statusTone) = when {
                    preference.revoked -> "已撤销" to NexoStatusTone.Neutral
                    expired -> "已到期" to NexoStatusTone.Neutral
                    preference.refusals > 0 -> "需确认" to NexoStatusTone.Warning
                    preference.isCandidate -> "自动放行" to NexoStatusTone.Positive
                    else -> "记录中" to NexoStatusTone.Neutral
                }
                val label = remember(preference.tool) {
                    approvalToolLabel(context.resources, preference.tool)
                }
                val summary = buildList {
                    add("批准 ${preference.approvals} 次")
                    if (preference.refusals > 0) add("拒绝 ${preference.refusals} 次")
                    if (!preference.revoked && !expired) add(formatCompactRemaining(preference.expiresAt - nowMs))
                }.joinToString(" · ")
                ArrowPreference(
                    title = label,
                    summary = summary,
                    endActions = {
                        NexoStatusPill(text = statusLabel, tone = statusTone)
                    },
                    onClick = { pendingRevokeTarget = preference },
                )
            }
            if (preferences.size > INITIAL_VISIBLE_PREFERENCES) {
                ArrowPreference(
                    title = if (expandedAll) "收起偏好记录" else "查看全部 ${preferences.size} 条记录",
                    onClick = { expandedAll = !expandedAll },
                )
            }
        }
    }

    pendingRevokeTarget?.let { target ->
        val targetLabel = remember(target.tool) {
            approvalToolLabel(context.resources, target.tool)
        }
        NexoWindowDialog(
            show = true,
            title = "撤销此审批偏好？",
            summary = "撤销后「$targetLabel」下次需重新确认",
            onDismissRequest = { pendingRevokeTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = "确认撤销",
                cancelText = "取消",
                destructive = true,
                onCancel = { pendingRevokeTarget = null },
                onConfirm = {
                    val key = target.key
                    pendingRevokeTarget = null
                    mutate { store.revokeFromUi(key) }
                },
            )
        }
    }
}
