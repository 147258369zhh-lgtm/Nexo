package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.exp
import kotlin.math.min

class ChatReadingPosition(
    val scrollConnection: NestedScrollConnection,
    val retry: () -> Unit,
    val isAtBottomState: State<Boolean>,
    val bottomItemIndex: Int,
) {
    val isAtBottom: Boolean get() = isAtBottomState.value
}

@Composable
fun rememberChatReadingPosition(
    scrollState: LazyListState,
    entryCount: Int,
    indexOfEntry: (String) -> Int,
    messageStartIndex: Int,
    messageCount: Int,
    displayEarlier: Boolean,
    historyLoadState: ConversationHistoryLoadState,
    displayStreaming: Boolean,
    editingMessage: Boolean,
    isTailRendering: Boolean,
    displayAnchored: Boolean,
    displayFollow: Boolean,
    initiallyScrollToBottom: Boolean,
    onBottomAnchorChanged: (Boolean) -> Unit,
    onLoadEarlierMessages: () -> Unit,
    onHistoryViewportChanged: (Boolean) -> Unit,
    pageWhileStreaming: Boolean = false,
): ChatReadingPosition {
    val bottomItemIndex = entryCount + if (displayEarlier) 1 else 0
    val isAtBottomState = remember(scrollState) {
        derivedStateOf { !scrollState.canScrollForward }
    }
    val isListMeasuredState = remember(scrollState) {
        derivedStateOf {
            scrollState.layoutInfo.let { it.totalItemsCount > 0 && it.viewportEndOffset > it.viewportStartOffset }
        }
    }
    val densityScale = LocalDensity.current.density

    // Track drag + post-drag fling inside snapshot state read ONLY by effects (never in composition),
    // so 120Hz scrolling/flinging triggers zero recompositions and programmatic bottom-follow never
    // cancels an active user fling.
    val userDraggingState = remember(scrollState) { mutableStateOf(false) }
    val userFlingActiveState = remember(scrollState) { mutableStateOf(false) }
    LaunchedEffect(scrollState) {
        val activeDrags = mutableListOf<DragInteraction.Start>()
        scrollState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    activeDrags.add(interaction)
                    userDraggingState.value = true
                    userFlingActiveState.value = true
                }
                is DragInteraction.Stop -> {
                    activeDrags.remove(interaction.start)
                    userDraggingState.value = activeDrags.isNotEmpty()
                }
                is DragInteraction.Cancel -> {
                    activeDrags.remove(interaction.start)
                    userDraggingState.value = activeDrags.isNotEmpty()
                }
            }
        }
    }
    LaunchedEffect(scrollState) {
        snapshotFlow { userDraggingState.value || scrollState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { active ->
                if (!active) userFlingActiveState.value = false
            }
    }

    val currentDisplayAnchored by rememberUpdatedState(displayAnchored)
    val currentDisplayStreaming by rememberUpdatedState(displayStreaming)
    val currentIsTailRendering by rememberUpdatedState(isTailRendering)
    val currentDisplayFollow by rememberUpdatedState(displayFollow)
    val currentInitiallyScrollToBottom by rememberUpdatedState(initiallyScrollToBottom)
    val currentBottomItemIndex by rememberUpdatedState(bottomItemIndex)
    val currentOnBottomAnchorChanged by rememberUpdatedState(onBottomAnchorChanged)

    LaunchedEffect(scrollState) {
        var initialPositionRequested = false
        snapshotFlow { currentInitiallyScrollToBottom && isListMeasuredState.value }
            .distinctUntilChanged()
            .collect { ready ->
                if (ready && !initialPositionRequested) {
                    scrollState.requestScrollToItem(currentBottomItemIndex)
                    initialPositionRequested = true
                }
            }
    }

    LaunchedEffect(scrollState) {
        snapshotFlow {
            AnchorCheckInput(
                measured = isListMeasuredState.value,
                userDragging = userDraggingState.value,
                atBottom = isAtBottomState.value,
                anchored = currentDisplayAnchored,
            )
        }
            .distinctUntilChanged()
            .collect { input ->
                if (!input.measured) return@collect
                val next = resolveKeepBottomAnchored(
                    current = input.anchored,
                    isUserDragging = input.userDragging,
                    isAtBottom = input.atBottom,
                )
                if (next != input.anchored) {
                    currentOnBottomAnchorChanged(next)
                }
            }
    }

    val isBottomSettlingState = remember(scrollState) { mutableStateOf(displayStreaming) }

    LaunchedEffect(scrollState) {
        snapshotFlow {
            BottomSettlingInput(
                streaming = currentDisplayStreaming,
                tailRendering = currentIsTailRendering,
                anchored = currentDisplayAnchored,
                userControlling = userDraggingState.value || userFlingActiveState.value,
                follow = currentDisplayFollow,
            )
        }
            .distinctUntilChanged()
            .collectLatest { input ->
                if (!input.anchored || input.userControlling || !input.follow) {
                    isBottomSettlingState.value = false
                } else if (input.streaming || input.tailRendering) {
                    isBottomSettlingState.value = true
                } else if (isBottomSettlingState.value) {
                    // 显现完成后还会切换稳定排版并插入操作行，等其完成测量再收口跟底；
                    // 加上有界超时兜底，防止微小像素误差导致跟底锁死。
                    withFrameNanos { }
                    withFrameNanos { }
                    withTimeoutOrNull(BOTTOM_SETTLE_TIMEOUT_MS) {
                        snapshotFlow { !scrollState.canScrollForward }.first { it }
                    }
                    isBottomSettlingState.value = false
                }
            }
    }

    val historyPaging = rememberChatHistoryPaging(
        scrollState = scrollState,
        indexOfEntry = indexOfEntry,
        messageStartIndex = messageStartIndex,
        messageCount = messageCount,
        hasEarlier = displayEarlier,
        loadState = historyLoadState,
        enabled = (!displayStreaming || pageWhileStreaming) && !editingMessage,
        canReleasePages = { !currentDisplayStreaming && !currentIsTailRendering && !isBottomSettlingState.value },
        keepBottomAnchored = displayAnchored,
        onBottomAnchorChanged = onBottomAnchorChanged,
        onLoadEarlier = onLoadEarlierMessages,
        onViewportChanged = onHistoryViewportChanged,
    )

    fun isBottomFollowActive(): Boolean = currentDisplayFollow && resolveBottomFollowEnabled(
        isStreaming = currentDisplayStreaming,
        keepBottomAnchored = currentDisplayAnchored,
        isUserDragging = userDraggingState.value || userFlingActiveState.value,
        isBottomSettling = isBottomSettlingState.value,
    )

    val bottomFollowDecisions = remember(scrollState) {
        Channel<BottomFollowDecision>(Channel.CONFLATED)
    }

    LaunchedEffect(scrollState) {
        snapshotFlow {
            InitialBottomRequestInput(
                bottomItemIndex = currentBottomItemIndex,
                anchored = currentDisplayAnchored,
                userControlling = userDraggingState.value || userFlingActiveState.value,
                streaming = currentDisplayStreaming,
                follow = currentDisplayFollow,
            )
        }
            .distinctUntilChanged()
            .collect { input ->
                if (input.follow && shouldRequestInitialBottom(
                        isStreaming = input.streaming,
                        keepBottomAnchored = input.anchored,
                        isUserDragging = input.userControlling,
                    )
                ) {
                    scrollState.requestScrollToItem(input.bottomItemIndex)
                }
            }
    }

    // 流式输出及渲染收尾期间发布最新的跟底距离。历史消息中的步骤/思考展开同样会改变
    // 列表高度，但那是用户主动查看内容，不能被误判成尾部文字增长。
    LaunchedEffect(scrollState) {
        snapshotFlow {
            if (!isBottomFollowActive()) {
                BottomFollowLayout(false, 0, null, 0, null)
            } else {
                val layoutInfo = scrollState.layoutInfo
                val sentinel = layoutInfo.visibleItemsInfo.firstOrNull { item ->
                    item.key == ChatBottomSentinelKey
                }
                BottomFollowLayout(
                    enabled = true,
                    bottomItemIndex = currentBottomItemIndex,
                    sentinelBottom = sentinel?.let { it.offset + it.size },
                    // 输入器高度属于滚动内容的 bottom inset，而不是滚动容器高度。
                    // 跟底目标应是 afterContentPadding 之前的正文边界。
                    viewportEnd = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding,
                    lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index,
                )
            }
        }
            .distinctUntilChanged()
            .collect { layout ->
                val decision = resolveBottomFollowDecision(
                    enabled = layout.enabled,
                    bottomItemIndex = layout.bottomItemIndex,
                    sentinelBottom = layout.sentinelBottom,
                    viewportEnd = layout.viewportEnd,
                    lastVisibleIndex = layout.lastVisibleIndex,
                )
                bottomFollowDecisions.trySend(decision)
            }
    }

    // 一个持续存在的帧时钟从当前屏幕位置追向最新目标。新字符继续到达时只更新目标，
    // 不取消并重启动画，因此速度连续；用户开始拖动或惯性滑动后，enabled=false 会立即停止跟随。
    LaunchedEffect(scrollState, bottomFollowDecisions) {
        var remainingDistancePx = 0f
        var requestIndex: Int? = null
        var previousFrameNanos = 0L

        fun accept(decision: BottomFollowDecision) {
            remainingDistancePx = decision.scrollByPx.toFloat()
            requestIndex = decision.requestIndex
        }

        while (currentCoroutineContext().isActive) {
            if (remainingDistancePx <= 0f && requestIndex == null) {
                accept(bottomFollowDecisions.receive())
                previousFrameNanos = 0L
            }
            while (true) {
                val latest = bottomFollowDecisions.tryReceive().getOrNull() ?: break
                accept(latest)
            }

            if (!isBottomFollowActive()) {
                remainingDistancePx = 0f
                requestIndex = null
                continue
            }

            requestIndex?.let { targetIndex ->
                scrollState.requestScrollToItem(targetIndex)
                requestIndex = null
                remainingDistancePx = 0f
                return@let
            }
            if (remainingDistancePx <= 0f) continue

            val frameNanos = withFrameNanos { it }
            val elapsedSeconds = if (previousFrameNanos == 0L) {
                1f / 60f
            } else {
                ((frameNanos - previousFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            }
            previousFrameNanos = frameNanos

            while (true) {
                val latest = bottomFollowDecisions.tryReceive().getOrNull() ?: break
                accept(latest)
            }
            if (!isBottomFollowActive() || requestIndex != null || remainingDistancePx <= 0f) continue

            val step = smoothBottomFollowStep(
                distancePx = remainingDistancePx,
                elapsedSeconds = elapsedSeconds,
                density = densityScale,
            )
            var consumedStep = 0f
            try {
                scrollState.scroll {
                    consumedStep = scrollBy(step)
                }
                remainingDistancePx = if (consumedStep > BOTTOM_FOLLOW_MIN_STEP_PX * 0.5f) {
                    (remainingDistancePx - consumedStep).coerceAtLeast(0f)
                } else {
                    0f
                }
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                remainingDistancePx = 0f
            }
        }
    }

    return remember(historyPaging.scrollConnection, historyPaging.retry, isAtBottomState, bottomItemIndex) {
        ChatReadingPosition(historyPaging.scrollConnection, historyPaging.retry, isAtBottomState, bottomItemIndex)
    }
}

private data class AnchorCheckInput(
    val measured: Boolean,
    val userDragging: Boolean,
    val atBottom: Boolean,
    val anchored: Boolean,
)

private data class BottomSettlingInput(
    val streaming: Boolean,
    val tailRendering: Boolean,
    val anchored: Boolean,
    val userControlling: Boolean,
    val follow: Boolean,
)

private data class InitialBottomRequestInput(
    val bottomItemIndex: Int,
    val anchored: Boolean,
    val userControlling: Boolean,
    val streaming: Boolean,
    val follow: Boolean,
)

private const val BOTTOM_SETTLE_TIMEOUT_MS = 450L

private data class BottomFollowLayout(
    val enabled: Boolean,
    val bottomItemIndex: Int,
    val sentinelBottom: Int?,
    val viewportEnd: Int,
    val lastVisibleIndex: Int?,
)

internal data class BottomFollowDecision(
    val scrollByPx: Int = 0,
    val requestIndex: Int? = null,
)

internal fun resolveBottomFollowDecision(
    enabled: Boolean,
    bottomItemIndex: Int,
    sentinelBottom: Int?,
    viewportEnd: Int,
    lastVisibleIndex: Int?,
): BottomFollowDecision {
    if (!enabled) return BottomFollowDecision()
    val overflow = sentinelBottom?.minus(viewportEnd)
    return when {
        overflow != null && overflow > 0 -> BottomFollowDecision(scrollByPx = overflow)
        sentinelBottom == null &&
            lastVisibleIndex != null &&
            lastVisibleIndex < bottomItemIndex -> BottomFollowDecision(requestIndex = bottomItemIndex)
        else -> BottomFollowDecision()
    }
}

internal fun smoothBottomFollowStep(
    distancePx: Float,
    elapsedSeconds: Float,
    density: Float,
): Float {
    if (distancePx <= 0f || elapsedSeconds <= 0f) return 0f
    if (distancePx <= BOTTOM_FOLLOW_SNAP_DISTANCE_PX) return distancePx

    val frameSeconds = elapsedSeconds.coerceAtMost(BOTTOM_FOLLOW_MAX_FRAME_SECONDS)
    val easedStep = distancePx * (1f - exp(-frameSeconds / BOTTOM_FOLLOW_RESPONSE_SECONDS))
    val speedLimitedStep = BOTTOM_FOLLOW_MAX_SPEED_DP_PER_SECOND * density * frameSeconds
    return min(distancePx, min(easedStep.coerceAtLeast(BOTTOM_FOLLOW_MIN_STEP_PX), speedLimitedStep))
}

private const val BOTTOM_FOLLOW_RESPONSE_SECONDS = 0.085f
private const val BOTTOM_FOLLOW_MAX_FRAME_SECONDS = 0.05f
private const val BOTTOM_FOLLOW_MAX_SPEED_DP_PER_SECOND = 720f
private const val BOTTOM_FOLLOW_MIN_STEP_PX = 0.5f
private const val BOTTOM_FOLLOW_SNAP_DISTANCE_PX = 0.75f

internal fun resolveKeepBottomAnchored(
    current: Boolean,
    isUserDragging: Boolean,
    isAtBottom: Boolean,
): Boolean = when {
    isUserDragging -> isAtBottom
    isAtBottom -> true
    else -> current
}

internal fun resolveBottomFollowEnabled(
    isStreaming: Boolean,
    keepBottomAnchored: Boolean,
    isUserDragging: Boolean,
    isBottomSettling: Boolean = false,
): Boolean = (isStreaming || isBottomSettling) && keepBottomAnchored && !isUserDragging

internal fun shouldRequestInitialBottom(
    isStreaming: Boolean,
    keepBottomAnchored: Boolean,
    isUserDragging: Boolean,
): Boolean = isStreaming && keepBottomAnchored && !isUserDragging
