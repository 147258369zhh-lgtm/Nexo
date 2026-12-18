package io.github.mangi.nexo.ui.components

import android.widget.Toast
import androidx.compose.foundation.focusable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import io.github.mangi.nexo.agent.voice.ComposerVoiceCapture
import io.github.mangi.nexo.agent.workflow.transcribeComposerSpeech
import io.github.mangi.nexo.ui.voice.rememberSpeechReadiness
import io.github.mangi.nexo.agent.workflow.NotebookRecording
import io.github.mangi.nexo.agent.workflow.NotebookRepository
import io.github.mangi.nexo.ui.voice.ComposerVoiceDestination
import io.github.mangi.nexo.ui.voice.ComposerVoiceDropOverlay
import io.github.mangi.nexo.ui.voice.ComposerVoiceDropTarget
import io.github.mangi.nexo.ui.voice.ComposerVoiceGestureState
import io.github.mangi.nexo.ui.voice.SpeechLifecycle
import io.github.mangi.nexo.ui.voice.composerVoiceGesture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import io.github.mangi.nexo.ui.voice.SpeechDictationButton
import io.github.mangi.nexo.ui.voice.SpeechInputFeedback
import io.github.mangi.nexo.ui.voice.rememberSpeechInput
import io.github.mangi.nexo.ui.voice.SpeechDictationOverlay
import io.github.mangi.nexo.ui.voice.SpeechDraftInsertion
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.ManageSearch
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions.Action
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.SubjectFilesRepository
import io.github.mangi.nexo.data.repository.SubjectMediaTasksRepository
import io.github.mangi.nexo.agent.voice.AgentVoiceRoute
import androidx.compose.runtime.produceState
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.ui.model.AgentContextUsageUi
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.mangi.nexo.ui.model.QueuedMessageUi
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.ListPopupDefaults
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowListPopup as WindowListPopup
import androidx.compose.ui.semantics.role
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.dp

/** The parent already applies the horizontal safe area to both the header and the input. */
@Composable
internal fun ComposerConversationHeader(
    mode: WorkflowMode,
    permissionMode: AgentPermissionMode,
    enabled: Boolean,
    onOpenControls: () -> Unit,
    onAnchor: (left: Int, top: Int) -> Unit,
    newConversation: @Composable () -> Unit,
) {
    Layout(
        modifier = Modifier.fillMaxWidth().onGloballyPositioned {
            val anchor = it.positionInWindow()
            onAnchor(anchor.x.roundToInt(), anchor.y.roundToInt())
        }.padding(bottom = 6.dp),
        content = {
            newConversation()
            AgentSessionStatusStrip(
                mode = mode,
                permissionMode = permissionMode,
                enabled = enabled,
                onModeClick = onOpenControls,
                onPermissionClick = onOpenControls,
            )
        },
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val button = children[0].measure(loose)
        val controls = children[1].measure(loose)
        val width = constraints.maxWidth
        val gap = 6.dp.roundToPx()
        val x = (width - button.width) / 2
        val wrap = x < controls.width + gap
        val height = if (wrap) controls.height + gap + button.height else maxOf(button.height, controls.height)
        layout(width, height) {
            // Use the physical left edge in both layout directions, just like the popup anchor.
            controls.place(0, if (wrap) 0 else (height - controls.height) / 2)
            button.place(x, if (wrap) height - button.height else (height - button.height) / 2)
        }
    }
}

@Composable
private fun AgentSessionStatusStrip(
    mode: WorkflowMode,
    permissionMode: AgentPermissionMode,
    enabled: Boolean,
    onModeClick: () -> Unit,
    onPermissionClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeTokens = io.github.mangi.nexo.ui.app.LocalNexoThemeTokens.current
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .height(30.dp)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.92f, label = "session-status-strip")
            .nexoGlassSurface(
                cornerRadius = 15.dp,
                elevated = false,
                shadowElevation = 1.5.dp,
                scaleCorner = false,
            )
            .padding(horizontal = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentSessionStatusIconSegment(
            icon = mode.semanticIcon,
            contentDescription = "${mode.title}（切换运行模式）",
            accent = mode.accent,
            enabled = enabled,
            onClick = onModeClick,
        )
        Box(
            modifier = Modifier
                .width(themeTokens.border.hairlineWidth)
                .height(12.dp)
                .background(themeTokens.border.dividerColor),
        )
        AgentSessionStatusIconSegment(
            icon = permissionMode.semanticIcon,
            contentDescription = "${permissionMode.settingsLabel}（切换审批权限）",
            accent = permissionMode.accent,
            enabled = enabled,
            onClick = onPermissionClick,
        )
    }
}

@Composable
private fun AgentSessionStatusIconSegment(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    accent: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val animatedAccent by animateColorAsState(
        targetValue = if (enabled) accent else accent.copy(alpha = 0.45f),
        animationSpec = tween(220),
        label = "status-seg-accent",
    )
    Box(
        modifier = Modifier
            .size(22.dp)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.86f, label = "status-seg-icon")
            .clip(CircleShape)
            .background(animatedAccent.copy(alpha = 0.14f))
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                enabled = enabled,
                onClick = onClick,
            )
            .semantics {
                this.contentDescription = contentDescription
                this.role = androidx.compose.ui.semantics.Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = icon,
            transitionSpec = {
                (fadeIn(tween(150)) + scaleIn(NexoMotion.jellyBounceSpring(), initialScale = 0.72f))
                    .togetherWith(fadeOut(tween(90)) + scaleOut(tween(90), targetScale = 0.76f))
            },
            label = "status-seg-glyph",
        ) { currentIcon ->
            Icon(
                imageVector = currentIcon,
                contentDescription = null,
                tint = animatedAccent,
                modifier = Modifier.size(14.5.dp),
            )
        }
    }
}

/**
 * Agent 输入器始终保持同一空间结构，聚焦、输入和执行过程只改变状态，不搬动操作入口。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentChatInputBar(
    input: String,
    modelPickerState: AgentModelPickerUiState,
    isCompacting: Boolean,
    contextUsage: AgentContextUsageUi,
    showContextUsage: Boolean,
    isStreaming: Boolean,
    reasoningEffort: ReasoningEffort,
    workflowMode: WorkflowMode = WorkflowMode.CHAT,
    selectedSkillIds: List<String> = emptyList(),
    availableSkills: List<io.github.mangi.nexo.ui.model.SkillChoiceUi> = emptyList(),
    onSelectedSkillIdsChange: (List<String>) -> Unit = {},
    skillChoicesLoading: Boolean = false,
    skillChoicesLoadFailed: Boolean = false,
    onRetrySkillChoices: () -> Unit = {},
    availableReasoningEfforts: List<ReasoningEffort>,
    pendingImages: List<PendingImageUi>,
    pendingFileReferences: List<PendingFileReferenceUi>,
    queuedMessages: List<QueuedMessageUi> = emptyList(),
    inputSyncVersion: Int = 0,
    onInputSyncApplied: (Int, String) -> Unit = { _, _ -> },
    focusInputOnSync: Boolean = true,
    isEditingMessage: Boolean,
    editHasLaterTurns: Boolean,
    preserveFollowingMessages: Boolean,
    onReasoningEffortChange: (ReasoningEffort) -> Unit,
    onWorkflowModeChange: (WorkflowMode) -> Unit = {},
    onCompactContext: () -> Unit,
    onConfigureContextBudget: () -> Unit = {},
    canCompactContext: Boolean,
    onModelSelected: (String) -> Unit,
    onDirectMedia: ((String, Action) -> Boolean)? = null,
    onSubmitWithReceipt: (String, Boolean, (Boolean) -> Unit) -> Unit,
    onSteerQueuedMessage: (String) -> Unit = {},
    onRecallQueuedMessage: (String, String) -> Unit = { _, _ -> },
    onRemoveQueuedMessage: (String) -> Unit = {},
    onStop: () -> Unit,
    onAttachImage: (String) -> Unit,
    onRemoveImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onRemoveFileReference: (String) -> Unit,
    onCancelMessageEdit: () -> Unit,
    onNewConversation: () -> Unit = {},
    onOpenMcp: (() -> Unit)? = null,
    onOpenTools: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val hapticFeedback = LocalHapticFeedback.current
    val focusRequester = remember { FocusRequester() }
    val draftEditor = rememberConversationEditor(initialText = if (isEditingMessage) "" else input)
    val draftStatus by draftEditor.status.collectAsStateWithLifecycle()
    val displayedMode = if (isEditingMessage) workflowMode else draftEditor.preset?.mode ?: workflowMode
    // Editing a historical message never overwrites the unsent draft for this conversation.
    val editFieldState = rememberTextFieldState(initialText = input)
    val textFieldState = if (isEditingMessage) editFieldState else draftEditor.field
    val speechSettings by remember { SpeechSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val recognitionEnabled = speechSettings?.recognitionEnabled == true
    val recognitionReadiness by rememberSpeechReadiness(speechSettings)
    val permissionMode by AgentPermissionPolicy.modeFlow()
        .collectAsStateWithLifecycle(initialValue = AgentPermissionMode.SMART_APPROVAL)
    val settingsScope = rememberCoroutineScope()
    var showSessionControls by remember { mutableStateOf(false) }
    var voicePanelOpen by remember { mutableStateOf(false) }
    val speechInsertion = remember(textFieldState) { SpeechDraftInsertion(textFieldState) }
    val dictation = rememberSpeechInput(onPreview = { preview ->
        if (speechInsertion.update(preview) && !isEditingMessage) draftEditor.onUserEdit()
    }) { recognized ->
        if (speechInsertion.commit(recognized) && !isEditingMessage) draftEditor.onUserEdit()
    }
    val context = LocalContext.current
    val stopAccessibilityLabel = stringResource(R.string.chat_stop)
    val holdVoice = remember(draftEditor) { ComposerVoiceGestureState() }
    var voiceDelivery by remember(draftEditor) { mutableStateOf<Job?>(null) }
    val submitVoice by rememberUpdatedState(onSubmitWithReceipt)
    val currentDraftReady by rememberUpdatedState(draftStatus != ConversationDraftStatus.LOADING && draftStatus != ConversationDraftStatus.LOAD_FAILED)
    fun cancelHeldVoice() {
        holdVoice.capture?.cancel()
        holdVoice.capture = null
        holdVoice.throwFrom = null
        holdVoice.transcribing = false
        voiceDelivery?.cancel()
        voiceDelivery = null
    }
    SpeechLifecycle(::cancelHeldVoice)
    DisposableEffect(holdVoice) { onDispose { cancelHeldVoice() } }
    fun voiceMessage(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun startHeldVoice(): Boolean {
        if (voiceDelivery?.isActive == true || voicePanelOpen || dictation.state.value.active || NotebookRecording.state.value.active) return false
        holdVoice.pointer.value = Offset.Zero
        holdVoice.throwFrom = null
        if (!recognitionReadiness.ready && recognitionReadiness.label != "正在检查配置") voiceMessage("识别不可用 · 上滑可保存录音")
        holdVoice.capture = ComposerVoiceCapture(context)
        return true
    }
    fun releaseHeldVoice(destination: ComposerVoiceDestination, point: Offset) {
        val capture = holdVoice.capture ?: return
        holdVoice.capture = null
        val toNotebook = destination == ComposerVoiceDestination.NOTEBOOK
        capture.stop()
        if (toNotebook) holdVoice.throwFrom = point else holdVoice.transcribing = true
        // Once the notebook drop has been accepted, persist it even if the composer is closed mid-flight.
        val start = if (toNotebook) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
        voiceDelivery = settingsScope.launch(start = start) {
            try {
                if (toNotebook) {
                    val saved = withContext(NonCancellable + Dispatchers.IO) {
                        val pcm = capture.finish()
                        if (pcm.isEmpty()) false else { NotebookRepository(context).saveComposerRecording(pcm); true }
                    }
                    voiceMessage(if (saved) "语音已记入笔记" else "没有录到声音，请按住后再说话")
                } else {
                    val pcm = capture.finish()
                    if (pcm.isEmpty()) { voiceMessage("没有录到声音，请按住后再说话"); return@launch }
                    val text = transcribeComposerSpeech(context, pcm)
                    val accepted = if (currentDraftReady) {
                        val receipt = CompletableDeferred<Boolean>()
                        submitVoice(text, false) { receipt.complete(it) }
                        receipt.await()
                    } else false
                    if (!accepted) {
                        // The user may already have typed a draft; keep it when sending is rejected.
                        if (currentDraftReady) {
                            val previous = draftEditor.field.text.toString()
                            draftEditor.replace(listOf(previous, text).filter { it.isNotBlank() }.joinToString("\n"))
                            draftEditor.persistNow()
                        }
                        voiceMessage(if (currentDraftReady) "未发出，转写已放入输入框" else "会话未就绪，语音未发送")
                    }
                }
            } catch (_: TimeoutCancellationException) {
                voiceMessage("语音处理超时，请重试")
            } catch (error: CancellationException) {
                throw error
            } catch (error: io.github.mangi.nexo.agent.voice.SpeechFailure) {
                voiceMessage(error.userMessage)
            } catch (_: Exception) {
                voiceMessage(if (toNotebook) "语音未能保存，请检查记事本后重试" else "语音未能发送，请检查识别设置后重试")
            } finally {
                capture.cancel()
                if (voiceDelivery === coroutineContext[Job]) {
                    voiceDelivery = null
                    holdVoice.transcribing = false
                }
            }
        }
    }
    val startDictation = { speechInsertion.detach(); speechInsertion.begin(); voicePanelOpen = true }
    val finishDictation = {
        voicePanelOpen = false
        if (dictation.state.value.active) dictation.finish() else speechInsertion.detach()
    }
    val cancelDictation = { voicePanelOpen = false; dictation.cancel(); speechInsertion.cancel() }
    LaunchedEffect(isEditingMessage, recognitionEnabled, inputSyncVersion) { cancelDictation(); cancelHeldVoice() }
    DisposableEffect(dictation, speechInsertion) {
        onDispose { dictation.cancel(); speechInsertion.cancel() }
    }
    var syncedVersion by remember { mutableIntStateOf(inputSyncVersion) }
    val draftReady = isEditingMessage || draftStatus == ConversationDraftStatus.READY || draftStatus == ConversationDraftStatus.SAVE_FAILED
    val skillSelectionCallback by androidx.compose.runtime.rememberUpdatedState(onSelectedSkillIdsChange)
    LaunchedEffect(textFieldState, draftReady, availableSkills, selectedSkillIds, isEditingMessage) {
        if (!draftReady || isEditingMessage || availableSkills.isEmpty() || selectedSkillIds.isEmpty()) return@LaunchedEffect
        val codec = io.github.mangi.nexo.agent.model.AgentInvocationReferences
        val references = codec.parse(textFieldState.text)
        val missing = availableSkills.filter { skill -> skill.id in selectedSkillIds && references.none { it.isSkill && it.id == skill.id } }
        if (missing.isNotEmpty()) {
            textFieldState.edit {
                missing.forEach { skill -> append(" " + codec.token("Skill", skill.id, skill.name) + " ") }
            }
            draftEditor.onUserEdit()
        }
        var previous = codec.parse(textFieldState.text).filter { it.isSkill }.mapNotNull { it.id }.toSet()
        androidx.compose.runtime.snapshotFlow { textFieldState.text.toString() }.collect { text ->
            val current = codec.parse(text).filter { it.isSkill }.mapNotNull { it.id }.toSet()
            val removed = previous - current
            if (removed.isNotEmpty()) skillSelectionCallback(selectedSkillIds.filterNot { it in removed })
            previous = current
        }
    }
    // 仅在空/非空状态切换时重组发送按钮，避免每次按键触发整栏重组。
    val hasInputText by remember(textFieldState) {
        derivedStateOf { textFieldState.text.isNotBlank() }
    }
    val canSend = draftReady && (hasInputText || (!isEditingMessage && draftEditor.preset != null) ||
        pendingImages.isNotEmpty() ||
        pendingFileReferences.isNotEmpty())
    val density = LocalDensity.current
    val statusBarTopPx = WindowInsets.statusBars.getTop(density)
    // 锚点纵坐标仅由已挂载的弹层订阅；未展开弹层时键盘起落 0 次重组，展开后仍能跟随键盘和输入栏伸缩。
    val popupAnchorState = remember { ComposerPopupAnchorState() }
    var controlsLeftPx by remember { mutableIntStateOf(0) }
    val popupAnchorTopProvider = remember(popupAnchorState) { { popupAnchorState.observeTopPx() } }
    val thinkingPopupMaxHeightProvider = remember(popupAnchorState, density, statusBarTopPx) {
        {
            with(density) {
                (popupAnchorState.observeTopPx() - statusBarTopPx).coerceAtLeast(0).toDp()
            }.minus(ChatInputPopupMargin * 2)
                .coerceAtLeast(ListPopupDefaults.MinPopupHeight)
        }
    }
    val availableRisePxProvider = remember(popupAnchorState, statusBarTopPx) {
        { popupAnchorState.rawTopPx - statusBarTopPx }
    }

    LaunchedEffect(isEditingMessage, inputSyncVersion) {
        // 编辑态与排队消息撤回由外部业务状态驱动；普通输入只保留在本地，避免每个字符把聊天舞台
        // 的消息流、滚动和 Markdown 一起带入重组。
        val versionChanged = inputSyncVersion != syncedVersion
        if (isEditingMessage) editFieldState.setTextAndPlaceCursorAtEnd(input)
        else if (versionChanged) draftEditor.replaceFromInputSync(input)
        if (isEditingMessage || (versionChanged && input.isNotEmpty() && focusInputOnSync)) {
            focusRequester.requestFocus()
            keyboard?.show()
        }
        syncedVersion = inputSyncVersion
        if (!isEditingMessage) {
            // Transfer external input once. A later remount restores the newer local draft instead
            // of replaying stale share/recall text kept in the business model.
            draftEditor.persistNow()
            onInputSyncApplied(inputSyncVersion, input)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth(),
    ) {
        if (!isEditingMessage) ConversationDraftFeedback(draftEditor)
        if (!isEditingMessage) {
            ComposerConversationHeader(
                mode = displayedMode,
                permissionMode = permissionMode,
                enabled = !isStreaming,
                onOpenControls = {
                    keyboard?.hide()
                    showSessionControls = true
                },
                onAnchor = { left, top ->
                    controlsLeftPx = left
                    popupAnchorState.update(top)
                },
            ) {
                AgentNewConversationFloatingButton(
                    onClick = { if (holdVoice.capture == null && voiceDelivery?.isActive != true) onNewConversation() },
                    gestureState = holdVoice,
                    availableRisePxProvider = availableRisePxProvider,
                    onStart = ::startHeldVoice,
                    onRelease = ::releaseHeldVoice,
                    onCancel = ::cancelHeldVoice,
                )
            }
        }
        if (recognitionEnabled) {
            SpeechDictationOverlay(dictation, voicePanelOpen, startDictation, cancelDictation, finishDictation)
        }
        AnimatedVisibility(
            visible = queuedMessages.isNotEmpty(),
            enter = fadeIn(tween(160)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Bottom,
            ),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(150)),
        ) {
            AgentChatQueueStrip(
                queuedMessages = queuedMessages,
                isStreaming = isStreaming,
                onSteer = onSteerQueuedMessage,
                onRecall = { id -> onRecallQueuedMessage(id, textFieldState.text.toString()) },
                onRemove = onRemoveQueuedMessage,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        AnimatedVisibility(
            visible = pendingFileReferences.isNotEmpty(),
            enter = fadeIn(tween(180)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Bottom,
            ),
            exit = fadeOut(tween(120)) + shrinkVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                shrinkTowards = Alignment.Bottom,
            ),
        ) {
            PendingFileReferenceStrip(
                references = pendingFileReferences,
                onRemoveReference = onRemoveFileReference,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        AnimatedVisibility(
            visible = pendingImages.isNotEmpty(),
            enter = fadeIn(tween(180)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Bottom,
            ),
            exit = fadeOut(tween(120)) + shrinkVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                shrinkTowards = Alignment.Bottom,
            ),
        ) {
            PendingImageStrip(
                images = pendingImages,
                onRemoveImage = onRemoveImage,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        AnimatedVisibility(
            visible = isEditingMessage,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(140)),
        ) {
            Text(
                text = if (preserveFollowingMessages) {
                    stringResource(R.string.chat_edit_preserve_following)
                } else if (editHasLaterTurns) {
                    stringResource(R.string.chat_edit_replace_later)
                } else {
                    stringResource(R.string.chat_edit_replace_message)
                },
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                // 与输入框内正文同一起点（容器 10dp + 文本 8dp）。
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 8.dp),
            )
        }

        val plugin2Nav = io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator.current
        if (plugin2Nav != null) {
            Plugin2SlashCommandBarHost(
                textFieldState = textFieldState,
                isEditingMessage = isEditingMessage,
                draftEditor = draftEditor,
                settingsScope = settingsScope,
            )
            io.github.mangi.nexo.ui.screens.plugin2.Plugin2ComposerQuickBar(
                onOpenPluginPage = { pluginId, pagePath, title ->
                    plugin2Nav(io.github.mangi.nexo.ui.navigation.AppRoute.Plugin2Page(pluginId, pagePath, title))
                },
                onFillPrompt = { prompt ->
                    textFieldState.edit { replace(0, length, prompt) }
                    if (!isEditingMessage) draftEditor.onUserEdit()
                },
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isEditingMessage) {
                        Modifier.onGloballyPositioned { coordinates ->
                            popupAnchorState.update(coordinates.positionInWindow().y.roundToInt())
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            val glass = LocalNexoDesignTokens.current.skin.isGlass
            val handlePasteAttachments: (List<String>, List<String>) -> Unit = { images, files ->
                images.forEach(onAttachImage)
                if (files.isNotEmpty()) onAttachFiles(files)
            }
            ConversationComposerSurface {
                val character = LocalRoleplayChat.current
                val presetEnabled = !isEditingMessage && LocalConversationSubject.current != null
                if (presetEnabled) SelectedPromptPreset(draftEditor)
                Box(Modifier.fillMaxWidth()) {
                ConversationTextEditor(
                    state = textFieldState,
                    onUserEdit = {
                        // IME edits take over the visible transcript; do not mutate the field
                        // recursively from inside its InputTransformation.
                        if (dictation.state.value.active || voicePanelOpen) {
                            speechInsertion.detach()
                            dictation.cancel()
                            voicePanelOpen = false
                        }
                        if (!isEditingMessage) draftEditor.onUserEdit()
                    },
                    onPasteAttachments = if (isEditingMessage) null else handlePasteAttachments,
                    placeholder = when {
                        character != null && isStreaming -> stringResource(R.string.chat_character_typing, character.characterName)
                        character != null -> stringResource(R.string.chat_character_input_hint, character.characterName)
                        isStreaming -> stringResource(R.string.chat_nexo_working)
                        else -> stringResource(R.string.chat_input_hint)
                    },
                    focusRequester = focusRequester,
                    modifier = Modifier.fillMaxWidth().padding(end = if (presetEnabled) ComposerActionButtonSize else 0.dp),
                )
                if (presetEnabled) {
                    PromptPresetButton(
                        modifier = Modifier.align(Alignment.TopEnd),
                        enabled = draftReady && !isStreaming && !isCompacting,
                        selected = draftEditor.preset,
                        onChoose = { template ->
                            draftEditor.selectPreset(io.github.mangi.nexo.data.repository.DraftPreset(
                                template.id, template.name, template.updatedAt, template.preset.mode,
                            ))
                        },
                    )
                }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ComposerActionGap),
                ) {
                        if (isEditingMessage) {
                            NexoGlassIconButton(
                                onClick = onCancelMessageEdit,
                                size = ComposerActionButtonSize,
                                elevated = false,
                            ) {
                                NexoSculptedIcon(
                                    icon = Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.ui_cancel_edit_c698df),
                                    size = ComposerActionGlyphSize,
                                    tint = MiuixTheme.colorScheme.onSurface,
                                )
                            }
                        } else {
                            AgentAttachmentPickerButton(
                                popupAnchorTopPx = 0,
                                popupMaxHeight = ListPopupDefaults.MinPopupHeight,
                                anchorTopPxProvider = popupAnchorTopProvider,
                                maxHeightProvider = thinkingPopupMaxHeightProvider,
                                onAttachImage = onAttachImage,
                                onAttachFiles = onAttachFiles,
                                onAttachFolder = onAttachFolder,
                                onAttachFilePath = onAttachFilePath,
                                onPasteClipboard = {
                                    pasteFromSystemClipboard(
                                        context = context,
                                        scope = settingsScope,
                                        state = textFieldState,
                                        maxLength = null,
                                        onUserEdit = { if (!isEditingMessage) draftEditor.onUserEdit() },
                                        onPasteAttachments = handlePasteAttachments,
                                    )
                                },
                                onInsertText = { reference ->
                                    val current = textFieldState.text.toString()
                                    val range = textFieldState.selection
                                    val needsSpace = range.min > 0 &&
                                        !current[range.min - 1].isWhitespace()
                                    val insertion = (if (needsSpace) " " else "") + reference
                                    textFieldState.edit {
                                        replace(range.min, range.max, insertion)
                                        selection = TextRange(range.min + insertion.length)
                                    }
                                    if (!isEditingMessage) draftEditor.onUserEdit()
                                },
                                availableSkills = availableSkills,
                                onRemoveReference = { kind, id ->
                                    val references = io.github.mangi.nexo.agent.model.AgentInvocationReferences.parse(textFieldState.text)
                                    textFieldState.edit {
                                        references.filter { it.kind == kind && it.id == id }.asReversed().forEach { ref ->
                                            replace(ref.start, ref.end, "")
                                        }
                                    }
                                    if (!isEditingMessage) draftEditor.onUserEdit()
                                },
                                selectedSkillIds = selectedSkillIds,
                                onSelectedSkillIdsChange = onSelectedSkillIdsChange,
                                skillChoicesLoading = skillChoicesLoading,
                                skillChoicesLoadFailed = skillChoicesLoadFailed,
                                onRetrySkillChoices = onRetrySkillChoices,
                                onOpenMcp = onOpenMcp,
                                onOpenTools = onOpenTools,
                                directMediaContent = if (onDirectMedia != null) ({ close ->
                                    val subject = LocalConversationSubject.current
                                    val canQuery = draftReady && !isEditingMessage && !isCompacting && !isStreaming
                                    val canGenerate = canQuery && pendingImages.isEmpty() && pendingFileReferences.isEmpty() && textFieldState.text.isNotBlank()
                                    DirectMediaOptions(subject, canGenerate, canQuery) { action ->
                                        val submitted = draftEditor.snapshot()
                                        if (onDirectMedia(textFieldState.text.toString(), action)) {
                                            if (action !is Action.Status) draftEditor.clearSubmitted(submitted)
                                            close()
                                        }
                                    }
                                }) else null,
                            )

                            if (onOpenSettings != null) {
                                val sliderShiftState = animateFloatAsState(
                                    targetValue = if (showSessionControls) 1f else 0f,
                                    animationSpec = NexoMotion.jellyBounceSpring(),
                                    label = "controls-slider-shift",
                                )
                                NexoGlassIconButton(
                                    onClick = {
                                        keyboard?.hide()
                                        showSessionControls = !showSessionControls
                                    },
                                    size = ComposerActionButtonSize,
                                    selected = showSessionControls,
                                    elevated = false,
                                ) {
                                    ComposerAnimatedControlsGlyph(
                                        progressState = sliderShiftState,
                                        tint = if (showSessionControls) {
                                            MiuixTheme.colorScheme.primary
                                        } else {
                                            MiuixTheme.colorScheme.onSurface
                                        },
                                    )
                                }
                            }

                            if (availableReasoningEfforts.isNotEmpty()) {
                                ThinkingEffortChip(
                                    effort = reasoningEffort,
                                    options = availableReasoningEfforts,
                                    enabled = !isStreaming,
                                    popupAnchorTopPx = 0,
                                    popupMaxHeight = ListPopupDefaults.MinPopupHeight,
                                    anchorTopPxProvider = popupAnchorTopProvider,
                                    maxHeightProvider = thinkingPopupMaxHeightProvider,
                                    onEffortChange = onReasoningEffortChange,
                                )
                            }
                        }

                        Spacer(modifier = Modifier.weight(1f))

                        if (showContextUsage) {
                            AgentContextUsageButton(
                                usage = contextUsage,
                                popupAnchorTopPx = 0,
                                popupMaxHeight = ListPopupDefaults.MinPopupHeight,
                                anchorTopPxProvider = popupAnchorTopProvider,
                                maxHeightProvider = thinkingPopupMaxHeightProvider,
                                isCompacting = isCompacting,
                                onCompact = onCompactContext,
                                onConfigure = onConfigureContextBudget,
                                canCompact = canCompactContext && !isStreaming,
                            )

                        }

                        if (recognitionEnabled) {
                            SpeechDictationButton(dictation, enabled = !isCompacting && draftReady && holdVoice.capture == null && voiceDelivery?.isActive != true,
                                onStart = startDictation, onFinish = finishDictation)
                        }

                        AgentModelPickerButton(
                            state = modelPickerState,
                            isStreaming = isStreaming,
                            onModelSelected = onModelSelected,
                        )

                        val showStreamingSend = isStreaming && !isCompacting && canSend
                        val submitCurrentDraft: (Boolean) -> Unit = { interrupt ->
                            if (canSend) {
                                voicePanelOpen = false
                                speechInsertion.detach()
                                dictation.cancel()
                                val submitted = if (isEditingMessage) null else draftEditor.snapshot()
                                val submittedText = textFieldState.text.toString()
                                onSubmitWithReceipt(submittedText, interrupt) { accepted ->
                                    if (accepted) {
                                        if (submitted != null) draftEditor.clearSubmitted(submitted)
                                        else if (textFieldState.text.toString() == submittedText) textFieldState.clearText()
                                    }
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = showStreamingSend,
                            enter = fadeIn(tween(140)) + scaleIn(tween(160), initialScale = 0.78f) + expandHorizontally(tween(160)),
                            exit = fadeOut(tween(100)) + scaleOut(tween(120), targetScale = 0.78f) + shrinkHorizontally(tween(140)),
                        ) {
                            ComposerStopButton(
                                onClick = onStop,
                                contentDescription = stringResource(R.string.chat_stop),
                            )
                        }
                        var showSubmitChoices by remember { mutableStateOf(false) }
                        LaunchedEffect(showStreamingSend) { if (!showStreamingSend) showSubmitChoices = false }
                        val showPrimaryStop = isStreaming && !showStreamingSend
                        Box(contentAlignment = Alignment.TopEnd) {
                            ComposerSendButton(
                                canSend = canSend,
                                isStreaming = isStreaming,
                                showPrimaryStop = showPrimaryStop,
                                sendContentDescription = when {
                                    isEditingMessage && preserveFollowingMessages -> stringResource(R.string.chat_save_message)
                                    showStreamingSend -> stringResource(R.string.chat_queue_send)
                                    else -> stringResource(R.string.chat_send)
                                },
                                stopContentDescription = stopAccessibilityLabel,
                                onClick = {
                                    when {
                                        showPrimaryStop -> onStop()
                                        showStreamingSend -> showSubmitChoices = true
                                        else -> submitCurrentDraft(false)
                                    }
                                },
                                onLongClick = if (showStreamingSend) {
                                    {
                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                        showSubmitChoices = true
                                    }
                                } else null,
                            )
                            StreamingSubmitChoicesPopup(
                                show = showStreamingSend && showSubmitChoices,
                                anchorTopPxProvider = popupAnchorTopProvider,
                                onDismiss = { showSubmitChoices = false },
                                onSubmit = { interrupt ->
                                    showSubmitChoices = false
                                    submitCurrentDraft(interrupt)
                                },
                            )
                        }
                }
            }
        }
    }

    SessionControlsPopup(
        show = showSessionControls,
        anchorLeftPx = controlsLeftPx,
        workflowMode = displayedMode,
        permissionMode = permissionMode,
        enabled = !isStreaming,
        popupAnchorTopPx = 0,
        popupMaxHeight = ListPopupDefaults.MinPopupHeight,
        anchorTopPxProvider = popupAnchorTopProvider,
        maxHeightProvider = thinkingPopupMaxHeightProvider,
        onWorkflowModeChange = { mode ->
            if (!isEditingMessage) draftEditor.preset?.let { draftEditor.selectPreset(it.copy(mode = null)) }
            onWorkflowModeChange(mode)
        },
        onPermissionModeChange = { mode ->
            settingsScope.launch { AgentPermissionPolicy.setMode(mode) }
        },
        onDismiss = { showSessionControls = false },
    )
}

@Composable
private fun StreamingSubmitChoicesPopup(
    show: Boolean,
    anchorTopPxProvider: () -> Int,
    onDismiss: () -> Unit,
    onSubmit: (Boolean) -> Unit,
) {
    var mounted by remember { mutableStateOf(show) }
    if (show && !mounted) mounted = true
    if (!show && !mounted) return
    val anchorTopPx = anchorTopPxProvider()
    val effectiveShow = show && anchorTopPx > 0
    var wasShown by remember { mutableStateOf(effectiveShow) }
    if (effectiveShow && !wasShown) wasShown = true
    LaunchedEffect(show, wasShown) {
        if (!show && !wasShown) mounted = false
    }
    val currentShow by rememberUpdatedState(show)
    val submitPopupWidth = rememberComposerPopupWidth(184.dp)
    val submitPopupProvider = remember(anchorTopPx) { InputPopupPositionProvider(anchorTopPx) }
    WindowListPopup(
        show = effectiveShow,
        onDismissRequest = onDismiss,
        onDismissFinished = {
            wasShown = false
            if (!currentShow) mounted = false
        },
        popupPositionProvider = submitPopupProvider,
        alignment = PopupPositionProvider.Align.TopEnd,
        minWidth = submitPopupWidth,
        cornerRadius = 15.dp,
    ) {
        Box(Modifier.width(submitPopupWidth)) {
            ListPopupColumn {
                DropdownImpl(
                    text = stringResource(R.string.chat_queue_send),
                    optionSize = 2,
                    isSelected = false,
                    index = 0,
                    onSelectedIndexChange = { onSubmit(false) },
                )
                DropdownImpl(
                    text = stringResource(R.string.chat_interrupt_send),
                    optionSize = 2,
                    isSelected = false,
                    index = 1,
                    onSelectedIndexChange = { onSubmit(true) },
                )
            }
        }
    }
}

/** 隔离斜杠命令输入读取，普通打字零触发外层输入栏重组。 */
@Composable
private fun Plugin2SlashCommandBarHost(
    textFieldState: androidx.compose.foundation.text.input.TextFieldState,
    isEditingMessage: Boolean,
    draftEditor: ConversationEditorState,
    settingsScope: kotlinx.coroutines.CoroutineScope,
) {
    val slashText by remember(textFieldState) {
        derivedStateOf {
            val raw = textFieldState.text
            if (raw.isNotEmpty() && raw.trimStart().startsWith('/')) raw.toString() else ""
        }
    }
    if (slashText.isEmpty()) return
    val context = LocalContext.current
    io.github.mangi.nexo.ui.screens.plugin2.Plugin2SlashCommandBar(
        inputText = slashText,
        onSelectCommand = { entry ->
            val raw = textFieldState.text.toString().trimStart()
            val trailingArgs = raw.substringAfter(' ', "").trim()
            val cmd = entry.command
            val cmdPrompt = cmd.prompt
            val cmdHandler = cmd.handler
            if (cmdPrompt != null) {
                val combined = if (trailingArgs.isNotEmpty()) "$cmdPrompt\n$trailingArgs" else cmdPrompt
                textFieldState.edit { replace(0, length, combined) }
                if (!isEditingMessage) draftEditor.onUserEdit()
            } else if (cmdHandler != null) {
                settingsScope.launch {
                    runCatching {
                        io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(context)
                            .invokeHandler(entry.plugin.id, cmdHandler, org.json.JSONObject().put("args", trailingArgs))
                    }.onSuccess { out ->
                        val msg = out.optString("prompt").ifBlank { out.optString("text", "") }
                        if (msg.isNotBlank()) {
                            textFieldState.edit { replace(0, length, msg) }
                            if (!isEditingMessage) draftEditor.onUserEdit()
                        }
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "命令执行失败", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        },
    )
}

@Composable
private fun AgentNewConversationFloatingButton(
    onClick: () -> Unit,
    gestureState: ComposerVoiceGestureState,
    availableRisePxProvider: () -> Int,
    onStart: () -> Boolean,
    onRelease: (ComposerVoiceDestination, Offset) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val label = stringResource(R.string.action_new_conversation_pill)
    val density = LocalDensity.current
    val currentTarget = {
        val rise = availableRisePxProvider()
        with(density) {
            ComposerVoiceDropTarget(
                (rise - 46.dp.toPx()).coerceIn(76.dp.toPx(), 150.dp.toPx()),
                radius = 53.dp.toPx(),
                flickSpeed = 720.dp.toPx(),
            )
        }
    }
    var activeTarget by remember { mutableStateOf(currentTarget()) }
    val target = if (gestureState.capture != null || gestureState.throwFrom != null || gestureState.transcribing) {
        activeTarget
    } else {
        currentTarget()
    }
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = when {
            gestureState.capture != null -> 1.05f
            gestureState.throwFrom != null -> 0.94f
            pressed -> 0.90f
            else -> 1f
        },
        animationSpec = if (pressed) NexoMotion.downPressSpring() else NexoMotion.jellyBounceSpring(),
        label = "conversation-pill-press",
    )
    val translateY by animateFloatAsState(
        targetValue = if (pressed) 1.5f else 0f,
        animationSpec = if (pressed) NexoMotion.downPressSpring() else NexoMotion.releaseBounceSpring(),
        label = "conversation-pill-y",
    )
    val haptics = LocalHapticFeedback.current
    Box(modifier) {
        Row(
            modifier = Modifier
                .widthIn(min = 104.dp, max = 148.dp)
                .height(32.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationY = translateY * density.density
                }
                .nexoControlSurface(
                    cornerRadius = 16.dp,
                    accent = colors.primary,
                    elevated = true,
                    selected = gestureState.capture != null,
                    pressed = pressed,
                    shadowElevation = 1.dp,
                )
                .semantics(mergeDescendants = true) {
                    contentDescription = label
                    role = Role.Button
                    onClick { onClick(); true }
                }
                .onKeyEvent { event ->
                    if (event.key != Key.Enter && event.key != Key.Spacebar && event.key != Key.DirectionCenter) false
                    else { if (event.type == KeyEventType.KeyUp) onClick(); true }
                }
                .focusable()
                .composerVoiceGesture(target, onClick, { pressed = it }, {
                    activeTarget = currentTarget()
                    onStart()
                },
                    onMove = { point ->
                        if (activeTarget.contains(point) && !activeTarget.contains(gestureState.pointer.value)) {
                            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        }
                        gestureState.pointer.value = point
                    }, onRelease = onRelease, onCancel = onCancel)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            NexoSculptedIcon(ConversationActionIcons.NewChat, null, size = 16.dp, tint = colors.primary)
            Spacer(modifier = Modifier.width(6.dp))
            Text(label, style = MiuixTheme.textStyles.footnote1, color = colors.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        ComposerVoiceDropOverlay(gestureState, target) { gestureState.throwFrom = null }
    }
}

private enum class ComposerMediaAction { Generate, Edit, TextVideo, ImageVideo, Music, Speech, Status }

private data class DirectMediaResolvedState(
    val textVideo: List<io.github.mangi.nexo.data.model.ProviderModel> = emptyList(),
    val imageVideo: List<io.github.mangi.nexo.data.model.ProviderModel> = emptyList(),
    val legacyVideo: Pair<String?, String?>? = null,
    val speechProvider: io.github.mangi.nexo.data.model.TtsProvider? = null,
)

@Volatile
private var lastDirectMediaResolvedCache: DirectMediaResolvedState = DirectMediaResolvedState()

/** Shared direct choices inside chat and meeting composer menus. No model role is modified. */
@Composable
internal fun DirectMediaOptions(subject: ConversationSubject?, canGenerate: Boolean, canQuery: Boolean,
    onSubmit: (Action) -> Unit) {
    var option by remember(subject) { mutableStateOf<ComposerMediaAction?>(null) }
    val persistedSubject = subject?.takeUnless { it.kind == ConversationSubject.Kind.NEW_CHAT }
    val settings by remember { CloudToolsSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val accent = WorkflowMode.CHAT.accent
    val videoEnabled = settings?.let { it.enabled && it.routes[RuntimeDirectMediaActions.VIDEO]?.enabled != false } == true
    val videoProviders by remember { ProviderRepository.providersFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val speechSettings by remember { SpeechSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val context = LocalContext.current
    // Coalesce all IO/SharedPreferences/KeyStore/Room lookups onto Dispatchers.IO in one shot
    // while seeding from the last warm snapshot so expanding "直接媒体" renders in a single frame with zero hitch.
    val resolved by produceState(
        initialValue = lastDirectMediaResolvedCache,
        context,
        settings,
        videoEnabled,
        videoProviders,
        speechSettings,
    ) {
        val computed = withContext(Dispatchers.IO) {
            val overrides = runCatching {
                io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore.loadAll()
            }.getOrDefault(emptyMap())
            val nextTextVideo = OnlineVideoGeneration.candidates(videoProviders, false, relayOverrides = overrides)
            val nextImageVideo = OnlineVideoGeneration.candidates(videoProviders, true, relayOverrides = overrides)
            val nextLegacyVideo = if (!videoEnabled) null else try {
                val config = CloudToolsSettingsRepository.resolveRuntimeConfig(context)
                val endpoint = config.bailianBaseUrl().toHttpUrlOrNull()
                if (!OnlineVideoGeneration.validKey(config.credentials.bailianApiKey) || endpoint == null ||
                    !endpoint.isHttps || endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty() ||
                    endpoint.query != null || endpoint.fragment != null) null
                else config.settings.bailian.let { legacy ->
                    (legacy.videoGenerationModel.trim().takeIf { config.settings.defaultVideoGeneration == null && RuntimeDirectMediaActions.supportsVideoModel(it, false) }) to
                        (legacy.imageToVideoModel.trim().takeIf { config.settings.defaultImageToVideo == null && RuntimeDirectMediaActions.supportsVideoModel(it, true) })
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            val nextSpeech = speechSettings?.let { snapshot ->
                runCatching { AgentVoiceRoute.load(context, settingsProvider = { snapshot })?.settings?.tts }.getOrNull()
            }
            DirectMediaResolvedState(
                textVideo = nextTextVideo,
                imageVideo = nextImageVideo,
                legacyVideo = nextLegacyVideo,
                speechProvider = nextSpeech,
            )
        }
        lastDirectMediaResolvedCache = computed
        value = computed
    }
    val textVideo = resolved.textVideo
    val imageVideo = resolved.imageVideo
    val legacyVideo = resolved.legacyVideo
    val speechProvider = resolved.speechProvider
    val textVideoSupported = videoEnabled && (textVideo.isNotEmpty() || legacyVideo?.first != null)
    val imageVideoSupported = videoEnabled && (imageVideo.isNotEmpty() || legacyVideo?.second != null)
    val musicSelection = settings?.takeIf { it.enabled && it.routes[RuntimeDirectMediaActions.MUSIC]?.enabled != false }
        ?.defaultMusicGeneration
    val generateHint = "请先输入描述，且不要附加文件"
    val choose: (ComposerMediaAction) -> Unit = { value -> option = value.takeUnless { it == option } }
    DirectMediaOptionRow(Icons.Rounded.Image, "本次生图", if (canGenerate) "使用当前描述，不切换会话模型" else generateHint,
        option == ComposerMediaAction.Generate, accent, canGenerate) { choose(ComposerMediaAction.Generate) }
    if (persistedSubject != null) {
        DirectMediaOptionRow(Icons.Rounded.AutoFixHigh, "本次改图", "使用会话文件中已导入的图片或作品",
            option == ComposerMediaAction.Edit, accent, canGenerate) { choose(ComposerMediaAction.Edit) }
    }
    DirectMediaOptionRow(Icons.Rounded.Videocam, "本次文生视频", if (textVideoSupported) "选择本次使用的视频模型" else "请接入视频模型并开启云端视频生成",
        option == ComposerMediaAction.TextVideo, accent, canGenerate && textVideoSupported) { choose(ComposerMediaAction.TextVideo) }
    if (persistedSubject != null) {
        DirectMediaOptionRow(Icons.Rounded.Videocam, "本次图生视频", if (imageVideoSupported) "选择已导入图片和模型" else "请接入视频模型并开启云端视频生成",
            option == ComposerMediaAction.ImageVideo, accent, canGenerate && imageVideoSupported) { choose(ComposerMediaAction.ImageVideo) }
        DirectMediaOptionRow(Icons.Rounded.ManageSearch, "查询媒体任务", "查询当前会话的原任务，不重新提交生成",
            option == ComposerMediaAction.Status, accent, canQuery) { choose(ComposerMediaAction.Status) }
    }
    DirectMediaOptionRow(Icons.Rounded.MusicNote, "本次生成音乐", if (musicSelection == null) "请设置默认音乐模型并启用音乐生成" else "使用当前描述，生成约 30 秒的 MP3",
        option == ComposerMediaAction.Music, accent, canGenerate && musicSelection != null) { choose(ComposerMediaAction.Music) }
    DirectMediaOptionRow(Icons.Rounded.RecordVoiceOver, "本次配音", if (speechProvider == null) "请先配置语音合成服务" else "把当前文字直接生成 WAV",
        option == ComposerMediaAction.Speech, accent, canGenerate && speechProvider != null) { choose(ComposerMediaAction.Speech) }
    if (option == ComposerMediaAction.Status && canQuery && persistedSubject != null) {
        SessionMediaTaskChoices(persistedSubject, onSubmit)
        var taskId by remember(subject) { mutableStateOf("") }
        NexoTextField(value = taskId, onValueChange = { taskId = it.take(128) }, label = "原任务 ID", singleLine = true,
            modifier = Modifier.fillMaxWidth())
        val valid = RuntimeDirectMediaActions.validTaskId(taskId.trim())
        DirectMediaOptionRow(Icons.Rounded.Image, "查询图片任务", null, false, accent, valid) { onSubmit(Action.Status(false, taskId.trim())) }
        DirectMediaOptionRow(Icons.Rounded.Videocam, "查询视频任务", null, false, accent, valid) { onSubmit(Action.Status(true, taskId.trim())) }
    } else if (canGenerate) when (option) {
        ComposerMediaAction.Generate -> DirectImageModelChoices(edit = false) { onSubmit(Action.Image(it)) }
        ComposerMediaAction.Edit -> persistedSubject?.let { selected ->
            DirectMediaImageChoices(selected) { id -> DirectImageModelChoices(edit = true) { onSubmit(Action.Image(it, id)) } }
        }
        ComposerMediaAction.TextVideo -> if (textVideoSupported) {
            DirectVideoModelChoices(textVideo, settings?.defaultVideoGeneration, legacyVideo?.first, null, onSubmit)
        }
        ComposerMediaAction.ImageVideo -> if (imageVideoSupported && persistedSubject != null) {
            DirectMediaImageChoices(persistedSubject) { id ->
                DirectVideoModelChoices(imageVideo, settings?.defaultImageToVideo, legacyVideo?.second, id, onSubmit)
            }
        }
        ComposerMediaAction.Music -> musicSelection?.let { selection ->
            DirectMediaOptionRow(Icons.Rounded.MusicNote, "生成音乐", "可按描述包含人声", false, accent, true) { onSubmit(Action.Music(selection)) }
            DirectMediaOptionRow(Icons.Rounded.MusicNote, "生成纯配乐", "不含人声", false, accent, true) { onSubmit(Action.Music(selection, instrumental = true)) }
        }
        ComposerMediaAction.Speech -> speechProvider?.let { provider ->
            DirectMediaOptionRow(Icons.Rounded.RecordVoiceOver, "生成配音", provider.name, false, accent, true) { onSubmit(Action.Speech(provider)) }
        }
        ComposerMediaAction.Status, null -> Unit
    }
}

@Composable
private fun DirectMediaOptionRow(
    icon: ImageVector,
    title: String,
    summary: String? = null,
    selected: Boolean,
    accent: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    ComposerPopupOptionRow(
        title = title,
        summary = summary,
        selected = selected,
        accent = accent,
        enabled = enabled,
        leading = {
            ComposerPopupIconBadge(
                icon = icon,
                accent = accent,
                selected = selected,
                enabled = enabled,
            )
        },
        onClick = onClick,
    )
}

@Composable
private fun SessionMediaTaskChoices(subject: ConversationSubject, onSubmit: (Action) -> Unit) {
    val context = LocalContext.current
    val tasks by produceState<List<SubjectMediaTasksRepository.Entry>?>(null, context, subject) {
        value = SubjectMediaTasksRepository.recent(context, subject)
    }
    val accent = WorkflowMode.CHAT.accent
    val recent = tasks
    if (recent == null) ComposerPopupSectionLabel("正在读取本会话的媒体任务", accent)
    else if (recent.isNotEmpty()) {
        ComposerPopupSectionLabel("本会话的最近媒体任务", accent)
        recent.forEach { task ->
            val label = when (task.status) {
                SubjectMediaTasksRepository.Entry.Status.PENDING -> "待处理"
                SubjectMediaTasksRepository.Entry.Status.RUNNING -> "生成中"
                SubjectMediaTasksRepository.Entry.Status.READY -> "待保存"
                SubjectMediaTasksRepository.Entry.Status.SAVED -> "已保存"
                SubjectMediaTasksRepository.Entry.Status.FAILED -> "失败"
                SubjectMediaTasksRepository.Entry.Status.CANCELED -> "已取消"
                SubjectMediaTasksRepository.Entry.Status.EXPIRED -> "已过期"
                SubjectMediaTasksRepository.Entry.Status.UNKNOWN -> "未确认"
            }
            DirectMediaOptionRow(
                icon = if (task.video) Icons.Rounded.Videocam else Icons.Rounded.Image,
                title = "${if (task.video) "视频" else "图片"} · $label",
                summary = task.id,
                selected = false,
                accent = accent,
                enabled = task.canQuery,
            ) { onSubmit(Action.Status(task.video, task.id)) }
        }
    }
}

@Composable
private fun DirectMediaImageChoices(subject: ConversationSubject, onSelected: @Composable (String) -> Unit) {
    val context = LocalContext.current
    val images by produceState<Result<List<Pair<String, String>>>?>(null, context, subject) {
        value = try {
            Result.success(SubjectFilesRepository.files(context, if (subject.kind == ConversationSubject.Kind.MEETING) "meeting" else "conversation", subject.id)
                .asSequence().filter { it.readable && !it.directory && it.artifact.mediaType?.startsWith("image/") == true }
                .sortedByDescending { it.artifact.createdAt }
                .map { it.artifact.id to it.artifact.label }.distinctBy { it.first }.take(24).toList())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    var selected by remember(subject) { mutableStateOf<String?>(null) }
    val accent = WorkflowMode.CHAT.accent
    val choices = images?.getOrNull()
    when {
        images == null -> ComposerPopupSectionLabel("正在读取会话图片", accent)
        choices == null -> ComposerPopupSectionLabel("未能读取会话图片，请关闭菜单后重试", accent)
        choices.isEmpty() -> ComposerPopupSectionLabel("请先将原图导入会话文件，或生成一张图片", accent)
        else -> {
            ComposerPopupSectionLabel("选择要编辑的原图（最近 24 张）", accent)
            choices.forEach { (id, label) ->
                DirectMediaOptionRow(Icons.Rounded.Image, label, "", selected == id, accent, true) {
                    selected = id.takeUnless { it == selected }
                }
            }
            selected?.takeIf { id -> choices.any { it.first == id } }?.let { id ->
                onSelected(id)
            }
        }
    }
}

@Composable
private fun DirectVideoModelChoices(
    models: List<io.github.mangi.nexo.data.model.ProviderModel>,
    default: VideoModelBinding?,
    legacyModel: String?,
    artifactId: String?,
    onSubmit: (Action) -> Unit,
) {
    val accent = WorkflowMode.CHAT.accent
    ComposerPopupSectionLabel("选择模型并提交", accent)
    models.sortedByDescending { VideoModelBinding(it.provider.id, it.model.id) == default }.forEach { (provider, model) ->
        val binding = VideoModelBinding(provider.id, model.id)
        val isDefault = binding == default
        DirectMediaOptionRow(Icons.Rounded.Videocam, model.displayName, if (isDefault) "${provider.name} · 默认" else provider.name,
            isDefault, accent, true) { onSubmit(Action.Video(model.modelId, artifactId, binding)) }
    }
    legacyModel?.let { model ->
        DirectMediaOptionRow(Icons.Rounded.Videocam, model, "原有百炼云端连接", false, accent, true) { onSubmit(Action.Video(model, artifactId)) }
    }
}

@Composable
private fun DirectImageModelChoices(edit: Boolean, onSubmit: (ImageModelBinding) -> Unit) {
    val providers by remember { ProviderRepository.providersFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by remember { CloudToolsSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val models = remember(providers, edit) {
        OnlineImageGeneration.candidates(providers, edit).filter(OnlineImageGeneration::candidateValid)
    }
    val policy = settings
    val accent = WorkflowMode.CHAT.accent
    when {
        policy == null -> ComposerPopupSectionLabel("正在读取图片配置", accent)
        !policy.enabled || policy.routes[if (edit) "image_edit" else "image_generate"]?.enabled == false ->
            ComposerPopupSectionLabel("请先在系统与工具中开启对应的云端媒体能力", accent)
        models.isEmpty() -> ComposerPopupSectionLabel("请先在模型服务中配置可用的图片模型", accent)
        else -> {
            ComposerPopupSectionLabel(if (edit) "选择模型并改图" else "选择模型并生成", accent)
            models.forEach { (provider, model) ->
                val binding = ImageModelBinding(provider.id, model.id)
                val default = binding == if (edit) policy.defaultImageEditing else policy.defaultImageGeneration
                DirectMediaOptionRow(
                    icon = Icons.Rounded.Image,
                    title = model.displayName.ifBlank { model.modelId },
                    summary = if (default) "${provider.name} · 默认${if (edit) "改图" else "生图"}" else provider.name,
                    selected = default,
                    accent = accent,
                    enabled = true,
                    onClick = { onSubmit(binding) },
                )
            }
        }
    }
}

/**
 * 横向跟随 Chip，竖向则避开整个输入面板；默认下拉定位只会避开 Chip 自身。
 */
@Composable
internal fun PendingImageStrip(
    images: List<PendingImageUi>,
    onRemoveImage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    var previousCount by remember { mutableIntStateOf(images.size) }
    LaunchedEffect(images.size) {
        if (images.size > previousCount && images.isNotEmpty()) {
            listState.animateScrollToItem(images.lastIndex)
        }
        previousCount = images.size
    }
    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(
            items = images,
            key = { it.id },
        ) { image ->
            Box(
                modifier = Modifier
                    .animateItem(
                        fadeInSpec = null,
                        placementSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                        fadeOutSpec = tween(durationMillis = 120),
                    )
                    .attachmentItemEntrance()
                    .size(60.dp)
                    .clip(smoothShape(12.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer),
            ) {
                rememberDataUrlBitmap(image.dataUrl)?.let { bitmap ->
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
                // 可见圆点保持小巧，触控区放大到右上角 32dp，避免误触缩略图。
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(32.dp)
                        .clip(CircleShape).clickable(interactionSource = remember { MutableInteractionSource() }, indication = nexoRippleIndication()) { onRemoveImage(image.id) },
                    contentAlignment = Alignment.TopEnd,
                ) {
                    Box(
                        modifier = Modifier
                            .padding(4.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.58f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.ui_remove_image_089db3),
                            modifier = Modifier.size(11.dp),
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 双轨对称精密控制推子画布：展开会话设置时上下滑珠反向 Q 弹滑动。
 */
@Composable
private fun ComposerAnimatedControlsGlyph(
    progressState: State<Float>,
    tint: Color,
) {
    androidx.compose.foundation.Canvas(
        modifier = Modifier
            .size(20.dp)
            .semantics { contentDescription = "会话控制" },
    ) {
        val progress = progressState.value
        val w = size.width
        val h = size.height
        val sw = 1.75.dp.toPx()
        val knobR = 2.4.dp.toPx()
        val gap = knobR + 1.6.dp.toPx()
        val leftX = w * 0.16f
        val rightX = w * 0.84f
        val topY = h * 0.33f
        val botY = h * 0.67f

        val topKnobX = w * (0.37f + 0.28f * progress)
        val botKnobX = w * (0.63f - 0.28f * progress)

        // 上轨两段
        if (topKnobX - gap > leftX) {
            drawLine(tint, Offset(leftX, topY), Offset(topKnobX - gap, topY), sw, androidx.compose.ui.graphics.StrokeCap.Round)
        }
        if (rightX > topKnobX + gap) {
            drawLine(tint, Offset(topKnobX + gap, topY), Offset(rightX, topY), sw, androidx.compose.ui.graphics.StrokeCap.Round)
        }
        drawCircle(tint, radius = knobR, center = Offset(topKnobX, topY), style = androidx.compose.ui.graphics.drawscope.Stroke(width = sw))

        // 下轨两段
        if (botKnobX - gap > leftX) {
            drawLine(tint, Offset(leftX, botY), Offset(botKnobX - gap, botY), sw, androidx.compose.ui.graphics.StrokeCap.Round)
        }
        if (rightX > botKnobX + gap) {
            drawLine(tint, Offset(botKnobX + gap, botY), Offset(rightX, botY), sw, androidx.compose.ui.graphics.StrokeCap.Round)
        }
        drawCircle(tint, radius = knobR, center = Offset(botKnobX, botY), style = androidx.compose.ui.graphics.drawscope.Stroke(width = sw))
    }
}
