package io.github.mangi.nexo.ui.overlay

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.TouchApp
import top.yukonga.miuix.kmp.basic.Icon
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayPreviewSource
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayFlagProfile
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayFocusObservation
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.from
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayInputOutcome
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLifecycle
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import io.github.zhh_lgtm.nexo.ui.foundation.VirtualDisplayViewport
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.ScreenCornerRadii
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.nexo.agent.virtualdisplay.VirtualTouchEffect
import io.github.mangi.nexo.ui.components.NexoPetAvatarBadge
import io.github.mangi.nexo.ui.components.NexoPetMood
import io.github.mangi.nexo.ui.components.NexoPetPreferencesBridge
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.smoothShape
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.animation.core.spring

@Composable
internal fun VirtualDisplayBadge(snapshot: VirtualDisplaySnapshot, accent: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.clip(smoothShape(12.dp)).background(accent.copy(alpha = 0.12f))
            .padding(horizontal = 7.dp, vertical = 4.dp)) {
        Icon(Icons.Rounded.Layers, contentDescription = null, modifier = Modifier.size(13.dp), tint = accent)
        Text(stageStatus(snapshot), modifier = Modifier.widthIn(max = 92.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = 10.sp, color = MiuixTheme.colorScheme.onSurface)
    }
}

@Composable
private fun stageStatus(snapshot: VirtualDisplaySnapshot): String = stringResource(when {
    snapshot.materializingToMain -> R.string.vd_moving
    snapshot.failureReason == "HANDOFF_UNCONFIRMED" -> R.string.vd_move_unknown
    snapshot.failureReason == "LAUNCH_UNCONFIRMED" -> R.string.vd_launch_unknown
    snapshot.lifecycle == VirtualDisplayLifecycle.RECOVERING -> R.string.settings_virtual_display_recovering
    snapshot.lifecycle == VirtualDisplayLifecycle.FAILED || snapshot.failureReason == "LAUNCH_REJECTED" -> R.string.vd_unavailable
    snapshot.surfacePaused -> R.string.vd_display_paused
    snapshot.failureReason == "NO_TARGET_WINDOW" -> R.string.vd_wait_for_window
    snapshot.failureReason == "NO_FIRST_FRAME" -> R.string.vd_no_frame
    snapshot.lifecycle == VirtualDisplayLifecycle.STARTING || !snapshot.hasPicture -> R.string.settings_virtual_display_starting
    snapshot.needsIntervention -> when (snapshot.interventionReason) {
        VirtualDisplayInterventionReason.CAPTCHA -> R.string.vd_intervention_captcha
        VirtualDisplayInterventionReason.PAYMENT -> R.string.vd_intervention_payment
        VirtualDisplayInterventionReason.LOGIN -> R.string.vd_intervention_login
        else -> R.string.vd_needs_intervention
    }
    snapshot.userControlling -> R.string.overlay_virtual_canvas_takeover
    snapshot.awaitingTargetWindow -> R.string.vd_wait_for_window
    !snapshot.canTryInput -> R.string.vd_view_only
    else -> R.string.vd_auto
})

@Composable
internal fun VirtualDisplayStageSection(
    snapshot: VirtualDisplaySnapshot,
    sessions: List<VirtualDisplaySnapshot>,
    accent: Color,
    paused: Boolean,
    takeoverPending: Boolean,
    expandedPreview: Boolean,
    preview: VirtualDisplayPreviewSource?,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onTakeOver: () -> Unit,
    onResumeAuto: () -> Unit,
    onTogglePreview: () -> Unit,
    onMove: () -> Unit,
    onRetry: () -> Unit,
    onSelectSession: (String) -> Unit,
    onGesture: (VirtualDisplayGestureTarget, Float, Float, Float, Float, Int?, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onCollapse: (() -> Unit)? = null,
    onSupplement: (() -> Unit)? = null,
    onReturnToBackground: (() -> Unit)? = null,
    onCompleteIntervention: (() -> Unit)? = null,
    onStop: () -> Unit,
    canPause: Boolean,
    onDragBy: (Float, Float) -> Unit = { _, _ -> },
    onDragEnd: () -> Unit = {},
) {
    var more by remember(snapshot.sessionId, expandedPreview) { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val status = stageStatus(snapshot)
    val cornerRadius = if (expandedPreview) 20.dp else 22.dp
    val showPet = NexoPetPreferencesBridge.current().showInVirtualDisplay
    val petMood = remember(snapshot.needsIntervention, snapshot.lifecycle, snapshot.failureReason, snapshot.surfacePaused, snapshot.hasPicture, paused) {
        virtualDisplayPetMood(snapshot, paused)
    }
    val canRetry = snapshot.ownerRunId.isNotBlank() && (snapshot.lifecycle == VirtualDisplayLifecycle.FAILED ||
        snapshot.failureReason in setOf("NO_FIRST_FRAME", "NO_TARGET_WINDOW", "LAUNCH_REJECTED"))
    var feedback by remember(snapshot.sessionId) { mutableStateOf<VirtualDisplayInputOutcome?>(null) }
    LaunchedEffect(snapshot.inputResult) {
        feedback = snapshot.inputResult?.outcome?.takeUnless { it == VirtualDisplayInputOutcome.SENT }
        if (feedback != null) { kotlinx.coroutines.delay(3500); feedback = null }
    }
    val feedbackRes = when {
        snapshot.failureReason == "HANDOFF_UNAVAILABLE" -> R.string.vd_move_unavailable
        feedback == VirtualDisplayInputOutcome.REJECTED -> R.string.vd_input_rejected
        feedback == VirtualDisplayInputOutcome.UNCONFIRMED -> R.string.vd_input_unknown
        else -> null
    }
    Column(
        modifier
            .nexoGlassSurface(
                cornerRadius = cornerRadius,
                accent = accent,
                elevated = true,
                shadowElevation = if (expandedPreview) 8.dp else 10.dp,
            )
            .padding(horizontal = if (expandedPreview) 10.dp else 9.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val statusHeadline = when {
            feedbackRes != null -> stringResource(feedbackRes)
            takeoverPending -> stringResource(R.string.vd_wait_for_control)
            paused && !snapshot.userControlling && snapshot.canTryInput -> stringResource(R.string.vd_paused)
            else -> status
        }
        val statusTone = when {
            snapshot.needsIntervention || feedbackRes != null || snapshot.lifecycle == VirtualDisplayLifecycle.FAILED -> colors.error
            snapshot.userControlling || (!paused && snapshot.hasPicture) -> accent
            else -> colors.onSurfaceVariantSummary
        }
        val subLineText = when {
            feedbackRes != null -> status
            snapshot.stepSummary.isNotBlank() -> snapshot.stepSummary
            else -> null
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (expandedPreview) {
                        Modifier
                    } else {
                        Modifier.pointerInput(Unit) {
                            detectDragGestures(
                                onDragEnd = { onDragEnd() },
                                onDragCancel = { onDragEnd() },
                            ) { change, dragAmount ->
                                change.consume()
                                onDragBy(dragAmount.x, dragAmount.y)
                            }
                        }
                    },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (!expandedPreview) {
                Box(
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .width(36.dp)
                        .height(3.5.dp)
                        .clip(CircleShape)
                        .background(colors.onSurface.copy(alpha = if (dark) 0.30f else 0.20f)),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 34.dp)
                    .padding(start = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showPet) {
                    NexoPetAvatarBadge(
                        mood = petMood,
                        size = 30.dp,
                        contentDescription = status,
                        alwaysAnimateWhenAttached = true,
                        accentOverride = accent,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(statusTone.copy(alpha = if (dark) 0.24f else 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(statusTone))
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            snapshot.appName.ifBlank { stringResource(R.string.overlay_virtual_canvas_auto) },
                            modifier = Modifier.weight(1f, fill = false),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = colors.onSurface,
                        )
                        Box(
                            modifier = Modifier
                                .clip(smoothShape(7.dp))
                                .background(statusTone.copy(alpha = if (dark) 0.22f else 0.12f))
                                .padding(horizontal = 5.dp, vertical = 1.5.dp),
                        ) {
                            Text(
                                text = statusHeadline,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = statusTone,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (!subLineText.isNullOrBlank()) {
                        Text(
                            text = subLineText,
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                StageIconButton(
                    icon = if (expandedPreview) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                    label = stringResource(if (expandedPreview) R.string.vd_back_preview else R.string.vd_enlarge_preview),
                    accent = accent,
                    modifier = Modifier.size(30.dp),
                    enabled = snapshot.visible && !snapshot.materializingToMain,
                    onClick = onTogglePreview,
                )
                if (onCollapse != null) {
                    StageIconButton(
                        Icons.Rounded.ExpandLess,
                        stringResource(R.string.overlay_virtual_collapse),
                        accent,
                        modifier = Modifier.size(30.dp),
                        onClick = onCollapse,
                    )
                }
            }
        }
        if (snapshot.needsIntervention) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(smoothShape(10.dp))
                    .background(colors.error.copy(alpha = 0.12f))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = snapshot.interventionPrompt.ifBlank { status },
                    modifier = Modifier.weight(1f),
                    fontSize = 11.sp,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                StagePillButton(
                    label = stringResource(R.string.vd_intervention_done),
                    highlighted = true,
                    accent = accent,
                    enabled = !takeoverPending,
                    onClick = { onCompleteIntervention?.invoke() ?: onResumeAuto() },
                )
            }
        }
        val target = remember(snapshot.lease, snapshot.userControlling, snapshot.manualInputGeneration,
            snapshot.canTryInput, snapshot.width, snapshot.height, paused) {
            if (paused) VirtualDisplayGestureTarget.from(snapshot) else null
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val ratio = snapshot.aspectRatio
                val pictureWidth = minOf(maxWidth, maxHeight * ratio)
                val pictureHeight = minOf(maxHeight, pictureWidth / ratio)
                VirtualDisplayPicture(
                    snapshot = snapshot,
                    preview = preview,
                    target = target,
                    status = status,
                    accent = accent,
                    showPet = showPet,
                    petMood = petMood,
                    modifier = Modifier.size(pictureWidth, pictureHeight),
                    onGesture = onGesture,
                )
            }
            if (more) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { more = false },
                        ),
                )
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = more,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp),
                enter = fadeIn(tween(150)) + scaleIn(
                    initialScale = 0.90f,
                    transformOrigin = TransformOrigin(1f, 1f),
                    animationSpec = spring(dampingRatio = 0.84f, stiffness = Spring.StiffnessMedium),
                ),
                exit = fadeOut(tween(110)) + scaleOut(
                    targetScale = 0.92f,
                    transformOrigin = TransformOrigin(1f, 1f),
                    animationSpec = tween(110),
                ),
            ) {
                val menuShape = smoothShape(16.dp)
                Column(
                    modifier = Modifier
                        .widthIn(min = 166.dp, max = 212.dp)
                        .heightIn(max = 228.dp)
                        .clip(menuShape)
                        .background(colors.surface.copy(alpha = if (dark) 0.90f else 0.93f), menuShape)
                        .border(0.8.dp, colors.onSurface.copy(alpha = if (dark) 0.16f else 0.10f), menuShape)
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    sessions.takeIf { it.size > 1 }?.forEachIndexed { index, item ->
                        StagePillButton(
                            item.appName.ifBlank { stringResource(R.string.vd_display_number, index + 1) },
                            item.sessionId == snapshot.sessionId,
                            accent,
                            enabled = !snapshot.materializingToMain && item.sessionId != snapshot.sessionId,
                            fullWidth = true,
                            onClick = { more = false; onSelectSession(item.sessionId) },
                        )
                    }
                    if (canRetry) StagePillButton(
                        stringResource(R.string.vd_retry),
                        false,
                        accent,
                        enabled = !takeoverPending,
                        fullWidth = true,
                        onClick = { more = false; onRetry() },
                    )
                    StagePillButton(
                        stringResource(R.string.vd_move_to_main),
                        false,
                        accent,
                        enabled = snapshot.active && snapshot.lease != null && !snapshot.materializingToMain &&
                            snapshot.packageName.isNotBlank() && snapshot.failureReason !in setOf("HANDOFF_UNCONFIRMED", "LAUNCH_UNCONFIRMED"),
                        fullWidth = true,
                        onClick = { more = false; onMove() },
                    )
                    if (expandedPreview && onReturnToBackground != null) StagePillButton(
                        stringResource(R.string.vd_return_to_background),
                        true,
                        accent,
                        enabled = !takeoverPending && !snapshot.materializingToMain,
                        fullWidth = true,
                        onClick = { more = false; onReturnToBackground() },
                    )
                    if (onSupplement != null) StagePillButton(
                        stringResource(R.string.overlay_supplement),
                        false,
                        accent,
                        fullWidth = true,
                        onClick = { more = false; onSupplement() },
                    )
                    StagePillButton(
                        stringResource(R.string.action_stop),
                        false,
                        colors.error,
                        fullWidth = true,
                        onClick = { more = false; onStop() },
                    )
                    val diagnostic = when (snapshot.focusObservation) {
                        VirtualDisplayFocusObservation.FOCUSED_APPLICATION_WINDOW -> R.string.overlay_virtual_focus_observed
                        VirtualDisplayFocusObservation.NO_FOCUSED_APPLICATION_WINDOW -> R.string.overlay_virtual_focus_not_observed
                        else -> if (snapshot.flagProfile == VirtualDisplayFlagProfile.CAPTURE_COMPAT)
                            R.string.overlay_virtual_capture_only else R.string.overlay_virtual_focus_unverified
                    }
                    Text(
                        stringResource(diagnostic),
                        color = colors.onSurfaceVariantSummary.copy(alpha = 0.72f),
                        fontSize = 9.5.sp,
                        lineHeight = 12.5.sp,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val action = Modifier.weight(1f).fillMaxHeight()
            StageIconButton(
                icon = if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                label = stringResource(if (paused) R.string.overlay_resume else R.string.overlay_pause),
                accent = accent,
                modifier = action,
                enabled = canPause && !takeoverPending && !snapshot.userControlling,
                showLabel = true,
                onClick = if (paused) onResume else onPause,
            )
            StageIconButton(
                icon = when {
                    snapshot.userControlling -> Icons.Rounded.PlayArrow
                    canRetry -> Icons.Rounded.Refresh
                    else -> Icons.Rounded.TouchApp
                },
                label = stringResource(
                    when {
                        snapshot.userControlling && expandedPreview && onReturnToBackground != null -> R.string.vd_return_to_background
                        snapshot.userControlling -> R.string.vd_resume_auto
                        canRetry -> R.string.vd_retry
                        else -> R.string.overlay_virtual_takeover
                    },
                ),
                accent = accent,
                modifier = action,
                selected = snapshot.userControlling,
                enabled = !takeoverPending && (canRetry || snapshot.lease != null && (snapshot.userControlling || snapshot.canTryInput)),
                showLabel = true,
                onClick = when {
                    snapshot.userControlling && expandedPreview && onReturnToBackground != null -> onReturnToBackground
                    snapshot.userControlling -> onResumeAuto
                    canRetry -> onRetry
                    else -> onTakeOver
                },
            )
            StageIconButton(
                icon = Icons.Rounded.MoreHoriz,
                label = stringResource(if (more) R.string.vd_less else R.string.vd_more),
                accent = accent,
                modifier = action,
                selected = more,
                showLabel = true,
                onClick = { more = !more },
            )
        }
    }
}

@Composable
private fun StageIconButton(
    icon: ImageVector,
    label: String,
    accent: Color,
    modifier: Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    showLabel: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val interaction = remember { MutableInteractionSource() }
    val shape = smoothShape(13.dp)
    val tint = (if (selected) accent else colors.onSurface).let { if (enabled) it else it.copy(alpha = 0.42f) }
    val fill = if (selected) accent.copy(alpha = if (dark) 0.22f else 0.14f)
        else colors.onSurface.copy(alpha = if (dark) 0.085f else 0.055f)
    val borderColor = if (selected) accent.copy(alpha = 0.38f)
        else colors.onSurface.copy(alpha = if (dark) 0.10f else 0.07f)
    Column(
        modifier
            .nexoPressScale(interaction, enabled, pressedScale = 0.94f, label = "vd-action")
            .clip(shape)
            .background(fill)
            .border(0.6.dp, borderColor, shape)
            .clickable(interaction, null, enabled, role = Role.Button, onClick = onClick),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = if (showLabel) null else label, modifier = Modifier.size(16.dp), tint = tint)
        if (showLabel) Text(label, Modifier.padding(horizontal = 2.dp), color = tint, fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun VirtualDisplayPicture(
    snapshot: VirtualDisplaySnapshot,
    preview: VirtualDisplayPreviewSource?,
    target: VirtualDisplayGestureTarget?,
    status: String,
    accent: Color,
    showPet: Boolean,
    petMood: NexoPetMood,
    modifier: Modifier,
    onGesture: (VirtualDisplayGestureTarget, Float, Float, Float, Float, Int?, Boolean) -> Unit,
) {
    var sizePx by remember { mutableStateOf(IntSize.Zero) }
    val scale = if (snapshot.width > 0 && snapshot.height > 0) minOf(
        sizePx.width.toFloat() / snapshot.width, sizePx.height.toFloat() / snapshot.height) else 0f
    val targetHeight = (scale * snapshot.height).toInt()
    DisposableEffect(preview) { onDispose { preview?.requestHeight?.invoke(0) } }
    LaunchedEffect(preview, targetHeight) { preview?.requestHeight?.invoke(targetHeight) }
    val frame = preview?.frames?.collectAsStateWithLifecycle()?.value
    val activeTarget = target.takeIf { frame != null }
    val onLatestGesture by rememberUpdatedState(onGesture)
    val shape = smoothShape(StageCanvasCorner)
    Box(modifier.clip(shape).background(MiuixTheme.colorScheme.surfaceContainerHigh)
        .border(1.dp, if (activeTarget != null) accent.copy(alpha = 0.55f) else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.09f), shape)
        .onSizeChanged { sizePx = it }
        .then(if (activeTarget == null) Modifier else Modifier.pointerInput(activeTarget, sizePx) {
            val target = activeTarget
            val viewport = VirtualDisplayViewport.fit(size.width, size.height, target.width, target.height) ?: return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                val first = viewport.toDisplay(down.position.x, down.position.y) ?: return@awaitEachGesture
                down.consume()
                var last = down.position
                var dragged = false
                var invalid = false
                var endedAt = down.uptimeMillis
                do {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || event.changes.size > 1 || change.isConsumed) invalid = true
                    if (change != null) {
                        last = change.position
                        endedAt = change.uptimeMillis
                        dragged = dragged || (last - down.position).getDistance() > viewConfiguration.touchSlop
                        change.consume()
                    }
                } while (event.changes.any { it.pressed })
                if (invalid) return@awaitEachGesture
                val end = viewport.toDisplay(last.x, last.y, clamp = dragged) ?: return@awaitEachGesture
                val elapsed = endedAt - down.uptimeMillis
                val w = (target.width - 1).coerceAtLeast(1).toFloat()
                val h = (target.height - 1).coerceAtLeast(1).toFloat()
                onLatestGesture(target, first.x / w, first.y / h, end.x / w, end.y / h,
                    if (dragged) elapsed.coerceIn(180, 900).toInt() else null,
                    !dragged && elapsed >= viewConfiguration.longPressTimeoutMillis)
            }
        }), contentAlignment = Alignment.Center) {
        if (frame == null) {
            Column(
                modifier = Modifier.padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showPet) {
                    NexoPetAvatarBadge(
                        mood = petMood,
                        size = 68.dp,
                        contentDescription = status,
                        alwaysAnimateWhenAttached = true,
                        accentOverride = accent,
                    )
                }
                Text(
                    status,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Image(remember(frame) { frame.asImageBitmap() }, contentDescription = snapshot.appName, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            val density = LocalDensity.current
            Box(Modifier.size(with(density) { (snapshot.width * scale).toDp() }, with(density) { (snapshot.height * scale).toDp() })) {
                VirtualTouchEffectOverlay(snapshot.touchEffect, accent)
            }
            if (activeTarget != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(smoothShape(8.dp))
                        .background(accent.copy(alpha = 0.86f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.overlay_virtual_canvas_takeover),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun StagePillButton(
    label: String,
    highlighted: Boolean,
    accent: Color,
    enabled: Boolean = true,
    fullWidth: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val interaction = remember { MutableInteractionSource() }
    val textColor = if (highlighted) {
        accent
    } else {
        colors.onSurface
    }
    Box(
        modifier = Modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            .height(32.dp)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.95f, label = "stage-pill-$label")
            .clip(smoothShape(10.dp))
            .background(
                if (highlighted) accent.copy(alpha = if (dark) 0.20f else 0.12f)
                else colors.onSurface.copy(alpha = if (dark) 0.08f else 0.055f),
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        contentAlignment = if (fullWidth) Alignment.CenterStart else Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (enabled) textColor else textColor.copy(alpha = 0.48f),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/**
 * 画布内生微距触控光效：点击呈现双层阻尼水波纹，滑动呈现流光尾迹。
 */
@Composable
private fun VirtualTouchEffectOverlay(
    effect: VirtualTouchEffect?,
    accent: Color,
) {
    if (effect == null) return
    val progress = remember(effect.sequence) { Animatable(0f) }
    LaunchedEffect(effect.sequence) {
        val duration = when (effect) {
            is VirtualTouchEffect.Tap -> if (effect.longPress) 540 else 380
            is VirtualTouchEffect.Swipe -> effect.durationMs.coerceIn(240, 900)
        }
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = duration,
                easing = if (effect is VirtualTouchEffect.Tap) FastOutSlowInEasing else LinearEasing,
            ),
        )
    }

    val p = progress.value
    if (p >= 0.99f) return

    Canvas(modifier = Modifier.fillMaxSize()) {
        when (effect) {
            is VirtualTouchEffect.Tap -> {
                val cx = effect.normalizedX * size.width
                val cy = effect.normalizedY * size.height
                val center = Offset(cx, cy)
                val maxRadius = (if (effect.longPress) 20.dp else 15.dp).toPx()
                val minRadius = 3.5.dp.toPx()
                val radius = lerp(minRadius, maxRadius, p)
                val fade = (1f - p).coerceIn(0f, 1f)

                drawCircle(
                    color = accent.copy(alpha = 0.18f * fade),
                    radius = radius,
                    center = center,
                )
                drawCircle(
                    color = accent.copy(alpha = 0.88f * fade),
                    radius = radius,
                    center = center,
                    style = Stroke(width = 1.6.dp.toPx()),
                )
                drawCircle(
                    color = accent.copy(alpha = 0.92f * (1f - p * 0.7f)),
                    radius = 2.8.dp.toPx(),
                    center = center,
                )
            }

            is VirtualTouchEffect.Swipe -> {
                val sx = effect.startX * size.width
                val sy = effect.startY * size.height
                val ex = effect.endX * size.width
                val ey = effect.endY * size.height
                val curX = lerp(sx, ex, p)
                val curY = lerp(sy, ey, p)
                val fade = if (p < 0.75f) 1f else (1f - (p - 0.75f) / 0.25f).coerceIn(0f, 1f)

                drawLine(
                    color = accent.copy(alpha = 0.55f * fade),
                    start = Offset(sx, sy),
                    end = Offset(curX, curY),
                    strokeWidth = 2.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawCircle(
                    color = accent.copy(alpha = 0.9f * fade),
                    radius = 4.2.dp.toPx(),
                    center = Offset(curX, curY),
                )
                drawCircle(
                    color = accent.copy(alpha = 0.36f * fade),
                    radius = 8.5.dp.toPx(),
                    center = Offset(curX, curY),
                    style = Stroke(width = 1.2.dp.toPx()),
                )
            }
        }
    }
}

/**
 * 破壁移交全屏放大过渡层（Seamless Materialize Overlay）。
 *
 * 当虚拟屏画面移交物理主屏时，画面从居中画廊视窗比例以弹簧曲线平滑放大贴合至物理全屏，
 * 圆角同步过渡到手机真实屏幕圆角，消除切屏闪烁与割裂感。
 */
@Composable
internal fun VirtualDisplayMaterializeOverlay(
    snapshot: VirtualDisplaySnapshot,
    corners: ScreenCornerRadii,
) {
    val frame = snapshot.frame ?: return
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { started = true }

    val expandProgress by animateFloatAsState(
        targetValue = if (started) 1f else 0f,
        animationSpec = spring(
            dampingRatio = 0.88f,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "vd_materialize_expand",
    )
    val density = LocalDensity.current
    val screenCornerDp = with(density) { corners.radius.toDp() }
    val boundedProgress = materializeProgress(expandProgress)
    val currentCorner = lerp(StageCanvasCorner, screenCornerDp, boundedProgress)
    val scale = lerp(0.68f, 1f, boundedProgress)
    val fadeAlpha = if (boundedProgress < 0.82f) {
        1f
    } else {
        (1f - (boundedProgress - 0.82f) / 0.18f).coerceIn(0f, 1f)
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = remember(frame) { frame.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    alpha = fadeAlpha
                }
                .clip(RoundedCornerShape(currentCorner)),
        )
    }
}

internal fun materializeProgress(progress: Float): Float = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f

private fun virtualDisplayPetMood(
    snapshot: VirtualDisplaySnapshot,
    paused: Boolean,
): NexoPetMood = when {
    snapshot.needsIntervention -> NexoPetMood.APPROVAL
    snapshot.lifecycle == VirtualDisplayLifecycle.FAILED || snapshot.failureReason == "LAUNCH_REJECTED" -> NexoPetMood.ERROR
    paused || snapshot.surfacePaused -> NexoPetMood.SLEEPING
    snapshot.lifecycle == VirtualDisplayLifecycle.STARTING || !snapshot.hasPicture -> NexoPetMood.THINKING
    else -> NexoPetMood.WORKING
}

private val StageCanvasCorner = 13.dp
internal val MicroLensCapsuleWidth = 278.dp
internal val DefaultCapsuleWidth = 262.dp
