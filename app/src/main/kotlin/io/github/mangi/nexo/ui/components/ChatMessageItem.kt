package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.rememberIsForegroundAnimationActive
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.chat.searchReferences

import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.application.conversation.ManualRetryReview
import io.github.mangi.nexo.application.conversation.RetryReview
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.StaticMarkdown
import io.github.mangi.nexo.ui.markdown.StreamingMarkdown
import io.github.mangi.nexo.ui.markdown.StreamingMarkdownState
import io.github.mangi.nexo.ui.markdown.THINKING_LINE_HEIGHT_SP
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.RunTraceMessageUi
import io.github.mangi.nexo.ui.model.SuggestionChipsMessageUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.mangi.nexo.ui.model.ThinkingMessageUi
import io.github.mangi.nexo.ui.model.ToolActivityMessageUi
import io.github.mangi.nexo.ui.model.ToolSummaryMessageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.mangi.nexo.ui.voice.SpeechReadAloudButton
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.RichTooltip
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import top.yukonga.miuix.kmp.basic.TooltipAnchorPosition
import top.yukonga.miuix.kmp.basic.TooltipBox
import top.yukonga.miuix.kmp.basic.TooltipDefaults
import top.yukonga.miuix.kmp.basic.rememberTooltipState
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 等待首个文本片段时的轻量反馈。
 */
@Composable
fun AITypingIndicator(modifier: Modifier = Modifier) {
    val animate = rememberIsForegroundAnimationActive()
    val infiniteTransition = if (animate) rememberInfiniteTransition(label = "dots") else null
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(3) { index ->
            val delay = index * 150
            val alphaState = infiniteTransition?.animateFloat(
                initialValue = 0.3f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(600, delayMillis = delay, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "alpha_$index"
            )
            Box(
                modifier = Modifier
                    .size(6.dp)
                    // 在绘制图层阶段读取动画值，避免每帧触发 Row/Box 重组
                    .graphicsLayer { alpha = alphaState?.value ?: (0.45f + index * 0.2f) }
                    .background(MiuixTheme.colorScheme.onSurfaceVariantSummary, CircleShape)
            )
        }
    }
}

/**
 * 只有正在执行的状态才持有无限动画。返回 [State] 并在绘制/图层阶段读取，
 * 帧间不触发思考块或压缩提示重组；历史条目保持静态。
 */
@Composable
internal fun rememberActivePulseState(
    active: Boolean,
    label: String,
): State<Float>? {
    if (!active || !rememberIsForegroundAnimationActive()) return null
    val transition = rememberInfiniteTransition(label = label)
    return transition.animateFloat(
        initialValue = 0.58f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(820, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "${label}_alpha",
    )
}

internal val LocalRetryFailure = compositionLocalOf<(suspend (String) -> RetryReview?)?> { null }

@Composable
internal fun ChatMessageItem(
    message: AgentChatMessageUi,
    onSuggestionClick: (String) -> Unit,
    onRunTraceClick: () -> Unit,
    onOpenBrowser: () -> Unit,
    showBrowserShortcut: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    assistantOverlay: Boolean = false,
    retainedStreamingState: StreamingMarkdownState? = null,
    showCopyAction: Boolean = true,
    showMessageActions: Boolean = false,
    messageActionsEnabled: Boolean = true,
    isEditing: Boolean = false,
    onEditMessage: (String) -> Unit = {},
    onDeleteMessage: (String) -> Unit = {},
    onRegenerateMessage: (String) -> Unit = {},
    onForkMessage: ((String) -> Unit)? = null,
    onCreateTaskFromMessage: ((String) -> Unit)? = null,
    onOpenPermissions: (() -> Unit)? = null,
    onStopWaiting: (() -> Unit)? = null,
    onSelectReplyCandidate: (String, Int) -> Unit = { _, _ -> },
    allowMessageChanges: Boolean = true,
    identity: ConversationMessageIdentity? = null,
    lastInChat: Boolean = false,
) {
    val content: @Composable (Modifier) -> Unit = { contentModifier ->
        when (message) {
            is UserMessageUi -> UserMessageBubble(
                message = message,
                assistantOverlay = assistantOverlay,
                actionsEnabled = messageActionsEnabled || !allowMessageChanges,
                allowChanges = allowMessageChanges,
                isEditing = isEditing,
                onEdit = { onEditMessage(message.id) },
                onDelete = { onDeleteMessage(message.id) },
                onFork = onForkMessage?.let { callback -> { callback(message.id) } },
                onCreateTask = onCreateTaskFromMessage?.let { callback -> { callback(message.id) } },
                modifier = contentModifier,
            )
            is AgentMessageUi -> AgentMessageBlock(
                message = message,
                allowSpeech = true,
                assistantOverlay = assistantOverlay,
                retainedStreamingState = retainedStreamingState,
                showCopyAction = showCopyAction,
                showMessageActions = showMessageActions && allowMessageChanges,
                showCharacterIdentity = identity == null,
                previewLines = identity?.previewLines,
                compactSpeechByDefault = identity?.compactSpeechByDefault == true,
                speechDigest = identity?.speechDigest,
                roleBadge = identity?.roleBadge,
                isSummary = identity?.isSummary == true,
                messageActionsEnabled = messageActionsEnabled,
                onDelete = { onDeleteMessage(message.id) },
                onRegenerate = { onRegenerateMessage(message.id) },
                onFork = onForkMessage?.let { callback -> { callback(message.id) } },
                onEdit = { onEditMessage(message.id) },
                onSelectCandidate = { onSelectReplyCandidate(message.id, it) },
                modifier = contentModifier,
            )
            is SystemNoticeMessageUi -> if (message.code == SystemNoticeCode.ApprovalWaiting) {
                ApprovalWaitingHost(message, contentModifier)
            } else if (message.code == SystemNoticeCode.AccessibilityWaiting) {
                AccessibilityWaitCard(message, onOpenPermissions, onStopWaiting, contentModifier)
            } else if (message.code == SystemNoticeCode.ContextCompaction) {
                ContextCompactionMarker(message = message, modifier = contentModifier)
            } else {
                val retry = LocalRetryFailure.current
                val canRetry = lastInChat && allowMessageChanges && messageActionsEnabled && ManualRetryReview.retryable(message.code)
                Column(modifier = contentModifier) {
                AgentMessageBlock(
                    message = AgentMessageUi(
                        id = message.id,
                        content = buildString {
                            append(
                                stringResource(
                                    when (message.code) {
                                        SystemNoticeCode.Stopped -> R.string.system_notice_stopped
                                        SystemNoticeCode.EmptyResult -> R.string.system_notice_empty_result
                                        SystemNoticeCode.ContextCompaction -> R.string.context_compaction
                                        SystemNoticeCode.AccessibilityWaiting -> R.string.accessibility_wait_title
                                        SystemNoticeCode.ModelRetry -> R.string.system_notice_model_retry
                                        SystemNoticeCode.RuntimeFailed -> R.string.system_notice_runtime_failed
                                        SystemNoticeCode.ApprovalWaiting -> R.string.system_notice_approval_waiting
                                        SystemNoticeCode.Interrupted -> R.string.system_notice_interrupted
                                    },
                                ),
                            )
                            message.detail?.takeIf(String::isNotBlank)?.let { detail ->
                                append("\n\n")
                                append(detail)
                            }
                        },
                        renderMarkdown = false,
                    ),
                    assistantOverlay = false,
                    retainedStreamingState = null,
                    showCopyAction = showCopyAction,
                    showMessageActions = showMessageActions && allowMessageChanges && !ManualRetryReview.retryable(message.code),
                    showCharacterIdentity = identity == null,
                    messageActionsEnabled = messageActionsEnabled,
                    onDelete = { onDeleteMessage(message.id) },
                    onRegenerate = { onRegenerateMessage(message.id) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (canRetry && retry != null) RetryNoticeAction(message.id, retry)
                }
            }
            is ThinkingMessageUi -> ThinkingRow(
                message = message,
                retainedStreamingState = retainedStreamingState,
                modifier = contentModifier,
                compact = compact,
            )
            is RunTraceMessageUi -> RunTraceRow(message = message, onClick = onRunTraceClick, modifier = contentModifier)
            is ToolActivityMessageUi -> ToolActivityInline(
                message = message,
                onOpenBrowser = onOpenBrowser,
                showBrowserShortcut = showBrowserShortcut,
                modifier = contentModifier,
                compact = compact,
            )
            is ToolSummaryMessageUi -> ToolSummaryInline(message = message, modifier = contentModifier, compact = compact)
            is SuggestionChipsMessageUi -> SuggestionChipsRow(message = message, onSuggestionClick = onSuggestionClick, modifier = contentModifier)
        }
    }
    if (identity == null) {
        content(modifier)
    } else {
        Column(modifier = modifier.fillMaxWidth()) {
            ConversationAuthorHeader(identity)
            content(Modifier)
        }
    }
}

@Composable
private fun RetryNoticeAction(messageId: String, retry: suspend (String) -> RetryReview?) {
    val scope = rememberCoroutineScope()
    var checking by remember(messageId) { mutableStateOf(false) }
    var review by remember(messageId) { mutableStateOf<RetryReview?>(null) }
    val colors = MiuixTheme.colorScheme
    Row(
        Modifier.padding(start = 18.dp, bottom = 8.dp).clip(RoundedCornerShape(16.dp))
            .background(colors.primary.copy(alpha = .09f))
            .clickable(enabled = !checking) {
                checking = true
                scope.launch {
                    try {
                        review = retry(messageId)
                    } catch (error: kotlinx.coroutines.CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        review = RetryReview.UNKNOWN
                    } finally {
                        checking = false
                    }
                }
            }.padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(NexoIcons.Refresh, null, Modifier.size(16.dp), tint = colors.primary)
        Text(if (checking) "核对中…" else "重试", color = colors.primary, style = MiuixTheme.textStyles.footnote1)
    }
    review?.let { result ->
        NexoWindowBottomSheet(show = true, title = "核对上次操作", onDismissRequest = { review = null }) {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(result.explanation)
                result.receipts.forEach { Text(it, color = colors.onSurfaceVariantSummary) }
            }
        }
    }
}

// ── 用户消息：轻盈美观气泡 ──────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UserMessageBubble(
    message: UserMessageUi,
    assistantOverlay: Boolean,
    actionsEnabled: Boolean,
    allowChanges: Boolean,
    isEditing: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onFork: (() -> Unit)? = null,
    onCreateTask: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val tooltipState = rememberTooltipState(isPersistent = true)
    val menuScope = rememberCoroutineScope()
    val showMenu: () -> Unit = { menuScope.launch { tooltipState.show() } }
    val menuGestures = if (actionsEnabled) {
        Modifier.semantics {
            onLongClick { showMenu(); true }
        }.pointerInput(tooltipState) {
            detectTapGestures(onLongPress = { showMenu() })
        }.pointerInput(tooltipState) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                        event.changes.forEach { it.consume() }
                        showMenu()
                    }
                }
            }
        }
    } else Modifier
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(actionsEnabled) {
        if (!actionsEnabled) tooltipState.dismiss()
    }
    LaunchedEffect(tooltipState) {
        snapshotFlow { tooltipState.isVisible }.collect { visible ->
            if (visible) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }
    val visiblePrompt = remember(message.content) {
        AgentFileReferencePromptCodec.parse(message.content)
    }
    val rawAppearance = io.github.mangi.nexo.ui.app.LocalAppearanceSettings.current
    val appearance = remember(rawAppearance) { rawAppearance.normalized() }
    val streamMetrics = remember(appearance, assistantOverlay) { resolveChatStreamMetrics(appearance, assistantOverlay) }
    val messageBodyStyle = io.github.mangi.nexo.ui.markdown.messageBodyTextStyle()
    val isDarkBg = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val overlayBubbleColor = if (isDarkBg) {
        Color(0xFF37393D)
    } else {
        Color(0xFFE5E7EA)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = if (assistantOverlay) 16.dp else if (io.github.mangi.nexo.ui.app.LocalNexoPresentationProfile.current.id in CompactMessageProfileIds) 16.dp else 20.dp,
                vertical = streamMetrics.itemVerticalPadding,
            ),
        horizontalAlignment = Alignment.End,
    ) {
        val msgTokens = LocalNexoDesignTokens.current
        val msgGlass = msgTokens.skin.isGlass
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                positioning = TooltipAnchorPosition.Below,
            ),
            tooltip = {
                RichTooltip(
                    colors = if (msgGlass) TooltipDefaults.richTooltipColors(containerColor = Color.Transparent) else TooltipDefaults.richTooltipColors(),
                    insideMargin = if (msgGlass) PaddingValues(0.dp) else PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    val actionContent: @Composable () -> Unit = {
                        FlowRow(modifier = Modifier.widthIn(max = 280.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            MessageTooltipAction(
                                icon = NexoIcons.ContentCopy,
                                label = stringResource(R.string.ui_copy_4edd1d),
                                onClick = {
                                    @Suppress("DEPRECATION")
                                    clipboardManager.setText(invocationReferenceText(message.content, false))
                                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                    tooltipState.dismiss()
                                },
                            )
                            if (allowChanges) {
                                MessageTooltipAction(
                                    icon = NexoIcons.Edit,
                                    label = stringResource(R.string.ui_edit_a7f814),
                                    onClick = {
                                        tooltipState.dismiss()
                                        onEdit()
                                    },
                                )
                                MessageTooltipAction(
                                    icon = NexoIcons.Delete,
                                    label = stringResource(R.string.ui_delete_3755f5),
                                    onClick = {
                                        tooltipState.dismiss()
                                        onDelete()
                                    },
                                )
                                onFork?.let { fork ->
                                    MessageTooltipAction(icon = NexoIcons.MirroredCallSplit, label = stringResource(R.string.branch_create),
                                        onClick = { tooltipState.dismiss(); fork() })
                                }
                                onCreateTask?.let { create ->
                                    MessageTooltipAction(icon = NexoIcons.AddTask, label = stringResource(R.string.chat_create_automation),
                                        onClick = { tooltipState.dismiss(); create() })
                                }
                            }
                        }
                    }
                    if (msgGlass) {
                        NexoGlassPopupSurface(
                            cornerRadius = 16.dp,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            actionContent()
                        }
                    } else {
                        actionContent()
                    }
                }
            },
            state = tooltipState,
            focusable = true,
            enableUserInput = false,
        ) {
            val tokens = LocalNexoDesignTokens.current
            val p2Style = io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2UiStyle.current
            val opacityMul = appearance.glassOpacityMultiplier
            val scaledBubbleShape = rememberUserBubbleShape(
                bubbleStyle = streamMetrics.bubbleStyle,
                isEditing = isEditing,
                cornerRadiusScale = tokens.cornerRadiusScale,
                pluginBubbleRadius = p2Style?.bubbleRadius,
            )
            val customBubbleBg = io.github.mangi.nexo.ui.screens.plugin2.parsePlugin2Color(
                p2Style?.bubbleUserColor,
                MiuixTheme.colorScheme.primary,
                MiuixTheme.colorScheme.surfaceContainerHigh,
                MiuixTheme.colorScheme.onSurface,
            )
            Column(
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .then(menuGestures)
                    .chatUserBubbleSurface(
                        metrics = streamMetrics,
                        shape = scaledBubbleShape,
                        assistantOverlay = assistantOverlay,
                        overlayBubbleColor = overlayBubbleColor,
                        customBubbleBg = customBubbleBg,
                        opacityMul = opacityMul,
                    )
                    .then(
                        if (isEditing) {
                            Modifier.border(
                                width = 1.dp,
                                color = MiuixTheme.colorScheme.primary,
                                shape = scaledBubbleShape,
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(
                        horizontal = streamMetrics.bubbleHorizontalPadding,
                        vertical = streamMetrics.bubbleVerticalPadding,
                    ),
            ) {
                var selectedImagePreview by remember(message.images) { mutableStateOf<String?>(null) }
                if (message.images.isNotEmpty()) {
                    val imgLabel = stringResource(R.string.chat_image_attachment)
                    val imgLabels = remember(message.images.size, imgLabel) { List(message.images.size) { imgLabel } }
                    NexoImageGrid(
                        uris = message.images,
                        labels = imgLabels,
                        onOpenImage = { index -> selectedImagePreview = message.images.getOrNull(index) },
                        modifier = Modifier.padding(bottom = if (visiblePrompt.request.isNotBlank() || visiblePrompt.references.isNotEmpty()) 8.dp else 0.dp),
                    )
                }
                selectedImagePreview?.let { uri ->
                    NexoImagePreview(uri, stringResource(R.string.chat_image_attachment), true,
                        onDismiss = { selectedImagePreview = null })
                }
                if (visiblePrompt.references.isNotEmpty()) {
                    SentMediaAttachments(
                        references = visiblePrompt.references,
                        modifier = Modifier.padding(
                            bottom = if (visiblePrompt.request.isNotBlank()) 8.dp else 0.dp
                        ),
                    )
                }
                if (visiblePrompt.request.isNotBlank()) {
                    val renderedRequest = remember(visiblePrompt.request, isDarkBg) {
                        invocationReferenceText(visiblePrompt.request, isDarkBg)
                    }
                    SelectionContainer {
                        Text(
                            text = renderedRequest,
                            style = messageBodyStyle,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                    }
                }
                if (message.isEdited) {
                    Text(
                        text = stringResource(R.string.ui_edited_c36776),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
        val optimizedPrompt = message.sentOptimizedPrompt?.takeIf { !assistantOverlay && it.isNotBlank() }
        if (optimizedPrompt != null) {
            var expanded by remember(message.id, message.content, optimizedPrompt) { mutableStateOf(false) }
            IconButton(
                onClick = { expanded = !expanded },
                minWidth = AnswerActionSize,
                minHeight = AnswerActionSize,
            ) {
                Icon(
                    imageVector = NexoIcons.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.conversation_optimized_prompt_collapse
                        else R.string.conversation_optimized_prompt_expand,
                    ),
                    modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = if (expanded) 180f else 0f },
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.75f),
                )
            }
            if (expanded) {
                SelectionContainer(
                    modifier = Modifier.widthIn(max = 320.dp).padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = optimizedPrompt,
                        style = messageBodyStyle,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageTooltipAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            // 下方文字已经命名该操作，图标不再重复朗读。
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MiuixTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}

// ── 上下文压缩：时间线中的轻量胶囊标记 ─────────────────────────────────

/**
 * 压缩不是一轮对话结果，而是上下文维护事件；用居中胶囊标记与助手正文区分，
 * 进行中通过图标脉冲反馈，结束后保留压缩前后的 token 信息。
 */
@Composable
private fun ContextCompactionMarker(
    message: SystemNoticeMessageUi,
    modifier: Modifier = Modifier,
) {
    val themeTokens = io.github.mangi.nexo.ui.app.LocalNexoThemeTokens.current
    val pulseAlphaState = rememberActivePulseState(active = message.running, label = "compaction_pulse")
    var inspect by remember(message.id) { mutableStateOf(false) }
    if (inspect) {
        NexoFloatingDialog(onDismissRequest = { inspect = false }) {
            Text("本轮压缩摘要", style = MiuixTheme.textStyles.title3)
            Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                message.detail?.let { Text(it, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.footnote1) }
                SelectionContainer {
                    StaticMarkdown(content = message.compactionSummary ?: "这次压缩没有可查看的摘要。", tone = MarkdownTone.Answer)
                }
            }
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(if (themeTokens.isGlass) themeTokens.surface.overlay else themeTokens.surface.nestedWell)
                .border(
                    themeTokens.border.hairlineWidth,
                    themeTokens.border.hairlineColor,
                    RoundedCornerShape(percent = 50),
                )
                .clickable(enabled = !message.running, onClickLabel = "查看本轮压缩摘要") { inspect = true }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = NexoIcons.Compress,
                contentDescription = null,
                modifier = Modifier
                    .size(12.dp)
                    .graphicsLayer { alpha = if (message.running) pulseAlphaState?.value ?: 1f else 1f },
                tint = if (message.running) {
                    MiuixTheme.colorScheme.primary
                } else {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
            )
            Spacer(modifier = Modifier.width(6.dp))
            NexoSingleLineText(
                text = message.detail?.takeIf(String::isNotBlank)
                    ?: stringResource(R.string.context_compaction),
                style = MiuixTheme.textStyles.footnote1,
                modifier = Modifier.weight(1f, fill = false),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (!message.running) Icon(NexoIcons.ChevronRight, null, Modifier.size(16.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

// ── Agent 结果 ───────────────────────────────────────────────────────

@Composable
private fun AgentMessageBlock(
    message: AgentMessageUi,
    allowSpeech: Boolean = false,
    assistantOverlay: Boolean = false,
    retainedStreamingState: StreamingMarkdownState?,
    showCopyAction: Boolean,
    showMessageActions: Boolean,
    messageActionsEnabled: Boolean,
    onDelete: () -> Unit,
    onRegenerate: () -> Unit,
    onFork: (() -> Unit)? = null,
    onEdit: () -> Unit = {},
    onSelectCandidate: (Int) -> Unit = {},
    showCharacterIdentity: Boolean = true,
    previewLines: Int? = null,
    compactSpeechByDefault: Boolean = false,
    speechDigest: MeetingSpeechDigest? = null,
    roleBadge: String? = null,
    isSummary: Boolean = false,
    modifier: Modifier = Modifier,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    var copied by remember(message.id) { mutableStateOf(false) }
    val keepStreamingMarkdown = remember(message.id) { message.isStreaming }
    DisposableEffect(retainedStreamingState) {
        retainedStreamingState?.attachContent()
        onDispose { retainedStreamingState?.detachContent() }
    }
    var streamingRevealComplete by remember(message.id) {
        mutableStateOf(!keepStreamingMarkdown)
    }
    // 渲染会话由列表层按 message.id 持有，item 滚出视口被销毁后滑回时复用同一
    // 会话；没有外部持有者时（如嵌套条目）退回组合内 remember，行为与之前一致。
    val streamingState = if (keepStreamingMarkdown) {
        retainedStreamingState ?: remember(message.id) { StreamingMarkdownState() }
    } else {
        null
    }
    val completedDocument = (streamingState ?: retainedStreamingState)
        ?.snapshot?.completedDocumentFor(message.content)
    val revealComplete = streamingRevealComplete && !message.isStreaming &&
        (streamingState == null || completedDocument != null)
    val completedRevealedContent = message.content.takeIf { revealComplete }
    LaunchedEffect(retainedStreamingState, completedRevealedContent) {
        retainedStreamingState?.revealedContent = completedRevealedContent
    }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1_400)
            copied = false
        }
    }

    val character = LocalRoleplayChat.current.takeIf { showCharacterIdentity && !assistantOverlay }
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val useCompactSpeechCard = !message.isStreaming &&
        (previewLines != null || (compactSpeechByDefault && speechDigest != null))
    val artifactContext = androidx.compose.ui.platform.LocalContext.current
    val artifactAccess = remember(artifactContext) { io.github.mangi.nexo.data.repository.NexoArtifactAccess(artifactContext) }
    val artifactActionScope = androidx.compose.runtime.rememberCoroutineScope()
    var imagePreview by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    val isGreeting = character != null && message.id.startsWith(GreetingMessagePrefix)
    val rawAppearance = io.github.mangi.nexo.ui.app.LocalAppearanceSettings.current
    val appearance = remember(rawAppearance) { rawAppearance.normalized() }
    val streamMetrics = remember(appearance, assistantOverlay) { resolveChatStreamMetrics(appearance, assistantOverlay) }
    val messageTypography = appearance.messageTypography
    val messageBodyStyle = io.github.mangi.nexo.ui.markdown.messageBodyTextStyle()
    val richBlockKind = remember(message.renderMarkdown, message.content, message.isStreaming) {
        if (message.renderMarkdown && !message.isStreaming) classifyRichCodeBlock(null, message.content) else null
    }
    val compactInlineStyle = if (useCompactSpeechCard && message.renderMarkdown && completedDocument == null && richBlockKind == null) {
        io.github.mangi.nexo.ui.markdown.rememberMarkdownStyle(MarkdownTone.Answer).inline
    } else null
    var prewarmedDocument by remember(message.id, message.content, compactInlineStyle) {
        mutableStateOf(compactInlineStyle?.let { io.github.mangi.nexo.ui.markdown.staticMarkdownDocumentCache.get(message.content, it) })
    }
    LaunchedEffect(message.id, message.content, compactInlineStyle) {
        val style = compactInlineStyle ?: return@LaunchedEffect
        if (prewarmedDocument != null || message.content.isBlank()) return@LaunchedEffect
        prewarmedDocument = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            io.github.mangi.nexo.ui.markdown.staticMarkdownDocumentCache.get(message.content, style)
                ?: io.github.mangi.nexo.ui.markdown.staticMarkdownDocumentCache.parse(message.content, style)
        }
    }
    val fullBody: @Composable () -> Unit = {
        when {
            !messageTypography.renderMarkdown && message.content.isNotBlank() -> {
                SelectionContainer { Text(text = message.content, style = messageBodyStyle, color = MiuixTheme.colorScheme.onSurface) }
            }
            message.contentParts.isNotEmpty() && !message.isStreaming && (streamingState == null || revealComplete) -> {
                SelectionContainer {
                    NexoContentPartList(
                        parts = message.contentParts,
                        resolveArtifact = NexoArtifactUriResolver { null },
                        onOpenFile = { artifact -> artifactActionScope.launch {
                            runCatching { artifactAccess.launch(artifact.value) }.onFailure {
                                NexoNotice.show(artifactContext, "文件暂不可打开", NexoNotice.SHORT)
                            }
                        } },
                        onOpenImage = { uri, label, artId -> imagePreview = Triple(uri, label, artId) },
                    )
                }
            }
            message.content.isBlank() && message.isStreaming -> AITypingIndicator(Modifier.padding(top = 4.dp))
            streamingState != null && !revealComplete -> StreamingMarkdown(
                state = streamingState, content = message.content, isStreaming = message.isStreaming,
                tone = MarkdownTone.Answer, onRevealCompleteChange = { streamingRevealComplete = it }, modifier = Modifier.fillMaxWidth(),
            )
            richBlockKind != null -> {
                ChatRichBlockCard(
                    kind = richBlockKind,
                    code = message.content,
                    language = null,
                )
            }
            message.renderMarkdown -> SelectionContainer {
                StaticMarkdown(content = message.content, tone = MarkdownTone.Answer, parsed = completedDocument ?: prewarmedDocument, modifier = Modifier.fillMaxWidth())
            }
            message.content.isNotBlank() -> SelectionContainer {
                Text(text = message.content, style = messageBodyStyle, color = MiuixTheme.colorScheme.onSurface)
            }
        }
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = if (assistantOverlay) 16.dp else 20.dp,
                vertical = streamMetrics.itemVerticalPadding,
            ),
    ) {
        if (character != null) {
            CharacterReplyHeader(character = character, isGreeting = isGreeting)
        }
        if (useCompactSpeechCard) {
            val summaryActions = LocalMeetingSummaryActions.current
            MeetingCompactSpeechCard(
                digest = speechDigest,
                roleBadge = roleBadge,
                isSummary = isSummary || previewLines != null,
                previewLines = previewLines,
                rawContent = message.content,
                expanded = expanded,
                onToggleExpanded = { expanded = !expanded },
                onExtractTask = summaryActions?.onExtractTask?.let { extract -> { extract(message.id, message.content) } },
                expandedContent = fullBody,
            )
        } else {
            Box(modifier = Modifier.fillMaxWidth().chatAgentReplyContainer(streamMetrics, assistantOverlay)) {
                fullBody()
            }
        }

        val references = if (message.isStreaming) emptyList() else remember(message.content, message.searchSuggestionsHtml) { searchReferences(message.content, message.searchSuggestionsHtml) }
        val referenceContext = androidx.compose.ui.platform.LocalContext.current
        var referenceError by remember { mutableStateOf<String?>(null) }
        io.github.zhh_lgtm.nexo.ui.chat.ChatReferences(
            references = references,
            modifier = Modifier.padding(top = 8.dp),
            onOpen = { url ->
                try {
                    referenceContext.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).addCategory(android.content.Intent.CATEGORY_BROWSABLE))
                } catch (_: android.content.ActivityNotFoundException) {
                    referenceError = "没有可打开链接的浏览器"
                } catch (_: SecurityException) {
                    referenceError = "当前无法打开链接"
                }
            },
        )
        referenceError?.let { Text(it, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) }
        imagePreview?.let { (uri, label, artifactId) ->
            NexoImagePreview(uri = uri, label = label, show = true,
                artifactId = artifactId.takeIf(String::isNotBlank), onDismiss = { imagePreview = null })
        }

        // 回答显现完成后才出现操作行；淡入展开避免贴底滚动时整页突然跳动一行高度。
        AnimatedVisibility(
            visible = showCopyAction &&
                !message.isStreaming &&
                message.content.isNotBlank() &&
                revealComplete,
            enter = fadeIn(tween(160)) + expandVertically(tween(160)),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(120)),
        ) {
            ChatReplyActionBar(
                message = message,
                copied = copied,
                onCopied = { copied = true },
                allowSpeech = allowSpeech,
                showMessageActions = showMessageActions,
                messageActionsEnabled = messageActionsEnabled,
                onRegenerate = onRegenerate,
                onFork = onFork,
                onEdit = onEdit,
                onDelete = onDelete,
                showReplyMetrics = streamMetrics.showReplyMetrics,
                trailingSlot = if (showMessageActions && message.characterEditable && message.candidateCount > 1) {
                    {
                        CandidateSwitcher(
                            selected = message.selectedCandidate,
                            count = message.candidateCount,
                            enabled = messageActionsEnabled,
                            onSelect = onSelectCandidate,
                        )
                    }
                } else null,
            )
        }
    }
}

/** 开场白消息由开始对话时写入，标识前缀与写入方保持一致。 */
private const val GreetingMessagePrefix = "greeting-"

internal data class MeetingSummaryActions(
    val onExtractTask: ((messageId: String, content: String) -> Unit)? = null,
)

private val CompactMessageProfileIds = setOf("omni", "aurora")

internal val LocalMeetingSummaryActions = compositionLocalOf<MeetingSummaryActions?> { null }

/**
 * 角色回复的署名行：小头像加角色名，开场白额外标注“故事开始”。
 * 正文保持与普通回答同宽，避免为头像缩进后长段落在窄屏上过于拥挤。
 */
@Composable
private fun CharacterReplyHeader(character: RoleplayChatUi, isGreeting: Boolean) {
    Row(
        modifier = Modifier.padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CharacterAvatar(
            name = character.characterName,
            avatarPath = character.avatarPath,
            size = 28.dp,
            shape = CircleShape,
        )
        Spacer(Modifier.width(8.dp))
        NexoSingleLineText(
            text = character.characterName,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (isGreeting) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.chat_character_story_start),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.1f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

/** 思考卡片与运行记录等全宽描边卡片共用的圆角与描边强度，相邻时轮廓一致。 */
private val ChatCardCorner = 12.dp
private const val ChatCardOutlineAlpha = 0.5f

/** 回答操作按钮的触控尺寸；行整体左移半个尺寸减去图标半宽，使图标落在工作过程图标的中心线上。 */
internal val AnswerActionSize = 30.dp

/** 回答下方的轻量操作：图标显式着色，因此禁用态需要自己换成禁用色，否则看起来仍可点。 */
@Composable
internal fun AnswerActionButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        minWidth = AnswerActionSize,
        minHeight = 34.dp,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(15.5.dp),
            tint = when {
                !enabled -> MiuixTheme.colorScheme.disabledOnSurface
                tint != null -> tint
                else -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.78f)
            },
        )
    }
}

@Composable
private fun CandidateSwitcher(
    selected: Int,
    count: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 2.dp),
    ) {
        AnswerActionButton(
            icon = NexoIcons.ChevronLeft,
            contentDescription = stringResource(R.string.chat_previous_candidate),
            onClick = { onSelect(selected - 1) },
            enabled = enabled && selected > 0,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = "${selected + 1}/$count",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 28.dp),
        )
        AnswerActionButton(
            icon = NexoIcons.ChevronRight,
            contentDescription = stringResource(R.string.chat_next_candidate),
            onClick = { onSelect(selected + 1) },
            enabled = enabled && selected < count - 1,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

// ── 思考过程 ─────────────────────────────────────────────────────────

@Composable
internal fun ThinkingRow(
    message: ThinkingMessageUi,
    retainedStreamingState: StreamingMarkdownState?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    DisposableEffect(retainedStreamingState) {
        retainedStreamingState?.attachContent()
        onDispose { retainedStreamingState?.detachContent() }
    }
    // null 表示跟随思考生命周期；用户点过之后只认手动选择。
    var manualExpanded by rememberSaveable(message.id) { mutableStateOf<Boolean?>(null) }
    val keepStreamingMarkdown = remember(message.id) { message.isStreaming }
    val streamingState = if (keepStreamingMarkdown) {
        retainedStreamingState ?: remember(message.id) { StreamingMarkdownState() }
    } else {
        null
    }
    val completedDocument = (streamingState ?: retainedStreamingState)
        ?.snapshot?.completedDocumentFor(message.content)
    // 展开态必须在组合期同步推导：若经 LaunchedEffect 晚一帧收起，思考结束的那一帧尾部窗口
    // 已解除而正文仍展开，会以全文高度闪现一帧，再从该高度执行收起动画。
    val expanded = manualExpanded ?: message.isStreaming
    // 自动模式下高度上限覆盖到收起动画结束，退出过程不会先撑开再收拢。
    val tailWindow = manualExpanded == null

    val pulseAlphaState = rememberActivePulseState(
        active = message.isStreaming,
        label = "thinking_pulse",
    )

    // compact 模式渲染在工作过程时间线内，节点徽章已承担图标，这里只保留文字与展开控制。
    val containerModifier = if (compact) {
        modifier.fillMaxWidth()
    } else {
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .nexoGlassSurface(cornerRadius = ChatCardCorner, elevated = false, shadowElevation = 1.dp)
    }

    Column(modifier = containerModifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable {
                    // 尾部窗口下点击视为要看全文，保持展开并放开高度限制。
                    manualExpanded = (tailWindow && expanded) || !expanded
                }
                .then(
                    if (compact) {
                        Modifier.heightIn(min = WorkRowHeight)
                    } else {
                        Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!compact) {
                Icon(
                    imageVector = NexoIcons.Lightbulb,
                    contentDescription = null,
                    modifier = Modifier
                        .size(15.dp)
                        .graphicsLayer { alpha = if (message.isStreaming) pulseAlphaState?.value ?: 1f else 1f },
                    tint = if (message.isStreaming) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            ShimmerText(
                active = message.isStreaming,
                text = if (message.isStreaming) {
                    stringResource(R.string.reasoning_in_progress)
                } else {
                    message.elapsedSeconds?.takeIf { it > 0 }?.let { seconds ->
                        pluralStringResource(
                            R.plurals.reasoning_completed_seconds,
                            seconds,
                            seconds,
                        )
                    } ?: stringResource(R.string.reasoning_completed)
                },
                style = MiuixTheme.textStyles.body2,
                color = if (message.isStreaming) {
                    MiuixTheme.colorScheme.onSurface
                } else {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
                modifier = Modifier.weight(1f, fill = !compact),
            )
            ExpandChevron(
                expanded = expanded,
                contentDescription = stringResource(
                    if (expanded) R.string.reasoning_collapse else R.string.reasoning_expand,
                ),
                modifier = Modifier.padding(start = 4.dp, end = if (compact) 8.dp else 0.dp),
            )
        }

        AnimatedVisibility(visible = expanded && message.content.isNotBlank()) {
            Column {
                if (!compact) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .height(0.5.dp)
                            .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.45f)),
                    )
                }
                val contentModifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (compact) 0.dp else 12.dp,
                        end = if (compact) 8.dp else 12.dp,
                        top = if (compact) 0.dp else 8.dp,
                        bottom = if (compact) 8.dp else 12.dp,
                    )
                if (streamingState != null &&
                    (message.isStreaming || completedDocument == null || tailWindow)
                ) {
                    ThinkingTailWindow(
                        enabled = tailWindow,
                        modifier = contentModifier,
                    ) {
                        StreamingMarkdown(
                            state = streamingState,
                            content = message.content,
                            isStreaming = message.isStreaming,
                            tone = MarkdownTone.Thinking,
                        )
                    }
                } else {
                    StaticMarkdown(
                        content = message.content,
                        tone = MarkdownTone.Thinking,
                        parsed = completedDocument,
                        modifier = contentModifier,
                    )
                }
            }
        }
    }
}

/**
 * 进行中的思考只露出最近几行：内容按底部对齐超出部分向上裁掉，顶部渐隐提示还有更早内容。
 * 高度封顶后增量不再推高工作过程卡片，列表也不必随每次思考快照重新跟底。
 */
@Composable
private fun ThinkingTailWindow(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        Box(modifier) { content() }
        return
    }
    val maxHeight = with(LocalDensity.current) {
        (THINKING_TAIL_WINDOW_LINES * THINKING_LINE_HEIGHT_SP).sp.toDp()
    }
    val tailFadeMod = remember(maxHeight) {
        Modifier
            .heightIn(max = maxHeight)
            .clipToBounds()
            // 离屏合成只覆盖这块有界区域，用于让渐隐遮罩作用在文字 alpha 上。
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val thresholdPx = maxHeight.toPx() - 1f
                val fadeBrush = Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.35f to Color.Black,
                )
                onDrawWithContent {
                    drawContent()
                    if (size.height >= thresholdPx) {
                        drawRect(
                            brush = fadeBrush,
                            blendMode = BlendMode.DstIn,
                        )
                    }
                }
            }
    }
    Box(modifier = modifier.then(tailFadeMod)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(align = Alignment.Bottom, unbounded = true),
        ) {
            content()
        }
    }
}

private const val THINKING_TAIL_WINDOW_LINES = 4

// ── Run trace：轻量入口行 ─────────────────────────────────────────────

@Composable
private fun RunTraceRow(
    message: RunTraceMessageUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .nexoGlassSurface(cornerRadius = ChatCardCorner, elevated = false, shadowElevation = 1.dp)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = NexoIcons.Check,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = MiuixTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.ui_available_capacity_743337),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = NexoIcons.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.7f),
        )
    }
}

// ── 工具摘要 ──────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolSummaryInline(
    message: ToolSummaryMessageUi,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = if (compact) 10.dp else 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        message.tools.forEach { tool ->
            Row(
                modifier = Modifier
                    .nexoGlassSurface(cornerRadius = 10.dp, elevated = false, shadowElevation = 0.dp)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = iconForTool(tool),
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MiuixTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = toolDisplayName(tool),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
        }
    }
}

// ── 建议语 ────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuggestionChipsRow(
    message: SuggestionChipsMessageUi,
    onSuggestionClick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        message.prompts.forEach { prompt ->
            Row(
                modifier = Modifier
                    .nexoGlassSurface(cornerRadius = 12.dp, elevated = false, shadowElevation = 1.dp)
                    .clickable { onSuggestionClick(prompt) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = NexoIcons.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MiuixTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = prompt,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
