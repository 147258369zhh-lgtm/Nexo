package io.github.mangi.nexo.ui.screens.meeting

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity
import io.github.mangi.nexo.fork.meeting.MeetingRoomUiState
import io.github.mangi.nexo.fork.meeting.MeetingTaskEntity
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoMotion
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton

/**
 * Compact, mobile-first Stage Consensus & Speaker Status Card mounted at the top of Meeting Room.
 * Replaces the verbose overview while keeping viewport space clear for the live discussion stream.
 */
@Composable
internal fun MeetingStageConsensusCard(
    state: MeetingRoomUiState,
    consensus: MeetingStageConsensusModel,
    selectedParticipant: MeetingParticipantEntity?,
    onParticipantClick: (MeetingParticipantEntity) -> Unit,
    onOpenParticipantDetails: () -> Unit,
    onJumpToSummary: (() -> Unit)?,
    onOpenManagement: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    onRetryRound: (() -> Unit)? = null,
    onEditRoom: (() -> Unit)? = null,
    onStartNewWorkflowRound: (() -> Unit)? = null,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    var consensusExpanded by rememberSaveable(state.room.id) { mutableStateOf(false) }
    val toneColor = when (consensus.phaseTone) {
        MeetingStageTone.Active -> colors.primary
        MeetingStageTone.Completed -> StatusSuccess
        MeetingStageTone.Failed -> StatusError
        MeetingStageTone.Idle -> colors.onSurfaceVariantSummary
    }
    val cardRadius = themeTokens.radius.md
    val animatedProgress by animateFloatAsState(
        targetValue = consensus.progressFraction.coerceIn(0f, 1f),
        animationSpec = NexoMotion.standard(),
        label = "meeting-stage-progress",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = themeTokens.spacing.pageHorizontal, vertical = 5.dp)
            .testTag("meeting_stage_consensus_card")
            .nexoGlassSurface(
                cornerRadius = cardRadius,
                elevated = true,
                shadowElevation = themeTokens.elevation.cardShadow,
            )
            .animateContentSize(animationSpec = NexoMotion.layoutSpring())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            MeetingStatusDot(status = state.room.status)
            Box(
                modifier = Modifier
                    .testTag("meeting_stage_phase_pill")
                    .clip(RoundedCornerShape(50))
                    .background(toneColor.copy(alpha = if (themeTokens.isDark) 0.18f else 0.10f))
                    .border(
                        width = themeTokens.border.hairlineWidth,
                        color = toneColor.copy(alpha = if (themeTokens.isDark) 0.34f else 0.22f),
                        shape = RoundedCornerShape(50),
                    )
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            ) {
                Text(
                    text = consensus.phasePill,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = toneColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = consensus.progressCounter,
                style = MiuixTheme.textStyles.footnote2.copy(
                    fontFeatureSettings = "tnum",
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.onSurfaceVariantSummary,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
            if (state.isRunning) {
                IconButton(onClick = onStop, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = NexoIcons.Stop,
                        contentDescription = "停止本轮运行",
                        modifier = Modifier.size(17.dp),
                        tint = colors.error,
                    )
                }
            } else if (onEditRoom != null) {
                IconButton(onClick = onEditRoom, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = NexoIcons.Edit,
                        contentDescription = "编辑会议室",
                        modifier = Modifier.size(16.dp),
                        tint = colors.onSurfaceVariantSummary,
                    )
                }
            }
            IconButton(onClick = onOpenManagement, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = NexoIcons.MoreHoriz,
                    contentDescription = "会议室管理",
                    modifier = Modifier.size(18.dp),
                    tint = colors.onSurfaceVariantSummary,
                )
            }
        }

        if (consensus.stages.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("meeting_stage_segmented_bar"),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                consensus.stages.forEach { step ->
                    val segColor = when (step.state) {
                        MeetingStageStepState.Completed -> StatusSuccess
                        MeetingStageStepState.Skipped -> StatusSuccess.copy(alpha = 0.42f)
                        MeetingStageStepState.Active -> colors.primary
                        MeetingStageStepState.Failed -> StatusError
                        MeetingStageStepState.Pending -> themeTokens.border.dividerColor
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(3.5.dp)
                            .clip(RoundedCornerShape(50))
                            .background(segColor),
                    )
                }
            }
        } else if (state.isRunning || consensus.stageTotal != null || consensus.progressFraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(50))
                    .background(themeTokens.border.dividerColor),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedProgress.coerceAtLeast(if (state.isRunning) 0.08f else 0f))
                        .height(3.dp)
                        .clip(RoundedCornerShape(50))
                        .background(toneColor),
                )
            }
        }

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            items(state.participants, key = MeetingParticipantEntity::profileName) { participant ->
                ParticipantChip(
                    participant = participant,
                    selected = participant.profileName == selectedParticipant?.profileName,
                    task = state.latestTaskFor(participant.profileName),
                    roomStatus = state.room.status,
                    waiting = state.isParticipantWaiting(participant.profileName),
                    onClick = { onParticipantClick(participant) },
                )
            }
        }

        if (onRetryRound != null && !state.isRunning) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoStatusPill(
                    text = if (state.isFailed) "本轮未完成" else "有失败任务",
                    tone = NexoStatusTone.Danger,
                )
                Spacer(Modifier.weight(1f))
                NexoCompactAction(
                    text = "重试本轮",
                    icon = NexoIcons.Refresh,
                    onClick = onRetryRound,
                )
            }
        }

        val innerRadius = themeTokens.radius.innerFor(cardRadius, 6.dp)
        val innerShape = RoundedCornerShape(innerRadius)
        if (consensus.consensusBullets.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("meeting_stage_consensus_strip")
                    .clip(innerShape)
                    .background(themeTokens.surface.nestedWell)
                    .border(themeTokens.border.hairlineWidth, themeTokens.border.hairlineColor, innerShape)
                    .clickable(role = Role.Button) { consensusExpanded = !consensusExpanded }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = NexoIcons.AutoAwesome,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = if (consensus.hasSummaryMessage) "阶段共识" else "实时要点",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                    )
                    Text(
                        text = consensus.consensusHeadline.orEmpty(),
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (consensusExpanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                        contentDescription = if (consensusExpanded) "收起阶段共识" else "展开阶段共识",
                        tint = colors.onSurfaceVariantSummary,
                        modifier = Modifier.size(16.dp),
                    )
                }

                if (consensusExpanded) {
                    NexoHairlineDivider(startInset = 0.dp, endInset = 0.dp)
                    consensus.consensusBullets.forEach { bullet ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .padding(top = 6.dp)
                                    .size(4.dp)
                                    .clip(CircleShape)
                                    .background(toneColor),
                            )
                            Text(
                                text = bullet,
                                style = MiuixTheme.textStyles.footnote1,
                                color = colors.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onStartNewWorkflowRound != null) {
                            NexoCompactAction(
                                text = "新一轮工作流",
                                icon = NexoIcons.PlayArrow,
                                onClick = onStartNewWorkflowRound,
                            )
                        }
                        Text(
                            text = "成员进程",
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                            color = colors.onSurfaceVariantSummary,
                            modifier = Modifier.clickable(onClick = onOpenParticipantDetails),
                        )
                        if (consensus.hasSummaryMessage && onJumpToSummary != null) {
                            Text(
                                text = "定位完整结论",
                                style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.primary,
                                modifier = Modifier.clickable(onClick = onJumpToSummary),
                            )
                        }
                    }
                }
            }
        } else {
            val speakerHint = consensus.activeSpeakers.firstOrNull()?.let { "${it.displayName} · ${it.statusLabel}" }
                ?: selectedParticipant?.let { participant ->
                    "${participant.displayName} · ${participantProcessLabel(participant, state.latestTaskFor(participant.profileName), state.room.status, state.isParticipantWaiting(participant.profileName))}"
                }
                ?: consensus.statusHint
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(innerShape)
                    .background(themeTokens.surface.nestedWell)
                    .border(themeTokens.border.hairlineWidth, themeTokens.border.hairlineColor, innerShape)
                    .clickable(onClick = onOpenParticipantDetails)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = speakerHint,
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "查看进程",
                    style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                    color = colors.primary,
                )
            }
        }
    }
}

@Composable
private fun ParticipantChip(
    participant: MeetingParticipantEntity,
    selected: Boolean,
    task: MeetingTaskEntity?,
    roomStatus: String,
    waiting: Boolean,
    onClick: () -> Unit,
) {
    val isHost = participant.isHost
    val foreground = when {
        selected -> MiuixTheme.colorScheme.primary
        isHost -> MiuixTheme.colorScheme.onSecondaryContainer
        else -> MiuixTheme.colorScheme.onSurface
    }
    val chipInteraction = remember { MutableInteractionSource() }
    val chipPressed by chipInteraction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .nexoPressScale(chipInteraction, enabled = true, pressedScale = 0.95f, label = "participant-${participant.profileName}")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                accent = MiuixTheme.colorScheme.primary,
                elevated = false,
                selected = selected || isHost,
                pressed = chipPressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = chipInteraction, indication = null, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MeetingAgentAvatar(
            displayName = participant.displayName,
            identity = participant.profileName,
            task = task,
            roomStatus = roomStatus,
            isHost = isHost,
            enabled = participant.enabled,
            waiting = waiting,
            selected = selected,
            size = 20.dp,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = participant.displayName,
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = if (selected || isHost) FontWeight.SemiBold else FontWeight.Normal,
            color = foreground,
            maxLines = 1,
        )
        if (isHost) {
            Text(
                text = stringResource(R.string.meeting_room_moderator_badge),
                style = MiuixTheme.textStyles.footnote2,
                color = foreground.copy(alpha = 0.72f),
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}
