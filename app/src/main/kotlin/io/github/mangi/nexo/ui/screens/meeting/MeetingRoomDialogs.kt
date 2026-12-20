package io.github.mangi.nexo.ui.screens.meeting

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.fork.meeting.MeetingMessageEntity
import io.github.mangi.nexo.fork.meeting.MeetingModelOption
import io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity
import io.github.mangi.nexo.fork.meeting.MeetingProfileOption
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomUiState
import io.github.mangi.nexo.fork.meeting.MeetingTaskEntity
import io.github.mangi.nexo.fork.meeting.MeetingTaskStatus
import io.github.mangi.nexo.ui.components.AgentIdentityAvatar
import io.github.mangi.nexo.ui.components.AgentIdentityPalette
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
internal fun MeetingRoomManagementDialog(
    roomTitle: String,
    onEditRoom: () -> Unit,
    onStartNewWorkflowRound: (() -> Unit)? = null,
    onExport: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    NexoSettingsTheme {
        WindowDialog(show = true, title = roomTitle, onDismissRequest = onDismiss) {
            NexoSettingsCard {
                NexoSettingsArrowPreference(
                    title = "编辑会议室",
                    summary = "修改名称、切换协作流程、增减成员、更换模型与主持人",
                    startAction = { MeetingManageActionIcon(NexoIcons.Edit, MiuixTheme.colorScheme.primary) },
                    onClick = onEditRoom,
                )
                if (onStartNewWorkflowRound != null) {
                    NexoSettingsArrowPreference(
                        title = "开启新一轮工作流",
                        summary = "下一条消息将按完整协作阶段重新执行",
                        startAction = { MeetingManageActionIcon(NexoIcons.PlayArrow, StatusSuccess) },
                        onClick = onStartNewWorkflowRound,
                    )
                }
                NexoSettingsArrowPreference(
                    title = "会议室参数设置",
                    startAction = { MeetingManageActionIcon(NexoIcons.Settings, MiuixTheme.colorScheme.primary) },
                    onClick = onOpenSettings,
                )
                NexoSettingsArrowPreference(
                    title = "导出完整会议记录",
                    startAction = { MeetingManageActionIcon(NexoIcons.Download, StatusSuccess) },
                    onClick = onExport,
                )
            }
        }
    }
}

@Composable
private fun MeetingManageActionIcon(
    icon: ImageVector,
    tint: Color,
) {
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
}

@Composable
internal fun MeetingRoomRenameDialog(
    roomId: String,
    currentTitle: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by rememberSaveable(roomId) { mutableStateOf(currentTitle) }
    WindowDialog(
        show = true,
        title = "重命名会议室",
        onDismissRequest = onDismiss,
    ) {
        Column {
            TextField(
                value = title,
                onValueChange = { title = it.take(120) },
                label = "会议室名称",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            MiuixDialogActions(
                confirmText = "保存",
                confirmEnabled = title.isNotBlank(),
                onCancel = onDismiss,
                onConfirm = {
                    val normalized = title.trim()
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                MeetingRepository.renameRoom(context, roomId, normalized)
                            }
                        }.onSuccess {
                            onDismiss()
                        }.onFailure { error ->
                            NexoNotice.show(
                                context,
                                "重命名失败：${error.message ?: "未知错误"}",
                                NexoNotice.LONG,
                            )
                        }
                    }
                },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@Composable
internal fun MeetingRoomDeleteDialog(
    roomId: String,
    roomTitle: String,
    onDismiss: () -> Unit,
    onDeleted: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    WindowDialog(
        show = true,
        title = "删除“$roomTitle”？",
        summary = "会议室的全部消息、Agent 任务和事件记录都会被删除，此操作无法撤销。建议先导出记录。",
        onDismissRequest = onDismiss,
    ) {
        MiuixDialogActions(
            confirmText = "删除",
            onCancel = onDismiss,
            onConfirm = {
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            MeetingRepository.deleteRoom(context, roomId)
                        }
                    }.onSuccess {
                        onDeleted()
                    }.onFailure { error ->
                        NexoNotice.show(
                            context,
                            "删除失败：${error.message ?: "未知错误"}",
                            NexoNotice.LONG,
                        )
                    }
                }
            },
        )
    }
}

@Composable
internal fun MeetingAssignmentsDialog(
    state: MeetingRoomUiState,
    onOpenResult: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val participantsByProfile = remember(state.participants) { state.participants.associateBy { it.profileName } }
    val messageIds = remember(state.messages) { state.messages.mapTo(hashSetOf()) { it.id } }
    WindowDialog(show = true, title = stringResource(R.string.meeting_assignments), onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().heightIn(max = 500.dp)) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(state.latestRoundTasks, key = { it.id }) { task ->
                    val participant = participantsByProfile[task.participantProfile]
                    val name = participant?.displayName ?: task.participantProfile
                    val status = when (task.status) {
                        MeetingTaskStatus.QUEUED -> "排队中"
                        MeetingTaskStatus.RUNNING -> "执行中"
                        MeetingTaskStatus.COMPLETED -> "已完成"
                        MeetingTaskStatus.FAILED -> "执行失败"
                        MeetingTaskStatus.CANCELLED -> "已取消"
                        else -> task.status
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("$name · $status", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
                        Text(
                            task.instruction.ifBlank { stringResource(R.string.meeting_no_instruction) },
                            style = MiuixTheme.textStyles.footnote1,
                        )
                        task.errorMessage?.takeIf(String::isNotBlank)?.let {
                            Text(it, color = MiuixTheme.colorScheme.error, style = MiuixTheme.textStyles.footnote1)
                        }
                        task.resultMessageId?.takeIf { id -> id in messageIds }?.let { id ->
                            TextButton(text = stringResource(R.string.meeting_open_result), onClick = { onOpenResult(id) })
                        }
                    }
                }
            }
            TextButton(text = stringResource(R.string.action_cancel), onClick = onDismiss)
        }
    }
}

@Composable
internal fun MeetingParticipantDialog(
    participant: MeetingParticipantEntity,
    modelLabel: String,
    task: MeetingTaskEntity?,
    latestActivity: MeetingMessageEntity?,
    roomStatus: String,
    waiting: Boolean,
    onMention: (() -> Unit)?,
    onDismiss: () -> Unit,
    onRetryParticipant: (() -> Unit)? = null,
) {
    WindowDialog(
        show = true,
        title = participant.displayName,
        onDismissRequest = onDismiss,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MeetingAgentAvatar(
                        participant.displayName,
                        participant.profileName,
                        task,
                        roomStatus,
                        isHost = participant.isHost,
                        enabled = participant.enabled,
                        waiting = waiting,
                        size = 42.dp,
                    )
                    Column {
                        Text(participant.displayName, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (participant.isHost) "主持人" else "会议参与者",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                ParticipantDetailRow("Profile", "@${participant.profileName}")
                ParticipantDetailRow("模型", modelLabel)
                ParticipantDetailRow("执行进程", participantProcessLabel(participant, task, roomStatus, waiting))
                if (!participant.enabled) {
                    ParticipantDetailRow("状态", "已停用，不接收新任务；历史进程仍保留")
                }
                task?.let { currentTask ->
                    ParticipantDetailRow("本轮指令", currentTask.instruction.take(6_000))
                    currentTask.errorMessage?.takeIf(String::isNotBlank)?.let { error ->
                        ParticipantDetailRow("错误", error)
                    }
                }
                latestActivity?.content?.takeIf(String::isNotBlank)?.let { output ->
                    ParticipantDetailRow(
                        if (participant.isHost) "最新汇总" else "最新结果",
                        output.take(8_000),
                    )
                }
                if (participant.profileSummary.isNotBlank()) {
                    ParticipantDetailRow("职责", participant.profileSummary)
                }
            }
            NexoEqualButtonRow(
                actions = buildList {
                    if (onRetryParticipant != null) {
                        add(NexoDialogActionSpec(text = "重试该成员", onClick = onRetryParticipant, primary = true))
                    }
                    add(
                        NexoDialogActionSpec(
                            text = if (onMention == null) "当前已停用" else "加入 @ 指令",
                            onClick = onMention ?: {},
                            enabled = onMention != null,
                        ),
                    )
                    add(NexoDialogActionSpec(text = "关闭", onClick = onDismiss))
                },
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

@Composable
internal fun ParticipantDetailRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        SelectionContainer {
            Text(
                text = value,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
}

internal fun MeetingParticipantEntity.modelDisplayLabel(providers: List<ProviderSetting>): String {
    val modelId = modelId?.trim().orEmpty()
    if (modelId.isEmpty()) return "自动选择 · Profile → 全局 Subagent → 主模型"
    val provider = if (providerId != null) {
        providers.firstOrNull { it.id == providerId }
    } else {
        providers.firstOrNull { candidate -> candidate.models.any { it.id == modelId } }
    }
    val model = provider?.models?.firstOrNull { it.id == modelId }
    return when {
        provider != null && model != null -> "${provider.name} · ${model.displayName.ifBlank { model.modelId }}"
        providerId == null -> providers.firstNotNullOfOrNull { candidate ->
            candidate.models.firstOrNull { it.id == modelId }?.let { "${candidate.name} · ${it.displayName.ifBlank { it.modelId }}" }
        } ?: modelId
        else -> "指定模型当前不可用 · $modelId"
    }
}

@Composable
internal fun EditorSectionHeading(
    title: String,
    subtitle: String? = null,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.headline2,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        if (action != null) {
            Spacer(Modifier.width(8.dp))
            NexoCompactAction(action, onClick = onAction)
        }
    }
}

@Composable
internal fun EditorProfileRow(profile: MeetingProfileOption, isSelected: Boolean, onToggle: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.98f, label = "edit-profile-${profile.name}")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                accent = MiuixTheme.colorScheme.primary,
                elevated = false,
                selected = isSelected,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AgentIdentityAvatar(
            displayName = profile.displayName,
            seed = profile.name,
            size = 30.dp,
            icon = null,
            singleInitial = true,
            palette = AgentIdentityPalette.MeetingVivid,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = profile.displayName,
                style = MiuixTheme.textStyles.body2,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            if (profile.summary.isNotBlank()) {
                Text(
                    text = profile.summary,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Checkbox(state = ToggleableState(isSelected), onClick = onToggle)
    }
}

@Composable
internal fun EditorModelRow(
    label: String,
    selected: MeetingModelOption?,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.98f, label = "edit-model-$label")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                elevated = false,
                selected = false,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            NexoSingleLineText(
                text = selected?.let { "指定 · ${it.label}" } ?: "自动选择 · Profile / 全局默认",
                style = MiuixTheme.textStyles.footnote2,
                color = if (selected == null) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.primary,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(R.string.meeting_room_change_model),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            NexoSculptedIcon(
                icon = NexoIcons.ChevronRight,
                contentDescription = null,
                size = 17.dp,
                tint = MiuixTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
internal fun EditorPresetRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.98f, label = "edit-preset-$title")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                accent = MiuixTheme.colorScheme.primary,
                elevated = false,
                selected = selected,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body2,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (selected) {
            NexoSculptedIcon(
                icon = NexoIcons.Check,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary,
                size = 18.dp,
            )
        }
    }
}

@Composable
internal fun EditorInlineNotice(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier
            .fillMaxWidth()
            .nexoGlassSurface(cornerRadius = 15.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    )
}
