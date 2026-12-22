package io.github.mangi.nexo.ui.components

import androidx.compose.animation.core.spring
import io.github.zhh_lgtm.nexo.ui.foundation.ReportNexoMotionBlock
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private enum class InsightsPaneAnchor { Closed, Open }

/** Full-width siblings share one displacement; gesture frames only invalidate placement. */
@Composable
internal fun ConversationInsightsPaneScaffold(
    subjectKey: String,
    enabled: Boolean,
    topDeadZoneFraction: Float = HomeSwipeGesturePolicy.LOWER_ZONE_START_FRACTION,
    openRequest: Int = 0,
    paneContent: @Composable (onBack: () -> Unit) -> Unit,
    content: @Composable (paneActive: Boolean) -> Unit,
) {
        BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
            val density = LocalDensity.current
            val widthPx = with(density) { maxWidth.toPx() }
            val velocityThresholdPx = with(density) { 280.dp.toPx() }
            val maxOpenDistancePx = with(density) { 108.dp.toPx() }
            val maxCloseDistancePx = with(density) { 96.dp.toPx() }
            val exclusionBandWidthPx = with(density) { 36.dp.toPx() }
            val exclusionMaxHeightPx = with(density) { 196.dp.toPx() }
            val anchors = remember(widthPx) {
                DraggableAnchors {
                    InsightsPaneAnchor.Closed at 0f
                    InsightsPaneAnchor.Open at -widthPx
                }
            }
            val dragState = remember(subjectKey) {
                AnchoredDraggableState(initialValue = InsightsPaneAnchor.Closed, anchors = anchors)
            }
            val animation = remember {
                spring<Float>(dampingRatio = 1f, stiffness = 146f, visibilityThreshold = 0.5f)
            }
            var paneActive by remember(subjectKey) { mutableStateOf(false) }
            ReportNexoMotionBlock(paneActive)
            var settleJob by remember(subjectKey) { mutableStateOf<Job?>(null) }
            val currentEnabled by rememberUpdatedState(enabled)
            val currentWidthPx by rememberUpdatedState(widthPx)
            val currentTopDeadZone by rememberUpdatedState(topDeadZoneFraction)
            val scope = rememberCoroutineScope()
            val focusManager = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
            val currentLifecycleState by rememberUpdatedState(lifecycleState)
            val navigationState = rememberNavigationEventState(NavigationEventInfo.None)
            val dismiss: () -> Unit = {
                settleJob?.cancel()
                settleJob = scope.launch {
                    dragState.animateTo(InsightsPaneAnchor.Closed, animation)
                    paneActive = false
                }
            }
            DisposableEffect(subjectKey) {
                onDispose { settleJob?.cancel() }
            }
            SideEffect { dragState.updateAnchors(anchors) }
            LaunchedEffect(openRequest) {
                if (openRequest > 0 && enabled) {
                    paneActive = true
                    settleJob?.cancel()
                    settleJob = scope.launch { dragState.animateTo(InsightsPaneAnchor.Open, animation) }
                }
            }
            LaunchedEffect(enabled) {
                if (!enabled && paneActive) dismiss()
            }
            NavigationBackHandler(
                state = navigationState,
                isBackEnabled = enabled && paneActive && lifecycleState == Lifecycle.State.RESUMED,
                onBackCompleted = dismiss,
            )
            Layout(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (enabled && !paneActive && lifecycleState == Lifecycle.State.RESUMED) {
                            Modifier.systemGestureExclusion { coordinates ->
                                val w = coordinates.size.width.toFloat()
                                val h = coordinates.size.height.toFloat()
                                val bandH = min(exclusionMaxHeightPx, h * 0.45f)
                                val top = (h * 0.42f).coerceIn(0f, (h - bandH).coerceAtLeast(0f))
                                Rect(
                                    left = (w - exclusionBandWidthPx).coerceAtLeast(0f),
                                    top = top,
                                    right = w,
                                    bottom = (top + bandH).coerceAtMost(h),
                                )
                            }
                        } else {
                            Modifier
                        },
                    )
                    .pointerInput(subjectKey) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (!currentEnabled || currentLifecycleState != Lifecycle.State.RESUMED) return@awaitEachGesture
                        val startedOpen = paneActive
                        val activeWidthPx = currentWidthPx
                        if (activeWidthPx <= 0f) return@awaitEachGesture
                        val topLimit = size.height * currentTopDeadZone.coerceIn(0f, 0.5f)
                        if (!startedOpen && (
                            down.position.x < size.width * HomeSwipeGesturePolicy.RIGHT_EDGE_START_FRACTION ||
                                down.position.y < topLimit
                            )) return@awaitEachGesture
                        // Outer right bezel strip prioritizes drawer reveal over vertical list slop so
                        // right-thumb swipes are not stolen by LazyColumn, while the inner right band
                        // yields to child horizontal scrollers (code blocks, tables) in Main pass.
                        val useInitialPriority = !startedOpen &&
                            down.position.x >= size.width * HomeSwipeGesturePolicy.RIGHT_BEZEL_PRIORITY_START_FRACTION
                        val inspectPass = if (useInitialPriority) PointerEventPass.Initial else PointerEventPass.Main
                        val velocity = VelocityTracker()
                        velocity.addPosition(down.uptimeMillis, down.position)
                        val slop = viewConfiguration.touchSlop
                        var acquired = false
                        var released = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent(
                                    pass = if (acquired) PointerEventPass.Initial else inspectPass,
                                )
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!acquired && !useInitialPriority && change.isConsumed) break
                                velocity.addPosition(change.uptimeMillis, change.position)
                                if (!change.pressed) {
                                    released = true
                                    break
                                }
                                if (!acquired) {
                                    val totalDx = change.position.x - down.position.x
                                    val totalDy = change.position.y - down.position.y
                                    val absDx = abs(totalDx)
                                    val absDy = abs(totalDy)
                                    // Yield to clearly vertical scrolling while tolerating natural right-thumb arcs.
                                    if (absDy > slop * 1.35f && absDy > absDx * 1.15f) {
                                        return@awaitEachGesture
                                    }
                                    val horizontalSlop = if (useInitialPriority) slop * 0.85f else slop
                                    val angleRatio = if (useInitialPriority) 1.05f else 1.15f
                                    if (absDx > horizontalSlop && absDx > absDy * angleRatio) {
                                        val offset = dragState.offset
                                        val canReveal = totalDx < 0f && offset > -activeWidthPx + 0.5f
                                        val canClose = startedOpen && totalDx > 0f && offset < -0.5f
                                        if (canReveal || canClose) {
                                            settleJob?.cancel()
                                            paneActive = true
                                            focusManager.clearFocus()
                                            keyboard?.hide()
                                            dragState.dispatchRawDelta(totalDx)
                                            change.consume()
                                            acquired = true
                                        } else {
                                            return@awaitEachGesture
                                        }
                                    }
                                } else {
                                    val delta = change.positionChange().x
                                    if (delta != 0f) {
                                        dragState.dispatchRawDelta(delta)
                                        change.consume()
                                    }
                                }
                            }
                        } finally {
                            if (acquired) {
                                val velocityX = velocity.calculateVelocity().x
                                val openDistancePx = min(activeWidthPx * 0.28f, maxOpenDistancePx)
                                val closeDistancePx = min(activeWidthPx * 0.25f, maxCloseDistancePx)
                                val revealedPx = -dragState.offset
                                val shouldOpen = if (!currentEnabled) false else if (!released) startedOpen else when {
                                    velocityX <= -velocityThresholdPx -> true
                                    velocityX >= velocityThresholdPx -> false
                                    startedOpen -> revealedPx >= activeWidthPx - closeDistancePx
                                    else -> revealedPx >= openDistancePx
                                }
                                settleJob = scope.launch {
                                    dragState.animateTo(
                                        if (shouldOpen) InsightsPaneAnchor.Open else InsightsPaneAnchor.Closed,
                                        animation,
                                    )
                                    if (!shouldOpen) paneActive = false
                                }
                            }
                        }
                    }
                },
                content = {
                    Box(
                        Modifier.fillMaxSize()
                            .focusProperties { onEnter = { if (paneActive) cancelFocusChange() } }
                            .then(if (paneActive) Modifier.clearAndSetSemantics {} else Modifier),
                    ) { content(paneActive) }
                    Box(Modifier.fillMaxSize()) {
                        // No hidden metrics/file query, and canceled gestures release the page.
                        if (paneActive) paneContent(dismiss)
                    }
                },
            ) { measurables, constraints ->
                val childConstraints = Constraints.fixed(constraints.maxWidth, constraints.maxHeight)
                val page = measurables[0].measure(childConstraints)
                val panel = measurables[1].measure(childConstraints)
                layout(constraints.maxWidth, constraints.maxHeight) {
                    val offset = dragState.offset.takeIf { it.isFinite() }
                        ?.coerceIn(-widthPx, 0f)?.roundToInt() ?: 0
                    page.placeWithLayer(offset, 0)
                    panel.placeWithLayer(offset + page.width, 0)
                }
            }
        }
}
