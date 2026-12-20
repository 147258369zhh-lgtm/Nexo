package io.github.mangi.nexo.ui.components

import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.mangi.nexo.ui.model.ConversationFolderUi
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.fork.meeting.MeetingRoomSummaryRow
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val CompactPaneProfileIds = setOf("omni", "aurora")

private object ConversationPaneMetrics {
    val PaneMaxWidth = 340.dp
    val PaneWidthFraction = 0.84f
    const val ChatScrimAlpha = 0.16f
    const val SettleDampingRatio = 1f
    const val SettleStiffness = 146f
    const val SettleVisibilityThresholdPx = 0.5f
    const val SettlePositionThresholdFraction = 0.5f
}

@Composable
internal fun ConversationSidePaneScaffold(
    state: ConversationPaneUiState,
    visible: Boolean,
    backHandlerEnabled: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    onSearchChange: (String) -> Unit,
    onCreateProjectConversation: (String) -> Unit,
    onConversationSelected: (String) -> Unit,
    onConversationTogglePin: (ConversationSummaryUi) -> Unit,
    onConversationRename: (ConversationSummaryUi) -> Unit,
    onConversationExport: (ConversationSummaryUi) -> Unit,
    onConversationDelete: (ConversationSummaryUi) -> Unit,
    onConversationSwipeDelete: (String) -> Unit,
    onConversationArchive: (ConversationSummaryUi) -> Unit,
    onConversationRestore: (ConversationSummaryUi) -> Unit,
    onConversationMoveToFolder: (ConversationSummaryUi) -> Unit,
    onConversationDropToFolder: (conversationId: String, folderId: String) -> Unit = { _, _ -> },
    onPanePlacement: (io.github.mangi.nexo.fork.conversations.ConversationPanePlacement) -> Unit = {},
    onOpenMeetingRoom: (String) -> Unit,
    onMeetingRoomRename: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomTogglePin: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomExport: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomDelete: (MeetingRoomSummaryRow) -> Unit,
    onMeetingRoomArchiveChange: (MeetingRoomSummaryRow, Boolean) -> Unit,
    onCreateFolder: () -> Unit,
    onRenameFolder: (ConversationFolderUi) -> Unit,
    onArchiveViewChange: (Boolean) -> Unit,
    onPaneModeChange: (showMeetings: Boolean, meetingRoomId: String?) -> Unit,
    meetingArchiveViewOpen: Boolean = false,
    onMeetingArchiveViewChange: (Boolean) -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenModelProviders: () -> Unit,
    onOpenTools: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenCharacters: () -> Unit,
    onOpenPermissions: () -> Unit,
    showMeetingsByDefault: Boolean = false,
    activeMeetingRoomId: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val sceneLifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val navigationEventState = rememberNavigationEventState(NavigationEventInfo.None)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val compactPane = io.github.mangi.nexo.ui.app.LocalNexoPresentationProfile.current.id in CompactPaneProfileIds
        val paneWidth = if (compactPane) minOf(maxWidth * 0.9f, 304.dp) else
            minOf(maxWidth * ConversationPaneMetrics.PaneWidthFraction, ConversationPaneMetrics.PaneMaxWidth)
        val paneWidthPx = with(density) { paneWidth.toPx() }
        val anchors = remember(paneWidthPx) {
            DraggableAnchors {
                ConversationPaneAnchor.Closed at 0f
                ConversationPaneAnchor.Open at paneWidthPx
            }
        }
        val paneDragState = remember {
            AnchoredDraggableState(
                initialValue = if (visible) ConversationPaneAnchor.Open else ConversationPaneAnchor.Closed,
                anchors = anchors,
            )
        }
        val settleAnimation = remember {
            spring<Float>(
                dampingRatio = ConversationPaneMetrics.SettleDampingRatio,
                stiffness = ConversationPaneMetrics.SettleStiffness,
                visibilityThreshold = ConversationPaneMetrics.SettleVisibilityThresholdPx,
            )
        }
        val flingBehavior = AnchoredDraggableDefaults.flingBehavior(
            state = paneDragState,
            positionalThreshold = { distance ->
                distance * ConversationPaneMetrics.SettlePositionThresholdFraction
            },
            animationSpec = settleAnimation,
        )
        val currentVisible by rememberUpdatedState(visible)
        val currentOnOpen by rememberUpdatedState(onOpen)
        val currentOnDismiss by rememberUpdatedState(onDismiss)
        val hapticFeedback = LocalHapticFeedback.current
        val currentHapticFeedback by rememberUpdatedState(hapticFeedback)
        val dragInteractions = remember { MutableInteractionSource() }
        val isDragging by dragInteractions.collectIsDraggedAsState()
        LaunchedEffect(dragInteractions) {
            dragInteractions.interactions.collect { interaction ->
                if (interaction is DragInteraction.Stop) {
                    currentHapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                }
            }
        }
        val isRevealed by remember(paneDragState) {
            derivedStateOf {
                val offset = paneDragState.offset
                !offset.isNaN() && offset > 0.5f
            }
        }
        val panelListState = rememberLazyListState()
        var panelComposed by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val closePane: () -> Unit = {
            currentHapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
            focusManager.clearFocus()
            keyboard?.hide()
            if (currentVisible) {
                currentOnDismiss()
            } else {
                scope.launch { paneDragState.animateTo(ConversationPaneAnchor.Closed, settleAnimation) }
            }
        }
        LaunchedEffect(isRevealed) {
            if (isRevealed) {
                focusManager.clearFocus()
                keyboard?.hide()
            }
        }

        SideEffect {
            paneDragState.updateAnchors(anchors)
        }

        LaunchedEffect(visible, paneWidthPx) {
            if (!visible && isRevealed) {
                focusManager.clearFocus()
                keyboard?.hide()
            }
            val target = if (visible) ConversationPaneAnchor.Open else ConversationPaneAnchor.Closed
            if (paneDragState.targetValue != target || paneDragState.settledValue != target) {
                paneDragState.animateTo(target, settleAnimation)
            }
        }

        LaunchedEffect(paneDragState) {
            conversationPaneSettledValues(paneDragState) { isDragging }.collectLatest { settledValue ->
                val settledOpen = settledValue == ConversationPaneAnchor.Open
                if (settledOpen != currentVisible) {
                    if (settledOpen) {
                        currentOnOpen()
                    } else {
                        focusManager.clearFocus()
                        keyboard?.hide()
                        currentOnDismiss()
                    }
                }
            }
        }

        // NavDisplay 的退出条目在转场期间仍会保留组合；仅允许已稳定显示的首页
        // 处理侧栏返回，避免它抢先消费二级页面的第一次返回事件。
        NavigationBackHandler(
            state = navigationEventState,
            isBackEnabled = isRevealed &&
                backHandlerEnabled &&
                sceneLifecycleState == Lifecycle.State.RESUMED,
            onBackCompleted = closePane,
        )

        val glassDrawerEnabled = io.github.mangi.nexo.ui.app.LocalNexoDesignTokens.current.skin.isGlass &&
            rememberGlassRenderPolicy().sampleBackdrop
        val drawerBackdrop = if (glassDrawerEnabled) top.yukonga.miuix.kmp.blur.rememberLayerBackdrop() else null

        Box(
            modifier = Modifier.fillMaxSize()
                .clipToBounds()
                .background(if (glassDrawerEnabled) MiuixTheme.colorScheme.background else conversationPaneContainerColor())
                .pointerInput(backHandlerEnabled, visible, paneWidthPx, sceneLifecycleState) {
                    if (visible || !backHandlerEnabled || sceneLifecycleState != Lifecycle.State.RESUMED) {
                        return@pointerInput
                    }
                    val edgeWidthPx = size.width * HomeSwipeGesturePolicy.LEFT_EDGE_END_FRACTION
                    val openThresholdPx = with(density) { 40.dp.toPx() }
                    val flickVelocityPx = with(density) { 360.dp.toPx() }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.position.x > edgeWidthPx) return@awaitEachGesture
                        // 顶部区域专用于会话/会议室切换，统一列表响应下方侧栏区。
                        if (down.position.y < size.height * HomeSwipeGesturePolicy.LOWER_ZONE_START_FRACTION) return@awaitEachGesture
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)
                        val slop = viewConfiguration.touchSlop
                        var opening = false
                        var cancelled = true
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) break
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                if (!change.pressed) {
                                    cancelled = false
                                    break
                                }
                                if (!opening) {
                                    val totalDx = change.position.x - down.position.x
                                    val totalDy = change.position.y - down.position.y
                                    if (kotlin.math.abs(totalDy) > slop && kotlin.math.abs(totalDy) >= kotlin.math.abs(totalDx)) {
                                        return@awaitEachGesture
                                    }
                                    if (totalDx > slop && totalDx > kotlin.math.abs(totalDy) * 1.4f) {
                                        opening = true
                                        paneDragState.dispatchRawDelta(totalDx)
                                        change.consume()
                                    }
                                } else {
                                    val delta = change.positionChange().x
                                    if (delta != 0f) {
                                        paneDragState.dispatchRawDelta(delta)
                                    }
                                    change.consume()
                                }
                            }
                        } finally {
                            if (opening) {
                                val velocityX = velocityTracker.calculateVelocity().x
                                val shouldOpen = !cancelled && (
                                    velocityX >= flickVelocityPx ||
                                        (velocityX > -flickVelocityPx && paneDragState.offset >= openThresholdPx)
                                    )
                                if (shouldOpen) {
                                    currentHapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    currentOnOpen()
                                } else if (!currentVisible) {
                                    scope.launch {
                                        paneDragState.animateTo(
                                            ConversationPaneAnchor.Closed,
                                            settleAnimation,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                // 关闭时不让整页拖拽抢占首页的中央切换与右侧详情手势；左边缘右滑和菜单
                // 可打开侧栏，打开后仍可在内容区向左拖动关闭。
                .anchoredDraggable(
                    state = paneDragState,
                    reverseDirection = false,
                    orientation = Orientation.Horizontal,
                    enabled = backHandlerEnabled && isRevealed && sceneLifecycleState == Lifecycle.State.RESUMED,
                    flingBehavior = flingBehavior,
                    interactionSource = dragInteractions,
                ),
            contentAlignment = AbsoluteAlignment.TopLeft,
        ) {
            // 两个槽位并排测量和放置，由同一位移推移；不在聊天内容下面叠放侧栏。
            // 侧栏保留组合，避免每次起手重新创建列表和搜索框。
            Layout(
                modifier = Modifier.fillMaxSize(),
                content = {
                    // A closed drawer has no visible pixels. Skip its first composition until it is
                    // opened by tap or drag, then retain its state and list position across closes.
                    if (panelComposed || visible || isRevealed) {
                        SideEffect { panelComposed = true }
                        val drawerDark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
                        Box(modifier = Modifier.width(paneWidth).fillMaxHeight()) {
                            if (glassDrawerEnabled && drawerBackdrop != null) {
                                NexoGlassBackdrop(
                                    modifier = Modifier.matchParentSize(),
                                    backdrop = drawerBackdrop,
                                    cornerRadius = 0.dp,
                                    refract = false,
                                    intensity = 1.06f,
                                    scaleCorner = false,
                                )
                            }
                            CompositionLocalProvider(LocalNexoBackdrop provides drawerBackdrop) {
                                ConversationPanePanel(
                                    state = state,
                                    width = paneWidth,
                                    listState = panelListState,
                                    onSearchChange = onSearchChange,
                                    onCreateProjectConversation = onCreateProjectConversation,
                                    onConversationSelected = onConversationSelected,
                                    onConversationTogglePin = onConversationTogglePin,
                                    onConversationRename = onConversationRename,
                                    onConversationExport = onConversationExport,
                                    onConversationDelete = onConversationDelete,
                                    onConversationSwipeDelete = onConversationSwipeDelete,
                                    onConversationArchive = onConversationArchive,
                                    onConversationRestore = onConversationRestore,
                                    onConversationMoveToFolder = onConversationMoveToFolder,
                                    onConversationDropToFolder = onConversationDropToFolder,
                                    onPanePlacement = onPanePlacement,
                                    onOpenMeetingRoom = onOpenMeetingRoom,
                                    onMeetingRoomRename = onMeetingRoomRename,
                                    onMeetingRoomTogglePin = onMeetingRoomTogglePin,
                                    onMeetingRoomExport = onMeetingRoomExport,
                                    onMeetingRoomDelete = onMeetingRoomDelete,
                                    onMeetingRoomArchiveChange = onMeetingRoomArchiveChange,
                                    onCreateFolder = onCreateFolder,
                                    onRenameFolder = onRenameFolder,
                                    onArchiveViewChange = onArchiveViewChange,
                                    onPaneModeChange = onPaneModeChange,
                                    meetingArchiveViewOpen = meetingArchiveViewOpen,
                                    onMeetingArchiveViewChange = onMeetingArchiveViewChange,
                                    onOpenSettings = onOpenSettings,
                                    onOpenModelProviders = onOpenModelProviders,
                                    onOpenTools = onOpenTools,
                                    onOpenSkills = onOpenSkills,
                                    onOpenCharacters = onOpenCharacters,
                                    onOpenPermissions = onOpenPermissions,
                                    showMeetingsByDefault = showMeetingsByDefault,
                                    activeMeetingRoomId = activeMeetingRoomId,
                                    activityAnimationEnabled = isRevealed,
                                    modifier = Modifier
                                        .focusProperties { onEnter = { if (!isRevealed) cancelFocusChange() } }
                                        .focusGroup()
                                        .then(if (!isRevealed) Modifier.clearAndSetSemantics {} else Modifier),
                                )
                            }
                            if (glassDrawerEnabled && drawerBackdrop != null) {
                                Box(
                                    Modifier
                                        .align(Alignment.CenterEnd)
                                        .width(0.75.dp)
                                        .fillMaxHeight()
                                        .background(if (drawerDark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.72f)),
                                )
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize())
                    }
                    // 主舞台层：玻璃模式下稳定挂载 backdrop 采集（绝不在展开瞬间动态增删 Modifier 导致整屏层重建抖动），
                    // 且保持主内容静止在 (0, 0)，避免背景采样坐标与侧栏实时模糊错位抖动。
                    Box(
                        modifier = Modifier.fillMaxSize()
                            .then(
                                if (glassDrawerEnabled && drawerBackdrop != null) {
                                    Modifier.captureForTopBar(drawerBackdrop)
                                } else Modifier,
                            )
                            .background(MiuixTheme.colorScheme.background),
                    ) {
                        Box(
                            modifier = Modifier
                                .focusProperties {
                                    onEnter = { if (isRevealed) cancelFocusChange() }
                                }
                                .focusGroup()
                                .then(if (isRevealed) Modifier.clearAndSetSemantics {} else Modifier),
                        ) {
                            content()
                        }
                    }
                    // 独立压暗与点按关闭遮罩层：位于主舞台之上、侧栏之下，不污染 backdrop 采集层，
                    // 避免动画每帧更新压暗透明度时触发整屏重录与模糊闪烁。
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val progress = conversationPaneMotion(paneDragState.offset, paneWidthPx).progress
                                alpha = if (progress > 0.001f) ConversationPaneMetrics.ChatScrimAlpha * progress else 0f
                            }
                            .background(Color.Black)
                            .then(
                                if (isRevealed) {
                                    Modifier.clickable(
                                        interactionSource = null,
                                        indication = null,
                                        onClickLabel = stringResource(R.string.action_close),
                                        onClick = closePane,
                                    )
                                } else {
                                    Modifier
                                },
                            ),
                    )
                },
            ) { measurables, constraints ->
                val panel = androidx.core.os.trace("Nexo/measure side pane") {
                    measurables[0].measure(Constraints.fixed(paneWidthPx.roundToInt(), constraints.maxHeight))
                }
                val page = androidx.core.os.trace("Nexo/measure home content") {
                    measurables[1].measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
                }
                val scrim = measurables[2].measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    val motion = conversationPaneMotion(paneDragState.offset, paneWidthPx)
                    val offsetF = motion.foregroundOffset
                    if (glassDrawerEnabled) {
                        // 玻璃皮肤下主舞台纹丝不动，侧栏通过浮点 GPU translationX 顺滑浮掠其上，彻底消除多帧抖动。
                        page.place(0, 0, zIndex = 0f)
                        scrim.place(0, 0, zIndex = 0.5f)
                        panel.placeWithLayer(0, 0, zIndex = 1f) {
                            translationX = offsetF - panel.width
                        }
                    } else {
                        panel.placeWithLayer(0, 0, zIndex = 0f) {
                            translationX = offsetF - panel.width
                        }
                        page.placeWithLayer(0, 0, zIndex = 0.5f) {
                            translationX = offsetF
                        }
                        scrim.placeWithLayer(0, 0, zIndex = 0.75f) {
                            translationX = offsetF
                        }
                    }
                }
            }
        }
    }
}
