package io.github.mangi.nexo.ui.app

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.fork.meeting.MeetingRoomEntity
import io.github.mangi.nexo.ui.components.ConversationInsightsPaneScaffold
import io.github.mangi.nexo.ui.components.HomeSwipeGestureAction
import io.github.mangi.nexo.ui.components.HomeSwipeGesturePolicy
import io.github.mangi.nexo.ui.components.RoleplayChatUi
import io.github.mangi.nexo.ui.components.SubjectArtifactPreview
import io.github.mangi.nexo.ui.model.AgentHomeAction
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.screens.conversations.ConversationInsightsScreen
import io.github.mangi.nexo.ui.screens.home.AgentHomeScreen
import io.github.mangi.nexo.ui.screens.meeting.MeetingRoomConversationStage
import io.github.mangi.nexo.ui.screens.tasks.AutomationConversationDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.nav.core.NavEntryBuilder

internal fun NavEntryBuilder.registerHomeDestination(
    controller: AgentRootController,
    agentState: AgentAppState,
    activeMeetingRoom: MeetingRoomEntity?,
    selectedChatId: String?,
    chatCharacter: RoleplayChatUi?,
    exportLaunchers: AgentRootExportLaunchers,
    requestExecutionNotifications: () -> Unit,
    uiScope: CoroutineScope,
) {
    // 首页拥有自己的中央模式切换与右侧详情手势，导航返回滑动不能参与竞争。
    entry<AppRoute.Home>() {
        val context = LocalContext.current
        val insightMeetingRoomId = controller.activeMeetingRoomId.orEmpty()
        val insightConversationId = selectedChatId.orEmpty()
        var insightArtifactPreview by remember(insightConversationId, insightMeetingRoomId) {
            mutableStateOf<String?>(null)
        }
        insightArtifactPreview?.let { id ->
            SubjectArtifactPreview(id) { insightArtifactPreview = null }
        }
        val homeGestureAppearance = LocalAppearanceSettings.current.normalized()
        val homeModeSwipeEnabled = homeGestureAppearance.homeModeSwipeEnabled
        ConversationInsightsPaneScaffold(
            subjectKey = if (insightMeetingRoomId.isNotBlank()) "meeting:$insightMeetingRoomId" else "chat:$insightConversationId",
            enabled = controller.backStack.lastOrNull() == AppRoute.Home && !controller.conversationPaneOpen,
            topDeadZoneFraction = if (homeModeSwipeEnabled) {
                HomeSwipeGesturePolicy.LOWER_ZONE_START_FRACTION
            } else {
                HomeSwipeGesturePolicy.INSIGHTS_NO_MODE_SWITCH_TOP_FRACTION
            },
            paneContent = { dismiss ->
                ConversationInsightsScreen(
                    conversationId = insightConversationId,
                    meetingRoomId = insightMeetingRoomId,
                    onBack = dismiss,
                    onRunClick = { controller.pushRoute(AppRoute.AgentMetricDetail(it)) },
                    onArtifactClick = { insightArtifactPreview = it },
                )
            },
        ) { insightPaneActive ->
            val insightSwipeThreshold = with(LocalDensity.current) {
                homeGestureAppearance.homeModeSwipeThresholdDp.dp.toPx()
            }
            EntryBackHandler(
                enabled = controller.activeMeetingRoomId != null && !controller.conversationPaneOpen &&
                    !insightPaneActive && controller.backStack.lastOrNull() == AppRoute.Home,
            ) {
                controller.exitMeetingToChat()
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(
                        controller.activeMeetingRoomId,
                        controller.conversationPaneOpen,
                        insightPaneActive,
                        insightSwipeThreshold,
                        homeModeSwipeEnabled,
                    ) {
                        if (
                            !homeModeSwipeEnabled ||
                            controller.conversationPaneOpen ||
                            insightPaneActive ||
                            controller.backStack.lastOrNull() != AppRoute.Home
                        ) {
                            return@pointerInput
                        }
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val gestureStartX = down.position.x
                            val gestureStartY = down.position.y
                            // Lower gestures belong exclusively to the two continuous side panes.
                            if (gestureStartY >= size.height * HomeSwipeGesturePolicy.LOWER_ZONE_START_FRACTION) return@awaitEachGesture
                            val slop = viewConfiguration.touchSlop
                            var gestureDistance = 0f
                            var acquired = false
                            var cancelled = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) {
                                    cancelled = true
                                    break
                                }
                                if (!change.pressed) break
                                if (!acquired) {
                                    val totalDx = change.position.x - gestureStartX
                                    val totalDy = change.position.y - gestureStartY
                                    // Yield immediately to vertical list scrolls (including diagonal thumb arcs).
                                    if (kotlin.math.abs(totalDy) > slop && kotlin.math.abs(totalDy) >= kotlin.math.abs(totalDx)) {
                                        return@awaitEachGesture
                                    }
                                    if (kotlin.math.abs(totalDx) > slop && kotlin.math.abs(totalDx) > kotlin.math.abs(totalDy) * 1.4f) {
                                        acquired = true
                                        gestureDistance = totalDx
                                        change.consume()
                                    }
                                } else {
                                    val delta = change.positionChange().x
                                    if (delta != 0f) {
                                        gestureDistance += delta
                                        change.consume()
                                    }
                                }
                            }
                            if (!acquired || cancelled) return@awaitEachGesture
                            when (
                                HomeSwipeGesturePolicy.classify(
                                    startX = gestureStartX,
                                    width = size.width.toFloat(),
                                    totalDragX = gestureDistance,
                                    thresholdPx = insightSwipeThreshold,
                                    startY = gestureStartY,
                                    height = size.height.toFloat(),
                                )
                            ) {
                                HomeSwipeGestureAction.SwitchConversationMeeting -> {
                                    controller.selectHomeMode(showMeetings = controller.activeMeetingRoomId == null)
                                }
                                else -> Unit
                            }
                        }
                    },
            ) {
                AgentRootRoutedShell(
                    route = AppRoute.Home,
                    controller = controller,
                    agentState = agentState,
                    activeMeetingRoom = activeMeetingRoom,
                    chatCharacter = chatCharacter,
                    exportLaunchers = exportLaunchers,
                    uiScope = uiScope,
                    homeGesturesEnabled = !insightPaneActive,
                ) {
                    val activeRoomId = controller.activeMeetingRoomId
                    if (activeRoomId != null) {
                        MeetingRoomConversationStage(
                            roomId = activeRoomId,
                            onDeleted = controller::exitMeetingToChat,
                            onArchived = {
                                controller.activeMeetingRoomId = null
                                controller.conversationPaneShowsMeetings = true
                                controller.meetingArchiveViewOpen = true
                            },
                            onOpenSettings = { controller.pushRoute(AppRoute.MeetingSettings) },
                            onCreateTaskFromSummary = { mRoomId, summaryText ->
                                controller.openTaskCenterWithDraft(
                                    AutomationConversationDraft(
                                        prompt = "根据以下会议室汇总结论创建并执行自动任务：\n\n${summaryText.take(6000)}",
                                        memorySubject = "meeting:$mRoomId",
                                        omittedAttachments = false,
                                    ),
                                )
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        AgentHomeScreen(
                            state = agentState.homeState,
                            modelPickerState = agentState.modelPickerState,
                            conversationKey = selectedChatId,
                            onNewConversation = controller::createConversation,
                            onOpenMcp = { controller.pushRoute(AppRoute.McpServers) },
                            onOpenTools = { controller.pushRoute(AppRoute.Tools) },
                            onDirectMedia = { text, action ->
                                requestExecutionNotifications()
                                agentState.sendDirectMedia(text, action)
                            },
                            onSaveWorkflowGoal = agentState::saveWorkflowGoal,
                            onAction = { action ->
                                dispatchAgentHomeAction(
                                    action = action,
                                    context = context,
                                    controller = controller,
                                    agentState = agentState,
                                    requestExecutionNotifications = requestExecutionNotifications,
                                    uiScope = uiScope,
                                )
                            },
                            isLoadingConversation = agentState.isLoadingConversation,
                            onSubmitMessage = { text, interrupt ->
                                requestExecutionNotifications()
                                if (interrupt) agentState.interruptAndSendCurrentMessage(text)
                                else agentState.sendCurrentMessage(text)
                            },
                            onSubmitWithReceipt = { text, interrupt, settled ->
                                requestExecutionNotifications()
                                agentState.submitComposerMessage(text, interrupt, settled)
                            },
                            isRunPaused = agentState.isCurrentRunPaused(),
                            onToggleRunPause = { agentState.setCurrentRunPaused(!agentState.isCurrentRunPaused()) },
                            conversationLoadFailed = agentState.conversationLoadFailed,
                            historyLoadState = agentState.historyLoadState,
                            isDrawerOpen = controller.conversationPaneOpen || insightPaneActive,
                            pauseEmptyStage = controller.conversationPaneOpen ||
                                insightPaneActive ||
                                controller.backStack.lastOrNull() != AppRoute.Home,
                        )
                    }
                }
            }
        }
    }
}

private fun dispatchAgentHomeAction(
    action: AgentHomeAction,
    context: Context,
    controller: AgentRootController,
    agentState: AgentAppState,
    requestExecutionNotifications: () -> Unit,
    uiScope: CoroutineScope,
) {
    when (action) {
        is AgentHomeAction.ReasoningEffortChanged -> agentState.updateReasoningEffort(action.effort)
        is AgentHomeAction.WorkflowModeChanged -> agentState.updateWorkflowMode(action.mode)
        is AgentHomeAction.SelectedSkillIdsChanged -> agentState.updateSelectedSkillIds(action.skillIds)
        AgentHomeAction.CompactContext -> agentState.compactCurrentContext()
        AgentHomeAction.ConfigureContextBudget -> {
            controller.contextBudgetConversationId = agentState.conversationPaneState.selectedConversationId
        }
        AgentHomeAction.LoadEarlierMessages -> agentState.loadEarlierMessages()
        is AgentHomeAction.ForkMessage -> agentState.createConversationBranch(action.id)
        is AgentHomeAction.CreateTaskFromMessage -> {
            val conversationId = agentState.conversationPaneState.selectedConversationId
            val message = agentState.homeState.messages.filterIsInstance<UserMessageUi>()
                .firstOrNull { it.id == action.id }
            if (
                !controller.preparingConversationTask &&
                conversationId != null &&
                message != null &&
                !agentState.homeState.isStreaming
            ) {
                val parsed = AgentFileReferencePromptCodec.parse(message.content)
                if (parsed.request.isNotBlank()) {
                    controller.preparingConversationTask = true
                    uiScope.launch {
                        try {
                            controller.openTaskCenterWithDraft(
                                AutomationConversationDraft(
                                    prompt = parsed.request,
                                    memorySubject = "conversation:$conversationId",
                                    omittedAttachments = message.images.isNotEmpty() || parsed.references.isNotEmpty(),
                                ),
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(context, R.string.chat_create_automation_failed, Toast.LENGTH_SHORT).show()
                        } finally {
                            controller.preparingConversationTask = false
                        }
                    }
                }
            }
        }
        is AgentHomeAction.HistoryViewportChanged -> agentState.updateHistoryViewport(action.atLatest)
        AgentHomeAction.RetryConversationLoad -> agentState.retryConversationLoad()
        is AgentHomeAction.ModelSelected -> agentState.selectModel(action.modelId)
        is AgentHomeAction.InputSyncApplied -> agentState.consumeInputSync(
            action.conversationId,
            action.version,
            action.text,
        )
        is AgentHomeAction.InsertNotebookReference -> uiScope.launch {
            val inserted = runCatching {
                agentState.insertPluginDraft(action.conversationId, action.text)
            }.getOrDefault(false)
            if (!inserted) {
                Toast.makeText(context, "会话已切换，未插入笔记引用，请回到目标会话重试", Toast.LENGTH_LONG).show()
            }
        }
        is AgentHomeAction.SubmitMessage -> {
            requestExecutionNotifications()
            agentState.sendCurrentMessage(action.text)
        }
        is AgentHomeAction.InterruptAndSubmitMessage -> {
            requestExecutionNotifications()
            agentState.interruptAndSendCurrentMessage(action.text)
        }
        is AgentHomeAction.SteerQueuedMessage -> {
            requestExecutionNotifications()
            agentState.steerQueuedMessage(action.id)
        }
        is AgentHomeAction.RecallQueuedMessage -> agentState.recallQueuedMessage(action.id, action.currentDraftText)
        is AgentHomeAction.RemoveQueuedMessage -> agentState.removeQueuedMessage(action.id)
        AgentHomeAction.StopRun -> agentState.stopCurrentRun()
        is AgentHomeAction.ImageAttached -> agentState.attachImage(action.uri)
        is AgentHomeAction.RemoveImage -> agentState.removePendingImage(action.id)
        is AgentHomeAction.FilesAttached -> agentState.attachFiles(action.uris)
        is AgentHomeAction.FolderAttached -> agentState.attachFolder(action.uri)
        is AgentHomeAction.FilePathAttached -> agentState.attachFilePath(action.path)
        is AgentHomeAction.RemoveFileReference -> agentState.removePendingFileReference(action.id)
        is AgentHomeAction.EditMessage -> agentState.beginMessageEdit(action.id)
        AgentHomeAction.CancelMessageEdit -> agentState.cancelMessageEdit()
        is AgentHomeAction.DeleteMessage -> {
            agentState.messageRevisionImpact(action.id)?.let { impact ->
                controller.messageDeleteTarget = MessageMutationTarget(action.id, impact.laterTurnCount)
            }
        }
        is AgentHomeAction.RegenerateMessage -> {
            val impact = agentState.messageRevisionImpact(action.id)
            if (agentState.homeState.roleplay != null || impact?.laterTurnCount == 0) {
                agentState.regenerateMessage(action.id)
            } else if (impact != null) {
                controller.messageRegenerateTarget = MessageMutationTarget(action.id, impact.laterTurnCount)
            }
        }
        is AgentHomeAction.SelectReplyCandidate -> agentState.selectReplyCandidate(action.id, action.index)
        AgentHomeAction.OpenTools -> controller.pushRoute(AppRoute.Tools)
        AgentHomeAction.OpenSkills -> controller.pushRoute(AppRoute.CapabilityCenter)
        AgentHomeAction.OpenPermissions -> controller.pushRoute(AppRoute.Permissions)
        AgentHomeAction.OpenSystemEnhance -> controller.pushRoute(AppRoute.SystemEnhance)
        AgentHomeAction.OpenSettings -> controller.pushRoute(AppRoute.Settings)
        AgentHomeAction.OpenBrowser -> controller.openConversationBrowser()
        AgentHomeAction.ExpandRunTrace -> Unit
    }
}
