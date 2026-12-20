package io.github.mangi.nexo.ui.overlay

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.overlay.AgentOverlayPhase
import io.github.mangi.nexo.agent.overlay.AgentOverlayState
import io.github.mangi.nexo.agent.overlay.AgentOverlayStatus
import io.github.mangi.nexo.ui.components.NexoPetAvatarBadge
import io.github.mangi.nexo.ui.components.NexoPetMood
import io.github.mangi.nexo.ui.components.NexoPetPreferencesBridge
import io.github.mangi.nexo.ui.components.localizedText
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.ui.components.NexoMotion
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.animation.core.spring

/**
 * 顶部状态胶囊：收起时显示步骤和虚拟屏状态；只在展开时订阅画面。
 * 点击展开补充、暂停、停止及画廊装裱式虚拟屏交互视窗。
 * 位置固定在状态栏下方居中，不随 Agent 的点击位置移动，避免和目标控件重叠。
 * 状态文字只在语义变化时以上滑淡入切换，流式正文不进入胶囊。
 */
@Composable
internal fun AgentOverlayCapsule(
    state: AgentOverlayState,
    expanded: Boolean,
    yielded: Boolean,
    onToggleExpanded: () -> Unit,
    onCollapsedSettled: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onSupplementModeChange: (Boolean) -> Unit,
    onSupplement: (String) -> Unit,
    virtualDisplay: VirtualDisplaySnapshot = VirtualDisplaySnapshot.Inactive,
    onTakeOverVirtualDisplay: () -> Unit = {},
    onResumeVirtualDisplay: () -> Unit = {},
    onEnlargeVirtualDisplay: () -> Unit = {},
    onMoveVirtualDisplay: () -> Unit = {},
    onRetryVirtualDisplay: () -> Unit = {},
    onVirtualDisplayGesture: (VirtualDisplayGestureTarget, Float, Float, Float, Float, Int?, Boolean) -> Unit = { _, _, _, _, _, _, _ -> },
    onReturnToBackgroundVirtualDisplay: () -> Unit = {},
    onCompleteVirtualDisplayIntervention: () -> Unit = {},
    virtualDisplayPreview: io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayPreviewSource? = null,
    virtualDisplayPaused: Boolean = false,
    virtualDisplayTakeoverPending: Boolean = false,
    canPauseVirtualDisplay: Boolean = false,
    virtualDisplaySessions: List<VirtualDisplaySnapshot> = emptyList(),
    onSelectVirtualDisplay: (String) -> Unit = {},
    onDragBy: (Float, Float) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }
    var supplementMode by remember { mutableStateOf(false) }
    var supplementText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val haptic = LocalHapticFeedback.current

    fun setSupplementMode(enabled: Boolean) {
        onSupplementModeChange(enabled)
        supplementMode = enabled
        if (!enabled) supplementText = ""
    }

    // 收起键盘后再切换窗口焦点，避免输入法在窗口失焦瞬间闪退或残留。
    fun leaveSupplementMode(then: () -> Unit = {}) {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
        scope.launch {
            delay(80)
            setSupplementMode(false)
            then()
        }
    }

    LaunchedEffect(expanded) {
        if (!expanded && supplementMode) leaveSupplementMode()
    }

    // 为 Agent 手势让路：离开时快速上移收小淡出，回来时用弹簧落回，只改绘制层不触发重排。
    val clearanceState = animateFloatAsState(
        targetValue = if (yielded) 1f else 0f,
        animationSpec = if (yielded) {
            tween(durationMillis = 180, easing = FastOutLinearInEasing)
        } else {
            spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)
        },
        label = "capsule_clearance",
    )
    val accent by animateColorAsState(overlayPhaseAccent(state.phase), tween(240), label = "capsule_accent")
    val statusText = state.status.localizedText()
    val expandDescription = stringResource(R.string.overlay_capsule_toggle, statusText)
    // 展开进度只驱动绘制层的透明度与位移，不参与测量；控制区用 AnimatedVisibility 只在两端各测一次。
    val expansionState = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow),
        label = "capsule_expansion",
        finishedListener = { value -> if (value == 0f) onCollapsedSettled() },
    )

    if (virtualDisplay.visible && expanded && !supplementMode) {
        if (virtualDisplay.materializingToMain && virtualDisplay.frame != null) return
        // This surface has its own toolbar and material; never compose the generic action row behind it.
        VirtualDisplayStageSection(
            snapshot = virtualDisplay,
            sessions = virtualDisplaySessions,
            accent = accent,
            paused = virtualDisplayPaused,
            takeoverPending = virtualDisplayTakeoverPending,
            expandedPreview = false,
            preview = virtualDisplayPreview,
            onPause = onPause,
            onResume = onResume,
            onTakeOver = onTakeOverVirtualDisplay,
            onResumeAuto = onResumeVirtualDisplay,
            onTogglePreview = onEnlargeVirtualDisplay,
            onMove = onMoveVirtualDisplay,
            onRetry = onRetryVirtualDisplay,
            onGesture = onVirtualDisplayGesture,
            onReturnToBackground = onReturnToBackgroundVirtualDisplay,
            onCompleteIntervention = onCompleteVirtualDisplayIntervention,
            onSelectSession = onSelectVirtualDisplay,
            onCollapse = onToggleExpanded,
            onSupplement = { setSupplementMode(true) },
            onStop = onStop,
            canPause = canPauseVirtualDisplay,
            onDragBy = onDragBy,
            onDragEnd = onDragEnd,
            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp)
                .graphicsLayer {
                    // Hide only while yielding to the Agent, not over the user's background.
                    val clearance = clearanceState.value
                    alpha = 1f - clearance
                    translationY = -12.dp.toPx() * clearance
                },
        )
        return
    }

    val petPrefs = NexoPetPreferencesBridge.current()
    val showPetInCapsule = petPrefs.showInCapsule
    val petMood = remember(state.phase, state.status, virtualDisplay.needsIntervention) {
        capsulePetMood(state, virtualDisplay)
    }

    val targetCapsuleWidth by animateDpAsState(
        targetValue = when {
            virtualDisplay.visible -> MicroLensCapsuleWidth
            else -> DefaultCapsuleWidth
        },
        animationSpec = NexoMotion.fluidSpring(),
        label = "capsule_width",
    )
    AnimatedVisibility(
        visible = visible && !(virtualDisplay.materializingToMain && virtualDisplay.frame != null),
        enter = slideInVertically(NexoMotion.overlaySpring()) { -it } +
            fadeIn(tween(160)),
        exit = slideOutVertically(tween(160)) { -it } + fadeOut(tween(140)),
    ) {
        val headerInteraction = remember { MutableInteractionSource() }
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .width(targetCapsuleWidth)
                    .nexoPressScale(headerInteraction, enabled = true, pressedScale = 0.975f, label = "capsule-press")
                    .graphicsLayer {
                        val expansion = expansionState.value
                        val clearance = clearanceState.value
                        val press = 1f - 0.025f * (1f - expansion) * expansion * 4f
                        val shrink = 1f - 0.08f * clearance
                        scaleX = press * shrink
                        scaleY = press * shrink
                        translationY = -12.dp.toPx() * clearance
                        alpha = 1f - clearance
                        transformOrigin = TransformOrigin(0.5f, 0f)
                    }
                    .nexoGlassSurface(
                        cornerRadius = CapsuleCorner,
                        accent = accent,
                        elevated = true,
                        shadowElevation = 6.dp,
                    ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragEnd = { onDragEnd() },
                                onDragCancel = { onDragEnd() },
                            ) { change, dragAmount ->
                                change.consume()
                                onDragBy(dragAmount.x, dragAmount.y)
                            }
                        }
                        .clickable(
                            interactionSource = headerInteraction,
                            indication = null,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleExpanded()
                            },
                        )
                        .semantics { contentDescription = expandDescription }
                        .padding(
                            start = if (showPetInCapsule) 8.dp else 12.dp,
                            end = if (virtualDisplay.visible && !expanded) 10.dp else 14.dp,
                            top = if (showPetInCapsule) 6.dp else 9.dp,
                            bottom = if (showPetInCapsule) 6.dp else 9.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showPetInCapsule) {
                        Box(
                            modifier = Modifier.size(42.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            NexoPetAvatarBadge(
                                mood = petMood,
                                size = 42.dp,
                                contentDescription = statusText,
                                alwaysAnimateWhenAttached = true,
                                accentOverride = accent,
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(1.5.dp)
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(accent)
                                    .border(1.4.dp, MiuixTheme.colorScheme.surface, CircleShape),
                            )
                        }
                        Spacer(Modifier.width(9.dp))
                    } else {
                        PhaseIndicator(phase = state.phase, accent = accent)
                        Spacer(Modifier.width(9.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        AnimatedContent(
                            targetState = statusText,
                            transitionSpec = {
                                (slideInVertically(tween(220)) { it / 2 } + fadeIn(tween(220))) togetherWith
                                    (slideOutVertically(tween(180)) { -it / 2 } + fadeOut(tween(160))) using
                                    SizeTransform(clip = true) { _, _ -> snap() }
                            },
                            label = "capsule_status",
                        ) { text ->
                            Text(
                                text = text,
                                color = MiuixTheme.colorScheme.onSurface,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        ThoughtLine(thought = if (virtualDisplay.visible && !expanded && virtualDisplay.appName.isNotBlank())
                            virtualDisplay.appName else state.thought.takeIf { state.phase == AgentOverlayPhase.RUNNING }.orEmpty())
                    }
                    AnimatedVisibility(
                        visible = virtualDisplay.visible && !expanded,
                        enter = fadeIn(tween(180)),
                        exit = fadeOut(tween(120)),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(8.dp))
                            VirtualDisplayBadge(snapshot = virtualDisplay, accent = accent)
                        }
                    }
                }

                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow), clip = true) +
                        fadeIn(tween(180, delayMillis = 40)),
                    exit = shrinkVertically(spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium), clip = true) +
                        fadeOut(tween(90)),
                ) {
                    Column(
                        modifier = Modifier
                            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                            .graphicsLayer { translationY = (1f - expansionState.value) * -6.dp.toPx() },
                    ) {
                        if (supplementMode) {
                            OverlaySupplementInput(
                                value = supplementText,
                                onValueChange = { supplementText = it },
                                onCancel = { leaveSupplementMode() },
                                onSend = {
                                    val text = supplementText.trim()
                                    if (text.isNotBlank()) leaveSupplementMode { onSupplement(text) }
                                },
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            ) {
                                CapsuleAction(
                                    icon = NexoIcons.Edit,
                                    label = stringResource(R.string.overlay_supplement),
                                    tint = MiuixTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                    onClick = { setSupplementMode(true) },
                                )
                                if (state.phase == AgentOverlayPhase.RUNNING) {
                                    CapsuleAction(
                                        icon = NexoIcons.Pause,
                                        label = stringResource(R.string.overlay_pause),
                                        tint = MiuixTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                        onClick = onPause,
                                    )
                                } else if (state.phase == AgentOverlayPhase.PAUSED) {
                                    CapsuleAction(
                                        icon = NexoIcons.PlayArrow,
                                        label = stringResource(R.string.overlay_resume),
                                        tint = MiuixTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f),
                                        onClick = onResume,
                                    )
                                }
                                CapsuleAction(
                                    icon = NexoIcons.Stop,
                                    label = stringResource(R.string.action_stop),
                                    tint = MiuixTheme.colorScheme.error,
                                    modifier = Modifier.weight(1f),
                                    onClick = onStop,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 运行中是旋转的弧形光点，暂停为静止空心环，结束为实心点；只在运行时持有帧动画。 */
@Composable
private fun PhaseIndicator(phase: AgentOverlayPhase, accent: Color) {
    val size = 14.dp
    if (phase != AgentOverlayPhase.RUNNING) {
        Box(
            modifier = Modifier
                .size(size)
                .drawBehind {
                    val radius = this.size.minDimension / 2f
                    if (phase == AgentOverlayPhase.PAUSED) {
                        drawCircle(accent, radius * 0.78f, style = androidx.compose.ui.graphics.drawscope.Stroke(radius * 0.32f))
                    } else {
                        drawCircle(accent, radius * 0.6f)
                    }
                },
        )
        return
    }
    val transition = rememberInfiniteTransition(label = "capsule_indicator")
    val rotationState = transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = androidx.compose.animation.core.LinearEasing)),
        label = "capsule_indicator_rotation",
    )
    val breatheState = transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "capsule_indicator_breathe",
    )
    Box(
        modifier = Modifier
            .size(size)
            .graphicsLayer { rotationZ = rotationState.value }
            .drawWithCache {
                val radius = this.size.minDimension / 2f
                val center = Offset(radius, radius)
                val sweepBrush = Brush.sweepGradient(listOf(Color.Transparent, accent), center)
                val stroke = androidx.compose.ui.graphics.drawscope.Stroke(
                    radius * 0.34f,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                )
                val bgTint = accent.copy(alpha = 0.18f)
                onDrawBehind {
                    drawCircle(bgTint, radius)
                    drawArc(
                        brush = sweepBrush,
                        startAngle = 0f,
                        sweepAngle = 300f,
                        useCenter = false,
                        style = stroke,
                    )
                    drawCircle(accent.copy(alpha = breatheState.value), radius * 0.26f, center)
                }
            },
    )
}

/**
 * 思考尾句：单行、从左侧裁掉旧内容，让最新的字始终可见。
 * 流式增量只改文字，不做逐字动画；行的出现与消失用高度不变的淡入淡出，避免胶囊上下跳动。
 */
@Composable
private fun ThoughtLine(thought: String) {
    val shown = thought.isNotBlank()
    val alphaState = animateFloatAsState(if (shown) 1f else 0f, tween(220), label = "thought_alpha")
    var lastThought by remember { mutableStateOf("") }
    if (shown) lastThought = thought
    Text(
        text = lastThought,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        maxLines = 1,
        // 起始端省略：保留尾部最新的推理，像滚动字幕一样向前推进。
        overflow = TextOverflow.StartEllipsis,
        modifier = Modifier
            .padding(top = 1.dp)
            .graphicsLayer { alpha = alphaState.value },
    )
}

@Composable
private fun CapsuleAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = modifier
            .height(36.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.94f, label = "capsule-act-$label")
            .nexoControlSurface(
                cornerRadius = 14.dp,
                accent = tint,
                elevated = false,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp)
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        io.github.mangi.nexo.ui.components.NexoSculptedIcon(
            icon = icon,
            contentDescription = null,
            size = 15.dp,
            tint = tint,
        )
        Text(
            text = label,
            color = tint,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun capsulePetMood(
    state: AgentOverlayState,
    virtualDisplay: VirtualDisplaySnapshot,
): NexoPetMood = when {
    virtualDisplay.needsIntervention -> NexoPetMood.APPROVAL
    state.phase == AgentOverlayPhase.FAILED -> NexoPetMood.ERROR
    state.phase == AgentOverlayPhase.FINISHED -> NexoPetMood.SUCCESS
    state.phase == AgentOverlayPhase.PAUSED -> NexoPetMood.SLEEPING
    state.status == AgentOverlayStatus.WaitingAccessibility -> NexoPetMood.APPROVAL
    state.status == AgentOverlayStatus.SupplementReceived -> NexoPetMood.LISTENING
    state.status is AgentOverlayStatus.RunningTool ||
        state.status is AgentOverlayStatus.HostedToolRunning ||
        state.status == AgentOverlayStatus.GeneratingAnswer -> NexoPetMood.WORKING
    state.status == AgentOverlayStatus.Reasoning -> NexoPetMood.THINKING
    else -> NexoPetMood.IDLE
}

private val CapsuleCorner = 24.dp
