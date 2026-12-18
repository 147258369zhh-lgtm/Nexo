package io.github.mangi.nexo.ui.screens.meeting

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.fork.meeting.MeetingAuthorType
import io.github.mangi.nexo.fork.meeting.MeetingComposerState
import io.github.mangi.nexo.fork.meeting.MeetingDirectMedia
import io.github.mangi.nexo.fork.meeting.MeetingMentionRouter
import io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomUiState
import io.github.mangi.nexo.fork.meeting.MeetingRoutingDecision
import io.github.mangi.nexo.fork.meeting.MeetingRunCoordinator
import io.github.mangi.nexo.fork.meeting.MeetingSettingsStore
import io.github.mangi.nexo.fork.meeting.MeetingTaskStatus
import io.github.mangi.nexo.fork.meeting.MeetingWorkflowTemplate
import io.github.mangi.nexo.fork.meeting.MeetingTimelineWindow
import io.github.mangi.nexo.fork.tasks.MeetingTaskHandoff
import io.github.mangi.nexo.fork.tasks.MeetingTaskSource
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.AgentConversationMessages
import io.github.mangi.nexo.ui.components.ChatWallpaperLayer
import io.github.mangi.nexo.ui.components.LocalHomeWallpaperHostedInShell
import io.github.mangi.nexo.ui.components.hasActiveChatWallpaper
import io.github.mangi.nexo.ui.components.ConversationStage
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.LocalMeetingSummaryActions
import io.github.mangi.nexo.ui.components.LocalNexoBackdrop
import io.github.mangi.nexo.ui.components.MeetingSummaryActions
import io.github.mangi.nexo.ui.components.MiuixScaffold
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.ObserveStartupScrollActivity
import io.github.mangi.nexo.ui.components.nexoFieldSurface
import io.github.mangi.nexo.ui.components.nexoPageAtmosphere
import io.github.mangi.nexo.ui.components.rememberConversationAttachments
import io.github.mangi.nexo.ui.components.rememberConversationEditor
import io.github.mangi.nexo.ui.components.rememberGlassRenderPolicy
import io.github.mangi.nexo.ui.components.toTimelineEntries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class TimelineProjectionInput(
    val state: MeetingRoomUiState,
    val previewLines: Int,
    val toolInterrupted: String,
    val sensitiveTool: String,
    val streamPreview: String,
    val streamInterrupted: String,
)

@Composable
internal fun MeetingRoomScreen(
    roomId: String,
    onBack: () -> Unit,
    onDeleted: () -> Unit = onBack,
    onArchived: () -> Unit = onBack,
    onOpenSettings: () -> Unit = {},
    onCreateTaskFromSummary: ((MeetingTaskHandoff) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var before by remember(roomId) { mutableStateOf<Int?>(null) }
    val snapshot by remember(context, roomId, before) {
        MeetingTimelineWindow.observe(context, roomId, before)
    }.collectAsStateWithLifecycle(initialValue = null)
    val state = snapshot?.takeIf { it.room.id == roomId }
    var topBarEditNonce by rememberSaveable(roomId) { mutableIntStateOf(0) }

    MiuixScaffold(
        title = state?.room?.title ?: stringResource(R.string.meeting_room_title),
        onBack = onBack,
        compactTitle = true,
        modifier = modifier,
        actions = {
            state?.let { roomState ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    MeetingStatusBadge(status = roomState.room.status)
                    NexoIconButton(onClick = { topBarEditNonce++ }) {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "编辑会议室",
                            modifier = Modifier.size(18.dp),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        },
    ) { padding, _, sidePadding ->
        if (state == null) {
            MeetingRoomLoading(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = sidePadding),
            )
        } else {
            ConversationStage(ConversationSubject.meeting(roomId)) {
                MeetingRoomContent(
                    state = state,
                    onWindowChanged = { before = it },
                    onDeleted = onDeleted,
                    onArchived = onArchived,
                    onOpenSettings = onOpenSettings,
                    onCreateTaskFromSummary = onCreateTaskFromSummary,
                    editTriggerNonce = topBarEditNonce,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = padding.calculateTopPadding())
                        .imePadding(),
                )
            }
        }
    }
}

/** Main-chat meeting stage. It deliberately has no scaffold so Home owns navigation and the side pane. */
@Composable
internal fun MeetingRoomConversationStage(
    roomId: String,
    onDeleted: () -> Unit = {},
    onArchived: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onCreateTaskFromSummary: ((MeetingTaskHandoff) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var before by remember(roomId) { mutableStateOf<Int?>(null) }
    val snapshot by remember(context, roomId, before) {
        MeetingTimelineWindow.observe(context, roomId, before)
    }.collectAsStateWithLifecycle(initialValue = null)
    val state = snapshot?.takeIf { it.room.id == roomId }
    if (state == null) {
        MeetingRoomLoading(modifier = modifier.fillMaxSize())
    } else {
        ConversationStage(ConversationSubject.meeting(roomId)) {
            MeetingRoomContent(
                state = state,
                onWindowChanged = { before = it },
                onDeleted = onDeleted,
                onArchived = onArchived,
                onOpenSettings = onOpenSettings,
                onCreateTaskFromSummary = onCreateTaskFromSummary,
                modifier = modifier
                    .fillMaxSize()
                    .imePadding(),
            )
        }
    }
}

@Suppress("UNUSED_PARAMETER")
@Composable
private fun MeetingRoomContent(
    state: MeetingRoomUiState,
    onWindowChanged: (Int?) -> Unit,
    onDeleted: () -> Unit,
    onArchived: () -> Unit,
    onOpenSettings: () -> Unit,
    onCreateTaskFromSummary: ((MeetingTaskHandoff) -> Unit)? = null,
    editTriggerNonce: Int = 0,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    ObserveStartupScrollActivity(listState)
    val providers = remember { NexoModelCatalog.snapshot }.collectAsStateWithLifecycle().value.providers
    val settingsStore = remember(context.applicationContext) {
        MeetingSettingsStore.get(context.applicationContext)
    }
    val meetingSettings by settingsStore.settings.collectAsStateWithLifecycle()
    val subject = remember(state.room.id) { ConversationSubject.meeting(state.room.id) }
    val editor = rememberConversationEditor(subject)
    val attachments = rememberConversationAttachments(subject)
    val directMediaRuns by MeetingDirectMedia.runningRooms.collectAsStateWithLifecycle()
    val directMediaRunning = state.room.id in directMediaRuns
    LaunchedEffect(context.applicationContext, subject, directMediaRunning) {
        if (!directMediaRunning) MeetingDirectMedia.recover(context.applicationContext, subject)
    }
    val input = editor.field.text.toString()
    var selectedParticipantName by rememberSaveable(state.room.id) { mutableStateOf<String?>(null) }
    var showParticipantDetails by rememberSaveable(state.room.id) { mutableStateOf(false) }
    var keepBottomAnchored by rememberSaveable(state.room.id) { mutableStateOf(true) }
    var followAfterSortIndex by remember(state.room.id) { mutableStateOf<Int?>(null) }
    var managementOpen by rememberSaveable(state.room.id) { mutableStateOf(false) }
    var editRoomOpen by rememberSaveable(state.room.id) { mutableStateOf(false) }
    var forceWorkflowRoundArmed by rememberSaveable(state.room.id) { mutableStateOf(false) }
    LaunchedEffect(editTriggerNonce) {
        if (editTriggerNonce > 0) editRoomOpen = true
    }
    val activeWorkflow = remember(state.room.workflowSnapshotJson) {
        state.room.workflowSnapshotJson
            ?.takeIf(String::isNotBlank)
            ?.let { raw -> runCatching { MeetingWorkflowTemplate.decode(raw) }.getOrNull() }
    }
    var exportTitle by rememberSaveable(state.room.id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        val title = exportTitle
        exportTitle = null
        if (uri == null || title == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val snapshot = MeetingRepository.snapshot(context, state.room.id).first()
                        ?: error("会议室不存在")
                    val markdown = MeetingMarkdownExporter.export(snapshot)
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: error("无法打开导出文件")
                    output.use { it.write(markdown.toByteArray(Charsets.UTF_8)) }
                }
            }.onSuccess {
                Toast.makeText(context, "会议室已导出", Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                Toast.makeText(
                    context,
                    "导出失败：${error.message ?: error.javaClass.simpleName}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    val activeMention = if (editor.field.selection.collapsed) {
        MeetingComposerState.activeMention(input, editor.field.selection.end)
    } else null
    var submitting by remember(state.room.id) { mutableStateOf(false) }
    val mentionMatches = remember(activeMention?.query, state.mentionCandidates) {
        projectMeetingMentionCandidates(state.mentionCandidates, activeMention?.query.orEmpty())
    }
    val toolInterruptedDetail = stringResource(R.string.meeting_tool_interrupted)
    val sensitiveToolDetail = stringResource(R.string.meeting_tool_sensitive_hidden)
    val streamPreviewDetail = stringResource(R.string.meeting_stream_preview_truncated)
    val streamInterruptedDetail = stringResource(R.string.meeting_stream_interrupted)
    var timeline by remember(state.room.id) { mutableStateOf<MeetingConversationTimeline?>(null) }
    var pendingSummaryId by remember(state.room.id) { mutableStateOf<String?>(null) }
    val projectionInput by rememberUpdatedState(
        TimelineProjectionInput(
            state,
            meetingSettings.summaryPreviewLines,
            toolInterruptedDetail,
            sensitiveToolDetail,
            streamPreviewDetail,
            streamInterruptedDetail,
        ),
    )
    LaunchedEffect(state.room.id) {
        var previous: MeetingConversationTimeline? = null
        val metadataCache = MeetingTimelineMetadataCache()
        // Finish one projection at a time and keep only the newest pending update.
        snapshotFlow { projectionInput }.conflate().collect { input ->
            val projection = withContext(Dispatchers.Default) {
                val projectionContext = currentCoroutineContext()
                input.state.conversationTimeline(
                    input.previewLines,
                    input.toolInterrupted,
                    input.sensitiveTool,
                    input.streamPreview,
                    input.streamInterrupted,
                    previous = previous,
                    metadataCache = metadataCache,
                    checkCancelled = { projectionContext.ensureActive() },
                )
            }
            previous = projection
            timeline = projection
        }
    }
    val isRunning = state.isRunning
    // A detached reader can move in either direction. Prefetch later entries before
    // the bottom sentinel; the overlapping page keeps the current Compose key stable.
    LaunchedEffect(listState, timeline?.endIndex, timeline?.hasNewer) {
        val page = timeline?.takeIf { it.hasNewer } ?: return@LaunchedEffect
        snapshotFlow {
            val layout = listState.layoutInfo
            listState.isScrollInProgress && listState.lastScrolledForward &&
                (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) >= layout.totalItemsCount - 3
        }.first { it }
        onWindowChanged(page.endIndex + 1)
    }
    val routing = remember(input, state.mentionCandidates, state.host, meetingSettings.maxParallelParticipants) {
        input.takeIf(String::isNotBlank)?.let { text ->
            MeetingMentionRouter.route(
                text = text,
                availableProfiles = state.mentionCandidates.map(MeetingParticipantEntity::profileName),
                maxParticipants = meetingSettings.maxParallelParticipants,
                hostProfile = state.host?.profileName ?: state.room.hostProfile,
            )
        }
    }
    val selectedParticipant = remember(state.participants, selectedParticipantName, state.host) {
        state.participants.firstOrNull {
            it.profileName == selectedParticipantName
        } ?: state.host ?: state.participants.firstOrNull()
    }
    val stageConsensus = remember(state) { MeetingStageConsensusProjector.project(state) }
    val lastUserPrompt = remember(state.latestUser) {
        state.latestUser
            ?.content
            ?.trim()
            ?.takeIf(String::isNotBlank)
    }
    val hasFailedRound = remember(state.isFailed, stageConsensus.phaseTone, state.latestRoundTasks) {
        state.isFailed ||
            stageConsensus.phaseTone == MeetingStageTone.Failed ||
            state.latestRoundTasks.any {
                it.status == MeetingTaskStatus.FAILED || it.status == MeetingTaskStatus.CANCELLED
            }
    }
    val canRetryRound = !isRunning && !submitting && !directMediaRunning && hasFailedRound && lastUserPrompt != null

    fun stopMeetingTree(showFeedback: Boolean) {
        scope.launch {
            val stopped = MeetingRunCoordinator.stopAndCancelTree(context, state.room.id)
            if (showFeedback && stopped) {
                Toast.makeText(context, "已停止本轮并取消关联子任务", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun launchRetryPrompt(prompt: String, toastText: String) {
        if (isRunning || submitting || directMediaRunning || prompt.isBlank()) return
        submitting = true
        scope.launch {
            try {
                val accepted = MeetingRunCoordinator.start(context, state.room.id, prompt)
                if (accepted) {
                    followAfterSortIndex = state.latestSortIndex
                    onWindowChanged(null)
                    Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, R.string.meeting_send_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                submitting = false
            }
        }
    }

    LaunchedEffect(state.messages, followAfterSortIndex, timeline) {
        val after = followAfterSortIndex
        val currentTimeline = timeline
        val sentMessage = after?.let { sortIndex ->
            state.messages.lastOrNull { it.authorType == MeetingAuthorType.USER && it.sortIndex > sortIndex }
        }
        if (currentTimeline != null && sentMessage != null && currentTimeline.messages.any { it.id == sentMessage.id }) {
            keepBottomAnchored = true
            listState.requestScrollToItem(
                currentTimeline.messages.toTimelineEntries(
                    workGroups = currentTimeline.identities.mapValues { it.value.workGroup },
                ).size + if (currentTimeline.startIndex > 0) 1 else 0,
            )
            followAfterSortIndex = null
        }
    }

    val appearance = LocalAppearanceSettings.current
    val hasWallpaper = hasActiveChatWallpaper(appearance)
    val wallpaperInShell = LocalHomeWallpaperHostedInShell.current
    val isGlassSkin = LocalNexoDesignTokens.current.skin.isGlass
    val meetingGlassBackdrop = isGlassSkin && !hasWallpaper && !wallpaperInShell
    val sampleMessages = isGlassSkin && rememberGlassRenderPolicy().sampleBackdrop
    val messageBackdrop: LayerBackdrop? = if (sampleMessages) rememberLayerBackdrop() else null
    val density = LocalDensity.current
    var composerOverlayHeightPx by remember { mutableIntStateOf(0) }
    val composerBottomInset = with(density) { composerOverlayHeightPx.toDp() }.coerceAtLeast(96.dp) + 12.dp
    val summaryMsgId = state.latestSummary?.id
    val jumpToSummary: (() -> Unit)? = state.latestSummary?.let { summary ->
        {
            if (timeline?.messages?.any { it.id == summary.id } != true) onWindowChanged(summary.sortIndex + 1)
            pendingSummaryId = summary.id
        }
    }
    LaunchedEffect(pendingSummaryId, summaryMsgId, timeline?.startIndex, timeline?.endIndex) {
        val target = pendingSummaryId ?: return@LaunchedEffect
        if (summaryMsgId != target) {
            pendingSummaryId = null
            return@LaunchedEffect
        }
        val page = timeline ?: return@LaunchedEffect
        val entries = page.messages.toTimelineEntries(workGroups = page.identities.mapValues { it.value.workGroup })
        val index = entries.indexOfLast { it.key == target }
        if (index >= 0) {
            listState.animateScrollToItem(index + if (page.startIndex > 0) 1 else 0)
            pendingSummaryId = null
        }
    }

    fun requestNewWorkflowRound() {
        if (activeWorkflow == null || isRunning) return
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    MeetingRepository.requestNewWorkflowRound(context, state.room.id)
                }
            }.onSuccess {
                forceWorkflowRoundArmed = true
                Toast.makeText(context, "已就绪：下一条消息将开启新一轮「${activeWorkflow.title}」", Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                Toast.makeText(context, error.message ?: "无法开启新一轮工作流", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Box(
        modifier = modifier
            .then(if (meetingGlassBackdrop) Modifier.nexoPageAtmosphere() else Modifier),
    ) {
        ChatWallpaperLayer(
            isConversationEmpty = timeline?.messages?.isEmpty() == true,
            modifier = Modifier.matchParentSize(),
        )
        Column(modifier = Modifier.fillMaxSize()) {
            MeetingStageConsensusCard(
                state = state,
                consensus = stageConsensus,
                selectedParticipant = selectedParticipant,
                onParticipantClick = { participant ->
                    selectedParticipantName = participant.profileName
                    showParticipantDetails = true
                },
                onOpenParticipantDetails = { showParticipantDetails = true },
                onJumpToSummary = jumpToSummary,
                onOpenManagement = { managementOpen = true },
                onEditRoom = { editRoomOpen = true },
                onStartNewWorkflowRound = if (activeWorkflow != null && !isRunning && stageConsensus.workflowCompleted && !forceWorkflowRoundArmed) {
                    { requestNewWorkflowRound() }
                } else null,
                onStop = { stopMeetingTree(showFeedback = true) },
                onRetryRound = if (canRetryRound) {
                    { launchRetryPrompt(lastUserPrompt!!, "正在重试本轮讨论") }
                } else null,
            )
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .then(if (sampleMessages && messageBackdrop != null) Modifier.layerBackdrop(messageBackdrop) else Modifier),
                ) {
                    if (sampleMessages && wallpaperInShell && hasWallpaper) {
                        ChatWallpaperLayer(
                            isConversationEmpty = false,
                            renderClock = false,
                            appearanceOverride = appearance,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                    val currentTimeline = timeline
                    if (currentTimeline == null) {
                    MeetingRoomLoading(modifier = Modifier.align(Alignment.Center).padding(bottom = composerBottomInset))
                } else if (currentTimeline.messages.isEmpty()) {
                    ListEmptyState(
                        title = stringResource(R.string.meeting_room_no_messages),
                        summary = stringResource(R.string.meeting_room_topology_summary),
                        icon = Icons.Rounded.Groups,
                        modifier = Modifier.align(Alignment.Center).padding(bottom = composerBottomInset),
                    )
                } else {
                    val summaryActions = remember(context, state.room.id, state.room.title, onCreateTaskFromSummary) {
                        MeetingSummaryActions(
                            onSaveToNotebook = { _, summaryContent ->
                                scope.launch {
                                    runCatching {
                                        withContext(Dispatchers.IO) {
                                            val repo = io.github.mangi.nexo.agent.workflow.NotebookRepository(context.applicationContext)
                                            repo.initialize()
                                            val now = System.currentTimeMillis()
                                            val entry = io.github.mangi.nexo.agent.workflow.NotepadEntry(
                                                id = java.util.UUID.randomUUID().toString(),
                                                createdAt = now,
                                                updatedAt = now,
                                                title = "${state.room.title.take(64)} · 会议结论",
                                                text = summaryContent.take(250_000),
                                                source = "meeting:${state.room.id}",
                                            )
                                            repo.save(entry)
                                        }
                                    }.onSuccess {
                                        Toast.makeText(context, "已存入独立记事本", Toast.LENGTH_SHORT).show()
                                    }.onFailure {
                                        Toast.makeText(context, "存入记事本未完成，请稍后重试", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onExtractTask = onCreateTaskFromSummary?.let { createTask ->
                                { messageId, summaryContent ->
                                    createTask(MeetingTaskHandoff(
                                        MeetingTaskSource(state.room.id, listOf(messageId)), state.room.title, summaryContent,
                                    ))
                                }
                            },
                        )
                    }
                    CompositionLocalProvider(LocalMeetingSummaryActions provides summaryActions) {
                        AgentConversationMessages(
                            visibleMessages = currentTimeline.messages,
                            messageIdentities = currentTimeline.identities,
                            completedReplyMessageIds = currentTimeline.completedReplyIds,
                            allowMessageChanges = false,
                            scrollState = listState,
                            isStreaming = isRunning,
                            hasEarlierMessages = currentTimeline.startIndex > 0,
                            messageStartIndex = currentTimeline.startIndex,
                            pageWhileStreaming = true,
                            onLoadEarlierMessages = { onWindowChanged(currentTimeline.startIndex) },
                            onHistoryViewportChanged = { atLatest ->
                                if (atLatest && !currentTimeline.hasNewer) onWindowChanged(null)
                            },
                            bottomInset = composerBottomInset,
                            keepBottomAnchored = keepBottomAnchored,
                            onBottomAnchorChanged = {
                                keepBottomAnchored = it
                                if (it && currentTimeline.hasNewer && !listState.isScrollInProgress) onWindowChanged(null)
                            },
                            followIncomingMessages = meetingSettings.autoFollowMessages,
                            initiallyScrollToBottom = true,
                            onStopWaiting = { stopMeetingTree(showFeedback = false) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { composerOverlayHeightPx = it.height },
            ) {
                if (activeMention != null && mentionMatches.isNotEmpty()) {
                    MentionSuggestions(
                        participants = mentionMatches,
                        onSelect = { participant ->
                            val current = editor.field.text.toString()
                            val active = MeetingComposerState.activeMention(current, editor.field.selection.end)
                                ?: return@MentionSuggestions
                            val completed = MeetingComposerState.completeMention(current, active, participant.profileName)
                            editor.replace(
                                completed,
                                TextRange(active.replaceStart + MeetingMentionRouter.formatMention(participant.profileName).length + 1),
                            )
                        },
                    )
                }
                if (forceWorkflowRoundArmed && activeWorkflow != null && !isRunning) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 3.dp)
                            .nexoFieldSurface(
                                cornerRadius = 11.dp,
                                focused = true,
                                accent = MiuixTheme.colorScheme.primary,
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = "新一轮工作流已就绪 · ${activeWorkflow.title}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        NexoCompactAction(
                            text = "改为追问",
                            icon = Icons.Rounded.Close,
                            onClick = { forceWorkflowRoundArmed = false },
                        )
                    }
                }
                routing?.let { decision ->
                    MeetingRoutePreview(
                        decision = state.host?.let { MeetingMentionRouter.throughHost(decision, it.profileName, input) } ?: decision,
                        maxParallelParticipants = meetingSettings.maxParallelParticipants,
                        autoDispatchEnabled = meetingSettings.autoDispatchWithoutMention || decision !is MeetingRoutingDecision.HostDispatch,
                        hostExplicitlyAddressed = decision !is MeetingRoutingDecision.HostDispatch,
                        workflowTitle = activeWorkflow?.title,
                        workflowFollowUp = activeWorkflow != null && stageConsensus.workflowCompleted && !forceWorkflowRoundArmed,
                    )
                }
                CompositionLocalProvider(LocalNexoBackdrop provides messageBackdrop.takeIf { sampleMessages }) {
                    io.github.mangi.nexo.ui.screens.control.PendingRunDecisionChip(state.room.id, meeting = true)
                    MeetingComposer(
                        editor = editor,
                        attachments = attachments,
                        running = isRunning,
                        canSend = routing !is MeetingRoutingDecision.UnknownMentions && !directMediaRunning,
                        directMediaSubject = subject,
                        directMediaRunning = directMediaRunning,
                        directMediaEnabled = !isRunning && !submitting && !directMediaRunning,
                        onDirectMedia = { action ->
                            val submitted = editor.snapshot()
                            val request = try {
                                RuntimeDirectMediaActions.request(action, submitted.text.trim(), subject)
                            } catch (_: IllegalArgumentException) {
                                Toast.makeText(context, "媒体请求超出可提交范围。", Toast.LENGTH_SHORT).show()
                                null
                            }
                            val accepted = request != null && MeetingDirectMedia.start(context, subject, request)
                            if (accepted && action !is RuntimeDirectMediaActions.Action.Status) editor.clearSubmitted(submitted)
                            accepted
                        },
                        onStop = {
                            if (directMediaRunning) MeetingDirectMedia.stop(state.room.id)
                            else stopMeetingTree(showFeedback = true)
                        },
                        onSend = {
                            val message = editor.field.text.toString().trim()
                            if (!submitting && !directMediaRunning && (message.isNotEmpty() || !attachments.value.isEmpty) && attachments.ready && attachments.pending == 0) {
                                val submitted = attachments.value
                                submitting = true
                                scope.launch {
                                    try {
                                        val forceWorkflow = forceWorkflowRoundArmed
                                        val accepted = if (isRunning) {
                                            MeetingRunCoordinator.enqueue(context, state.room.id, message, submitted, forceNewWorkflowRound = forceWorkflow)
                                        } else {
                                            MeetingRunCoordinator.start(context, state.room.id, message, submitted, forceNewWorkflowRound = forceWorkflow)
                                        }
                                        if (accepted) {
                                            forceWorkflowRoundArmed = false
                                            if (editor.field.text.toString().trim() == message) editor.replace("")
                                            attachments.clearSubmitted(submitted)
                                            followAfterSortIndex = state.latestSortIndex
                                            onWindowChanged(null)
                                            if (isRunning) Toast.makeText(context, R.string.meeting_queue_accepted, Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(context, R.string.meeting_send_failed, Toast.LENGTH_LONG).show()
                                        }
                                    } finally {
                                        submitting = false
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
        }
    }

    if (showParticipantDetails) selectedParticipant?.let { participant ->
        val participantTask = state.latestTaskFor(participant.profileName)
        val canRetryParticipant = !isRunning && !submitting && !directMediaRunning && participant.enabled &&
            (participantTask?.status == MeetingTaskStatus.FAILED || participantTask?.status == MeetingTaskStatus.CANCELLED)
        MeetingParticipantDialog(
            participant = participant,
            modelLabel = participant.modelDisplayLabel(providers),
            task = participantTask,
            latestActivity = state.latestActivityFor(participant.profileName),
            roomStatus = state.room.status,
            waiting = state.isParticipantWaiting(participant.profileName),
            onMention = if (participant.enabled) {
                {
                    showParticipantDetails = false
                    selectedParticipantName = null
                    editor.replace(
                        if (input.isBlank()) {
                            "${MeetingMentionRouter.formatMention(participant.profileName)} "
                        } else {
                            input.trimEnd() + " ${MeetingMentionRouter.formatMention(participant.profileName)} "
                        },
                    )
                }
            } else null,
            onRetryParticipant = if (canRetryParticipant) {
                {
                    showParticipantDetails = false
                    val retryInstruction = participantTask?.instruction?.trim()?.takeIf(String::isNotBlank) ?: lastUserPrompt.orEmpty()
                    val mention = MeetingMentionRouter.formatMention(participant.profileName)
                    val retryPrompt = if (retryInstruction.isNotBlank()) {
                        "$mention 请重试以下任务：$retryInstruction"
                    } else {
                        "$mention 请重试上一轮任务"
                    }
                    launchRetryPrompt(retryPrompt, "正在重试 ${participant.displayName}")
                }
            } else null,
            onDismiss = { showParticipantDetails = false },
        )
    }

    if (managementOpen) {
        MeetingRoomManagementDialog(
            roomTitle = state.room.title,
            onEditRoom = {
                managementOpen = false
                editRoomOpen = true
            },
            onStartNewWorkflowRound = if (activeWorkflow != null && !isRunning) {
                {
                    managementOpen = false
                    requestNewWorkflowRound()
                }
            } else null,
            onExport = {
                managementOpen = false
                exportTitle = state.room.title
                exportLauncher.launch(MeetingMarkdownExporter.defaultFileName(state.room.title))
            },
            onOpenSettings = { managementOpen = false; onOpenSettings() },
            onDismiss = { managementOpen = false },
        )
    }

    if (editRoomOpen) {
        MeetingRoomEditSheet(
            state = state,
            onRequestNewWorkflowRound = { requestNewWorkflowRound() },
            onDismiss = { editRoomOpen = false },
        )
    }
}

@Composable
private fun MeetingRoomLoading(modifier: Modifier = Modifier) {
    ListEmptyState(
        title = stringResource(R.string.meeting_room_loading),
        icon = Icons.Rounded.Groups,
        modifier = modifier,
    )
}
