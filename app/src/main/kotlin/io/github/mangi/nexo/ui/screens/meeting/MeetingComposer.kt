package io.github.mangi.nexo.ui.screens.meeting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.fork.meeting.MeetingMentionRouter
import io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity
import io.github.mangi.nexo.fork.meeting.MeetingRoutingDecision
import io.github.mangi.nexo.ui.components.AgentAttachmentPickerButton
import io.github.mangi.nexo.ui.components.ComposerActionGap
import io.github.mangi.nexo.ui.components.ComposerSendButton
import io.github.mangi.nexo.ui.components.ComposerStopButton
import io.github.mangi.nexo.ui.components.ConversationAttachmentEditor
import io.github.mangi.nexo.ui.components.ConversationAttachmentFeedback
import io.github.mangi.nexo.ui.components.ConversationComposerSurface
import io.github.mangi.nexo.ui.components.ConversationDraftFeedback
import io.github.mangi.nexo.ui.components.ConversationDraftStatus
import io.github.mangi.nexo.ui.components.ConversationEditorState
import io.github.mangi.nexo.ui.components.ConversationTextEditor
import io.github.mangi.nexo.ui.components.DirectMediaOptions
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.PendingFileReferenceStrip
import io.github.mangi.nexo.ui.components.PendingImageStrip
import io.github.mangi.nexo.ui.components.nexoFieldSurface
import io.github.mangi.nexo.ui.voice.SpeechDictationButton
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun MentionSuggestions(
    participants: List<MeetingParticipantEntity>,
    onSelect: (MeetingParticipantEntity) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(
            items = participants,
            key = MeetingParticipantEntity::profileName,
            contentType = { "meeting-mention-candidate" },
        ) { participant ->
            NexoChoiceChip(
                text = "@${participant.profileName}",
                selected = false,
                onClick = { onSelect(participant) },
            )
        }
    }
}

@Composable
internal fun MeetingRoutePreview(
    decision: MeetingRoutingDecision,
    maxParallelParticipants: Int,
    autoDispatchEnabled: Boolean,
    hostExplicitlyAddressed: Boolean,
    workflowTitle: String? = null,
    workflowFollowUp: Boolean = false,
) {
    val unknown = decision is MeetingRoutingDecision.UnknownMentions
    val hostBlocked = decision is MeetingRoutingDecision.HostDispatch && !autoDispatchEnabled && !workflowFollowUp && workflowTitle == null
    val warning = unknown || hostBlocked
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .nexoFieldSurface(
                cornerRadius = 11.dp,
                focused = warning,
                accent = if (warning) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(
            imageVector = when {
                warning -> Icons.Rounded.Warning
                workflowTitle != null && !workflowFollowUp -> Icons.Rounded.AutoAwesome
                else -> Icons.AutoMirrored.Rounded.Send
            },
            contentDescription = null,
            tint = if (warning) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = when {
                unknown ->
                    "无法发送 · 未识别 ${decision.mentions.joinToString(" ", transform = MeetingMentionRouter::describeUnknown)}"
                workflowTitle != null && !workflowFollowUp ->
                    "协作流程 · $workflowTitle"
                decision is MeetingRoutingDecision.Direct ->
                    if (workflowFollowUp) "上下文追问 · 直达 @${decision.participant}" else "直接执行 · @${decision.participant}"
                decision is MeetingRoutingDecision.Parallel ->
                    if (workflowFollowUp) "上下文追问 · 并行 ${decision.participants.joinToString(" + ") { "@$it" }}"
                    else "独立并行 · ${decision.participants.joinToString(" + ") { "@$it" }}"
                decision is MeetingRoutingDecision.HostDispatch ->
                    if (workflowFollowUp) {
                        "上下文追问 · 主持人将结合本轮结论回复或按需派工"
                    } else if (autoDispatchEnabled) {
                        "${if (hostExplicitlyAddressed) "主持人协调" else "未指定参与者"} · 主持人将选择 1–$maxParallelParticipants 位 Agent"
                    } else {
                        "当前设置要求明确执行者 · 请输入 @Agent"
                    }
                else -> ""
            },
            style = MiuixTheme.textStyles.footnote2,
            color = if (warning) MiuixTheme.colorScheme.onErrorContainer else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun MeetingComposer(
    editor: ConversationEditorState,
    attachments: ConversationAttachmentEditor,
    running: Boolean,
    canSend: Boolean,
    directMediaSubject: ConversationSubject,
    directMediaRunning: Boolean,
    directMediaEnabled: Boolean,
    onDirectMedia: (RuntimeDirectMediaActions.Action) -> Boolean,
    onStop: () -> Unit,
    onSend: () -> Unit,
) {
    val draftStatus by editor.status.collectAsStateWithLifecycle()
    val anchorState = remember { io.github.mangi.nexo.ui.components.ComposerPopupAnchorState() }
    val anchorTopProvider = remember(anchorState) { { anchorState.observeTopPx() } }
    val density = LocalDensity.current
    val maxHeightProvider = remember(anchorState, density) { { with(density) { anchorState.observeTopPx().toDp() }.coerceAtLeast(200.dp) } }
    val hasDraftText by remember(editor.field) { androidx.compose.runtime.derivedStateOf { editor.field.text.isNotBlank() } }
    val voice = rememberMeetingDictationBridge(editor)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
    ) {
        ConversationDraftFeedback(editor)
        MeetingDictationOverlayHost(voice)
        if (running) {
            Text(
                stringResource(R.string.meeting_queue_stop_hint),
                modifier = Modifier.padding(bottom = 4.dp),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        ConversationAttachmentFeedback(attachments)
        if (attachments.value.images.isNotEmpty()) {
            PendingImageStrip(attachments.value.images, attachments::removeImage, Modifier.padding(vertical = 4.dp))
        }
        if (attachments.value.files.isNotEmpty()) {
            PendingFileReferenceStrip(attachments.value.files, attachments::removeFile, Modifier.padding(vertical = 4.dp))
        }
        val pasteContext = LocalContext.current
        val pasteScope = rememberCoroutineScope()
        val onPasteFiles: (List<String>, List<String>) -> Unit = { imgs, fls -> imgs.forEach(attachments::image); if (fls.isNotEmpty()) attachments.files(fls) }
        ConversationComposerSurface(Modifier.onGloballyPositioned { anchorState.update(it.positionInWindow().y.toInt()) }) {
            ConversationTextEditor(
                state = editor.field,
                onUserEdit = { voice.onUserEdit(); editor.onUserEdit() },
                onPasteAttachments = if (attachments.ready) onPasteFiles else null,
                placeholder = stringResource(if (running) R.string.meeting_room_queue_hint else R.string.meeting_room_mention_hint),
                maxLines = 5,
                maxLength = 32_000,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ComposerActionGap),
            ) {
                if (attachments.ready) {
                    AgentAttachmentPickerButton(
                        popupAnchorTopPx = 0,
                        popupMaxHeight = 200.dp,
                        anchorTopPxProvider = anchorTopProvider,
                        maxHeightProvider = maxHeightProvider,
                        onAttachImage = attachments::image,
                        onAttachFiles = attachments::files,
                        onAttachFolder = attachments::folder,
                        onAttachFilePath = attachments::path,
                        onPasteClipboard = { io.github.mangi.nexo.ui.components.pasteFromSystemClipboard(pasteContext, pasteScope, editor.field, 32_000, { voice.onUserEdit(); editor.onUserEdit() }, onPasteFiles) },
                        showSkillPicker = false,
                        directMediaContent = { close ->
                            val ready = draftStatus == ConversationDraftStatus.READY || draftStatus == ConversationDraftStatus.SAVE_FAILED
                            DirectMediaOptions(
                                directMediaSubject,
                                canGenerate = directMediaEnabled && ready && editor.field.text.isNotBlank() &&
                                    attachments.value.isEmpty && attachments.pending == 0,
                                canQuery = directMediaEnabled,
                                onSubmit = { if (onDirectMedia(it)) close() },
                            )
                        },
                    )
                }
                Spacer(Modifier.weight(1f))
                SpeechDictationButton(
                    controller = voice.controller,
                    enabled = !running,
                    onStart = voice.start,
                    onFinish = voice.finish,
                )
                val sendEnabled = canSend &&
                    (hasDraftText || !attachments.value.isEmpty) &&
                    attachments.ready && attachments.pending == 0 &&
                    (draftStatus == ConversationDraftStatus.READY || draftStatus == ConversationDraftStatus.SAVE_FAILED)
                val isBusy = running || directMediaRunning
                val showSecondaryStop = isBusy && sendEnabled
                val showPrimaryStop = isBusy && !sendEnabled
                if (showSecondaryStop) {
                    ComposerStopButton(
                        onClick = onStop,
                        contentDescription = stringResource(R.string.chat_stop),
                    )
                }
                ComposerSendButton(
                    canSend = sendEnabled,
                    isStreaming = isBusy,
                    showPrimaryStop = showPrimaryStop,
                    sendContentDescription = if (running) "排队发送" else stringResource(R.string.meeting_room_send),
                    stopContentDescription = stringResource(R.string.chat_stop),
                    onClick = {
                        if (showPrimaryStop) {
                            onStop()
                        } else {
                            voice.onSendCleanup()
                            onSend()
                        }
                    },
                )
            }
        }
    }
}
