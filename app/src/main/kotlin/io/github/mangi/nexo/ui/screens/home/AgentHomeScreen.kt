package io.github.mangi.nexo.ui.screens.home

import io.github.mangi.nexo.application.conversation.AgentConversationStore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import io.github.mangi.nexo.ui.components.AgentChatBody
import io.github.mangi.nexo.ui.components.AgentConversationLoadState
import io.github.mangi.nexo.ui.components.LocalRoleplayChat
import io.github.mangi.nexo.ui.components.LocalAgentBrowserSession
import io.github.mangi.nexo.agent.browser.BrowserSessionRegistry
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.agent.skill.SkillCompatibilityChecker
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.ui.components.ConversationStage
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions.Action
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.zhh_lgtm.nexo.ui.chat.ConversationHistoryLoadState
import io.github.mangi.nexo.ui.model.AgentHomeAction
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.mangi.nexo.ui.model.SkillChoiceUi
import io.github.mangi.nexo.ui.model.TailOverlayList
import io.github.mangi.nexo.ui.model.roleplayChatUi
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * AgentChatHome：首屏为聊天主舞台。
 *
 * 顶部入口统一由 [io.github.mangi.nexo.ui.app.AgentAppShell] 提供，
 * 本 Screen 只负责消息流、Run trace、工具摘要和底部输入框。
 */
@Composable
internal fun AgentHomeScreen(
    state: AgentChatHomeUiState,
    modelPickerState: AgentModelPickerUiState,
    conversationKey: String?,
    onAction: (AgentHomeAction) -> Unit,
    onSubmitMessage: (String, Boolean) -> Boolean,
    onSubmitWithReceipt: (String, Boolean, (Boolean) -> Unit) -> Unit,
    onToggleRunPause: () -> Unit = {},
    onNewConversation: () -> Unit,
    onOpenMcp: () -> Unit = {},
    onOpenTools: () -> Unit = {},
    onDirectMedia: ((String, Action) -> Boolean)? = null,
    onSaveWorkflowGoal: (suspend (String, io.github.mangi.nexo.agent.workflow.OwnerGoalEdit) -> Unit)? = null,
    onContinueWorkflow: (io.github.mangi.nexo.agent.runtime.WorkflowCommand) -> Boolean = { false },
    onRetryFailure: (suspend (String) -> io.github.mangi.nexo.application.conversation.RetryReview?)? = null,
    isLoadingConversation: Boolean = false,
    isRunPaused: Boolean = false,
    conversationLoadFailed: Boolean = false,
    historyLoadState: ConversationHistoryLoadState = ConversationHistoryLoadState.Idle,
    isDrawerOpen: Boolean = false,
    pauseEmptyStage: Boolean = isDrawerOpen,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // Only assistant text or reasoning can be represented as a streaming overlay.
    val questionMessages = (state.messages as? TailOverlayList)?.prefix ?: state.messages
    val liveQuestionNodes = remember(questionMessages) {
        questionMessages.filterIsInstance<io.github.mangi.nexo.ui.model.UserMessageUi>()
            .map { io.github.mangi.nexo.ui.components.ConversationQuestionNode(it.id, it.content.take(160)) }
    }
    val questionIndexResult by produceState<Pair<String?, List<io.github.mangi.nexo.ui.components.ConversationQuestionNode>>>(
        conversationKey to emptyList(), conversationKey, liveQuestionNodes, state.isStreaming,
    ) {
        val nodes = try {
            conversationKey?.let { id -> io.github.mangi.nexo.data.repository.ConversationQuestionRepository.index(context, id) }
                .orEmpty().map { io.github.mangi.nexo.ui.components.ConversationQuestionNode(it.id, it.label) }
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { emptyList() }
        value = conversationKey to nodes
    }
    val questionIndex = questionIndexResult.second.takeIf { questionIndexResult.first == conversationKey }.orEmpty()
    val questionNodes = remember(questionIndex, liveQuestionNodes) {
        // Live assistant tokens leave the user-node list structurally equal, so merging the
        // full historical index happens only when a question itself changes.
        (questionIndex + liveQuestionNodes).distinctBy { it.id }
    }
    var skillRefreshKey by remember { mutableIntStateOf(0) }
    val skillLoad by produceState<Result<List<SkillChoiceUi>>?>(null, context, skillRefreshKey) {
        value = try {
            val choices = withContext(Dispatchers.IO) {
                SkillRuntime.createIndexService(context).listInstalledSkills()
                    .filter { SkillCompatibilityChecker.evaluate(it).available }
                    .map { SkillChoiceUi(it.id, it.name) }
            }
            Result.success(choices)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    val availableSkills = skillLoad?.getOrNull().orEmpty()
    val unavailableLabel = stringResource(io.github.mangi.nexo.R.string.chat_unavailable_skill)
    val skillChoices = remember(availableSkills, state.selectedSkillIds, unavailableLabel) {
        availableSkills + state.selectedSkillIds
            .filterNot { selectedId -> availableSkills.any { it.id == selectedId } }
            .map { id -> SkillChoiceUi(id, "$id · $unavailableLabel") }
    }
    val tracksWorkflow = state.workflowMode != io.github.zhh_lgtm.nexo.application.api.WorkflowMode.SIMPLE
    val workflowSnapshot by produceState<WorkflowSnapshot?>(null, conversationKey, tracksWorkflow) {
        value = null
        val id = conversationKey?.takeIf { tracksWorkflow && it.isNotBlank() } ?: return@produceState
        GoalPlanNotepadStore.get(context).observeSnapshot(id).collect { value = it }
    }
    val conversationContextWindowOverride by produceState<Int?>(null, conversationKey) {
        value = null
        val id = conversationKey?.takeIf { it.isNotBlank() } ?: return@produceState
        io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
            .observeContextWindowOverride(context, id)
            .collect { value = it }
    }
    // LocalWorkflowGoalEditor 是 staticCompositionLocalOf；未记忆化的挂起 lambda 会在每次流式重组时强行失效整棵聊天子树。
    val saveGoal: (suspend (io.github.mangi.nexo.agent.workflow.OwnerGoalEdit) -> Unit)? =
        remember(conversationKey, onSaveWorkflowGoal) {
            if (conversationKey != null && onSaveWorkflowGoal != null) {
                { edit -> onSaveWorkflowGoal(conversationKey, edit) }
            } else {
                null
            }
        }
    androidx.compose.runtime.CompositionLocalProvider(
        io.github.mangi.nexo.ui.screens.control.LocalRunInputChatId provides conversationKey,
        io.github.mangi.nexo.ui.components.LocalWorkflowGoalEditor provides saveGoal,
        io.github.mangi.nexo.ui.components.LocalWorkflowContinuation provides onContinueWorkflow,
        io.github.mangi.nexo.ui.components.LocalRetryFailure provides onRetryFailure,
    ) {
    ConversationStage(ConversationSubject.chat(conversationKey)) {
        if (!state.isConversationLoaded) {
            AgentConversationLoadState(
                isLoading = isLoadingConversation,
                failed = conversationLoadFailed,
                onRetry = { onAction(AgentHomeAction.RetryConversationLoad) },
                modifier = modifier,
            )
        } else {
            val browser = remember(conversationKey) {
                appBrowserSessions.get(conversationKey ?: BrowserSessionRegistry.MANUAL_SESSION_KEY)
            }
            val roleplayUi = remember(state.roleplay) { state.roleplayChatUi() }
            val canNavigateQuestions = state.messageEdit == null
            val questionNavigation = remember(context, conversationKey, questionNodes, canNavigateQuestions) {
                io.github.mangi.nexo.ui.components.ConversationQuestionNavigation(
                    conversationKey,
                    questionNodes,
                    { id, page -> conversationKey?.let { AgentConversationStore.questionWindow(context, it, id, page) }.orEmpty() },
                    canNavigateQuestions,
                )
            }
            CompositionLocalProvider(
                LocalRoleplayChat provides roleplayUi,
                LocalAgentBrowserSession provides browser,
                io.github.mangi.nexo.ui.components.LocalConversationQuestionNavigation provides questionNavigation,
            ) {
                val p2Screen = io.github.mangi.nexo.ui.screens.plugin2.rememberPlugin2TakeoverScreen(
                    io.github.mangi.nexo.agent.plugin2.Plugin2ScreenTargets.CHAT,
                )
                if (p2Screen != null) {
                    io.github.mangi.nexo.ui.screens.plugin2.Plugin2DslScreen(entry = p2Screen, modifier = modifier)
                } else {
                AgentChatBody(
                    messages = state.messages,
                    modelPickerState = modelPickerState,
                    conversationContextWindowOverride = conversationContextWindowOverride,
                    isCompacting = state.isCompacting,
                    input = state.input,
                    isStreaming = state.isStreaming,
                    isRunPaused = isRunPaused,
                    onToggleRunPause = onToggleRunPause,
                    reasoningEffort = state.reasoningEffort,
                    workflowMode = state.workflowMode,
                    selectedSkillIds = state.selectedSkillIds,
                    availableSkills = skillChoices,
                    skillChoicesLoading = skillLoad == null,
                    skillChoicesLoadFailed = skillLoad?.isFailure == true,
                    onRetrySkillChoices = { skillRefreshKey++ },
                    onSelectedSkillIdsChange = { onAction(AgentHomeAction.SelectedSkillIdsChanged(it)) },
                    workflowSnapshot = workflowSnapshot?.takeIf { it.scopeId == conversationKey },
                    availableReasoningEfforts = state.availableReasoningEfforts,
                    pendingImages = state.pendingImages,
                    pendingFileReferences = state.pendingFileReferences,
                    queuedMessages = state.queuedMessages,
                    inputSyncVersion = state.inputSyncVersion,
                    onInputSyncApplied = { version, text ->
                        onAction(AgentHomeAction.InputSyncApplied(conversationKey, version, text))
                    },
                    focusInputOnSync = state.focusInputOnSync,
                    messageEdit = state.messageEdit,
                    onReasoningEffortChange = { onAction(AgentHomeAction.ReasoningEffortChanged(it)) },
                    onWorkflowModeChange = { onAction(AgentHomeAction.WorkflowModeChanged(it)) },
                    onCompactContext = { onAction(AgentHomeAction.CompactContext) },
                    onConfigureContextBudget = { onAction(AgentHomeAction.ConfigureContextBudget) },
                    canCompactContext = state.canCompactContext,
                    onModelSelected = { onAction(AgentHomeAction.ModelSelected(it)) },
                    onDirectMedia = onDirectMedia,
                    onSubmit = { text -> onSubmitMessage(text, false) },
                    onInterruptAndSubmit = { text -> onSubmitMessage(text, true) },
                    onSubmitWithReceipt = onSubmitWithReceipt,
                    onSteerQueuedMessage = { id -> onAction(AgentHomeAction.SteerQueuedMessage(id)) },
                    onRecallQueuedMessage = { id, draft -> onAction(AgentHomeAction.RecallQueuedMessage(id, draft)) },
                    onRemoveQueuedMessage = { id -> onAction(AgentHomeAction.RemoveQueuedMessage(id)) },
                    onStop = { onAction(AgentHomeAction.StopRun) },
                    onAttachImage = { uri -> onAction(AgentHomeAction.ImageAttached(uri)) },
                    onRemoveImage = { id -> onAction(AgentHomeAction.RemoveImage(id)) },
                    onAttachFiles = { uris -> onAction(AgentHomeAction.FilesAttached(uris)) },
                    onAttachFolder = { uri -> onAction(AgentHomeAction.FolderAttached(uri)) },
                    onAttachFilePath = { path -> onAction(AgentHomeAction.FilePathAttached(path)) },
                    onRemoveFileReference = { id -> onAction(AgentHomeAction.RemoveFileReference(id)) },
                    onEditMessage = { id -> onAction(AgentHomeAction.EditMessage(id)) },
                    onCancelMessageEdit = { onAction(AgentHomeAction.CancelMessageEdit) },
                    onDeleteMessage = { id -> onAction(AgentHomeAction.DeleteMessage(id)) },
                    onRegenerateMessage = { id -> onAction(AgentHomeAction.RegenerateMessage(id)) },
                    onForkMessage = { id -> onAction(AgentHomeAction.ForkMessage(id)) },
                    onCreateTaskFromMessage = { id -> onAction(AgentHomeAction.CreateTaskFromMessage(id)) },
                    onSelectReplyCandidate = { id, index -> onAction(AgentHomeAction.SelectReplyCandidate(id, index)) },
                    onSuggestionClick = { prompt ->
                        onAction(AgentHomeAction.SubmitMessage(prompt))
                    },
                    onRunTraceClick = { onAction(AgentHomeAction.ExpandRunTrace) },
                    onOpenPermissions = { onAction(AgentHomeAction.OpenPermissions) },
                    onOpenBrowser = { onAction(AgentHomeAction.OpenBrowser) },
                    onNewConversation = onNewConversation,
                    onOpenMcp = onOpenMcp,
                    onOpenTools = onOpenTools,
                    onOpenSettings = { onAction(AgentHomeAction.OpenSettings) },
                    hasEarlierMessages = state.hasEarlierMessages,
                    messageStartIndex = state.messageStartIndex,
                    historyLoadState = historyLoadState,
                    onLoadEarlierMessages = { onAction(AgentHomeAction.LoadEarlierMessages) },
                    onHistoryViewportChanged = { onAction(AgentHomeAction.HistoryViewportChanged(it)) },
                    isDrawerOpen = isDrawerOpen,
                    pauseEmptyStage = pauseEmptyStage,
                    modifier = modifier,
                )
                }
            }
        }
    }
}
}
