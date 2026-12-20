package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoOverlayBottomSheet as OverlayBottomSheet
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class ComposerSettingsPage { MODE, APPROVAL }

@Composable
internal fun AgentComposerSettingsSheet(
    show: Boolean,
    workflowMode: WorkflowMode,
    permissionMode: AgentPermissionMode,
    enabled: Boolean,
    onWorkflowModeChange: (WorkflowMode) -> Unit,
    onPermissionModeChange: (AgentPermissionMode) -> Unit,
    onOpenFullSettings: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var page by remember { mutableStateOf(ComposerSettingsPage.MODE) }
    OverlayBottomSheet(
        show = show,
        title = "会话设置",
        onDismissRequest = onDismiss,
        insideMargin = DpSize(0.dp, 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoFluidSegmentedTabs(
                tabs = listOf("运行模式", "审批权限"),
                selectedTabIndex = if (page == ComposerSettingsPage.MODE) 0 else 1,
                onTabSelected = { index ->
                    page = if (index == 0) ComposerSettingsPage.MODE else ComposerSettingsPage.APPROVAL
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (page == ComposerSettingsPage.MODE) "本次会话如何工作" else "执行到哪一步需要你确认",
                        style = MiuixTheme.textStyles.body1,
                    )
                    Text(
                        text = if (page == ComposerSettingsPage.MODE) {
                            "模式会随下一条消息一起保存"
                        } else {
                            "按所选审批方式执行当前任务"
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                ComposerCurrentBadge(
                    text = if (page == ComposerSettingsPage.MODE) workflowMode.initial else permissionMode.initial,
                )
            }

            if (page == ComposerSettingsPage.MODE) {
                listOf(WorkflowMode.SIMPLE, WorkflowMode.CHAT, WorkflowMode.PLAN).forEach { mode ->
                    ComposerSettingsOption(
                        initial = mode.initial,
                        title = mode.title,
                        summary = mode.summary,
                        selected = workflowMode == mode,
                        enabled = enabled,
                        onClick = { onWorkflowModeChange(mode) },
                    )
                }
                ComposerSettingsOption(initial = WorkflowMode.GOAL.initial, title = "持久目标",
                    summary = "独立保留目标、预算和恢复状态；使用普通执行方式推进",
                    selected = workflowMode == WorkflowMode.GOAL, enabled = enabled,
                    onClick = { onWorkflowModeChange(if (workflowMode == WorkflowMode.GOAL) WorkflowMode.CHAT else WorkflowMode.GOAL) })
            } else {
                AgentPermissionMode.entries.forEach { mode ->
                    ComposerSettingsOption(
                        initial = mode.initial,
                        title = mode.title,
                        summary = mode.summary,
                        selected = permissionMode == mode,
                        enabled = enabled,
                        onClick = { onPermissionModeChange(mode) },
                    )
                }
            }

            if (onOpenFullSettings != null) {
                Spacer(Modifier.height(2.dp))
                val fullSettingsInteraction = remember { MutableInteractionSource() }
                val fullSettingsPressed by fullSettingsInteraction.collectIsPressedAsState()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .nexoPressScale(fullSettingsInteraction, enabled = true, pressedScale = 0.97f, label = "composer-full-settings")
                        .nexoControlSurface(
                            cornerRadius = 16.dp,
                            elevated = false,
                            pressed = fullSettingsPressed,
                            shadowElevation = 0.dp,
                        )
                        .clickable(interactionSource = fullSettingsInteraction, indication = null, onClick = onOpenFullSettings)
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NexoSculptedIcon(
                        icon = NexoIcons.Settings,
                        contentDescription = null,
                        size = 18.dp,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "打开完整设置",
                        style = MiuixTheme.textStyles.body2,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "更多选项",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ComposerCurrentBadge(text: String) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .nexoControlSurface(
                cornerRadius = 12.dp,
                accent = MiuixTheme.colorScheme.primary,
                elevated = false,
                selected = true,
                shadowElevation = 0.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun ComposerSettingsOption(
    initial: String,
    title: String,
    summary: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.97f, label = "composer-opt-$title")
            .nexoControlSurface(
                cornerRadius = 18.dp,
                accent = scheme.primary,
                elevated = false,
                selected = selected,
                pressed = pressed && enabled,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .then(
                    if (selected) {
                        Modifier
                            .clip(smoothShape(12.dp))
                            .background(scheme.primary, smoothShape(12.dp))
                    } else {
                        Modifier.nexoControlSurface(cornerRadius = 12.dp, elevated = false, shadowElevation = 0.dp)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initial,
                style = MiuixTheme.textStyles.body1,
                color = if (selected) scheme.onPrimary else scheme.onSurface,
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = MiuixTheme.textStyles.body1)
            Text(
                text = summary,
                style = MiuixTheme.textStyles.footnote2,
                color = scheme.onSurfaceVariantSummary,
            )
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(smoothShape(11.dp))
                    .background(scheme.primary, smoothShape(11.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = NexoIcons.Check,
                    contentDescription = "已选择",
                    modifier = Modifier.size(14.dp),
                    tint = scheme.onPrimary,
                )
            }
        }
    }
}

internal val WorkflowMode.initial: String
    get() = when (this) {
        WorkflowMode.SIMPLE -> "S"
        WorkflowMode.CHAT -> "C"
        WorkflowMode.PLAN -> "P"
        WorkflowMode.GOAL -> "G"
    }

internal val WorkflowMode.title: String
    get() = when (this) {
        WorkflowMode.SIMPLE -> "简单模式"
        WorkflowMode.CHAT -> "普通会话"
        WorkflowMode.PLAN -> "计划模式"
        WorkflowMode.GOAL -> "持久目标"
    }

private val WorkflowMode.summary: String
    get() = when (this) {
        WorkflowMode.SIMPLE -> "纯聊天，不暴露也不调用任何工具，响应更快更省消耗"
        WorkflowMode.CHAT -> "直接交流与执行，使用当前对话节奏"
        WorkflowMode.PLAN -> "先列清单，再按步骤执行和核对进度"
        WorkflowMode.GOAL -> "按验收条件持续推进，卡住时说明原因"
    }

internal val AgentPermissionMode.initial: String
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> "F"
        AgentPermissionMode.SMART_APPROVAL -> "S"
        AgentPermissionMode.MANUAL_APPROVAL -> "M"
    }

private val AgentPermissionMode.title: String
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> "完全访问"
        AgentPermissionMode.SMART_APPROVAL -> "智能审批"
        AgentPermissionMode.MANUAL_APPROVAL -> "手动审批"
    }

private val AgentPermissionMode.summary: String
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> "本地已授权任务自动执行；四条安全红线（支付转账、批量不可逆删除、未授权对外发信发帖、私密数据外发）始终当面确认"
        AgentPermissionMode.SMART_APPROVAL -> "本地确定性规则结合真实点击偏好自动放行常规操作；高风险与四条安全红线需当面确认"
        AgentPermissionMode.MANUAL_APPROVAL -> "写入、高风险、外部交互及四条安全红线均需由你确认（支持仅本次或本次任务允许）"
    }
