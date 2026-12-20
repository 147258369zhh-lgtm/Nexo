package io.github.mangi.nexo.ui.screens.meeting

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.fork.meeting.MeetingMessageEntity
import io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity
import io.github.mangi.nexo.fork.meeting.MeetingRoomStatus
import io.github.mangi.nexo.fork.meeting.MeetingTaskEntity
import io.github.mangi.nexo.fork.meeting.MeetingTaskStatus
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.AgentIdentityAvatar
import io.github.mangi.nexo.ui.components.AgentIdentityPalette
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun MeetingAgentAvatar(
    displayName: String,
    identity: String,
    task: MeetingTaskEntity?,
    roomStatus: String,
    isHost: Boolean = false,
    enabled: Boolean = true,
    waiting: Boolean = false,
    selected: Boolean = false,
    size: Dp,
) {
    val statusColor = if (!enabled) Color(0xFF8A9299) else if (waiting) Color(0xFFF28C18) else meetingProcessColor(task, roomStatus, isHost)
    val statusDescription = if (!enabled) "已停用" else if (waiting) "等待处理" else meetingProcessLabel(task, roomStatus, isHost)
    AgentIdentityAvatar(
        displayName = displayName,
        seed = identity,
        size = size,
        icon = null,
        singleInitial = true,
        statusColor = statusColor,
        statusDescription = statusDescription,
        selected = selected,
        palette = AgentIdentityPalette.MeetingVivid,
    )
}

@Composable
internal fun MeetingStatusDot(status: String) {
    val running = status == MeetingRoomStatus.RUNNING && io.github.zhh_lgtm.nexo.ui.foundation.rememberIsForegroundAnimationActive()
    val alpha = if (running) rememberInfiniteTransition(label = "meeting_status").animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 760),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "meeting_status_alpha",
    ) else null
    val color = when (status) {
        MeetingRoomStatus.FAILED -> MiuixTheme.colorScheme.error
        MeetingRoomStatus.RUNNING -> MiuixTheme.colorScheme.primary
        MeetingRoomStatus.WAITING_FOR_USER -> MiuixTheme.colorScheme.onTertiaryContainer
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    Box(
        modifier = Modifier
            .size(8.dp)
            .graphicsLayer { this.alpha = alpha?.value ?: 1f }
            .squircleSurface(color, 8.dp),
    )
}

@Composable
internal fun MeetingStatusBadge(status: String) {
    val themeTokens = LocalNexoThemeTokens.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .padding(end = 8.dp)
            .clip(shape)
            .background(themeTokens.surface.nestedWell)
            .border(themeTokens.border.hairlineWidth, themeTokens.border.hairlineColor, shape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MeetingStatusDot(status)
        Text(
            text = meetingStatusLabel(status),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

internal fun participantProcessLabel(
    participant: MeetingParticipantEntity,
    task: MeetingTaskEntity?,
    roomStatus: String,
    waiting: Boolean,
): String = when {
    !participant.enabled -> "已停用"
    waiting -> "等待处理"
    else -> when (task?.status) {
        MeetingTaskStatus.QUEUED -> "排队等待执行"
        MeetingTaskStatus.RUNNING -> "正在独立执行"
        MeetingTaskStatus.COMPLETED -> "本轮任务已完成"
        MeetingTaskStatus.FAILED -> "本轮任务失败"
        MeetingTaskStatus.CANCELLED -> "本轮任务已取消"
        else -> when {
            participant.isHost && roomStatus == MeetingRoomStatus.RUNNING -> "正在监督并协调本轮"
            participant.isHost && roomStatus == MeetingRoomStatus.FAILED -> "主持人进程已中断"
            participant.isHost -> "等待下一轮，持续监督"
            else -> "本轮尚未分派任务"
        }
    }
}

internal fun participantProcessPreview(
    participant: MeetingParticipantEntity,
    task: MeetingTaskEntity?,
    activity: MeetingMessageEntity?,
): String {
    val value = when {
        !participant.enabled -> "该 Agent 已停用，不再参与新任务；历史进程仍可查看"
        task?.status == MeetingTaskStatus.FAILED -> task.errorMessage
        activity?.content?.isNotBlank() == true -> activity.content
        task?.instruction?.isNotBlank() == true -> task.instruction
        else -> participant.profileSummary
    }.orEmpty()
    return value.replace(Regex("\\s+"), " ").trim().ifBlank {
        if (participant.isHost) "负责选择参与者、监督并行任务并汇总结果" else "等待任务分派"
    }
}

internal fun meetingProcessLabel(
    task: MeetingTaskEntity?,
    roomStatus: String,
    isHost: Boolean = false,
): String = when (task?.status) {
    MeetingTaskStatus.COMPLETED -> "已完成"
    MeetingTaskStatus.FAILED -> "执行失败"
    MeetingTaskStatus.CANCELLED -> "已取消"
    MeetingTaskStatus.QUEUED -> "排队中"
    MeetingTaskStatus.RUNNING -> "执行中"
    else -> when {
        isHost && roomStatus == MeetingRoomStatus.FAILED -> "主持人进程已中断"
        isHost && roomStatus == MeetingRoomStatus.RUNNING -> "主持人正在协调"
        else -> "空闲"
    }
}

internal fun meetingProcessColor(
    task: MeetingTaskEntity?,
    roomStatus: String,
    isHost: Boolean = false,
): Color = when (task?.status) {
    MeetingTaskStatus.COMPLETED -> Color(0xFF8A9299)
    MeetingTaskStatus.FAILED -> Color(0xFFE43D45)
    MeetingTaskStatus.CANCELLED -> Color(0xFF8A9299)
    MeetingTaskStatus.QUEUED -> Color(0xFFF28C18)
    MeetingTaskStatus.RUNNING -> Color(0xFF18A957)
    else -> when {
        isHost && roomStatus == MeetingRoomStatus.FAILED -> Color(0xFFE43D45)
        isHost && roomStatus == MeetingRoomStatus.RUNNING -> Color(0xFF18A957)
        else -> Color(0xFF8A9299)
    }
}
