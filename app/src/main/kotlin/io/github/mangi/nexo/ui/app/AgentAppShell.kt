package io.github.mangi.nexo.ui.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ShortText
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomSummaryRow
import io.github.mangi.nexo.ui.components.AdaptiveTopAppBar
import io.github.mangi.nexo.ui.components.CharacterAvatar
import io.github.mangi.nexo.ui.components.ChatWallpaperLayer
import io.github.mangi.nexo.ui.components.ConversationSidePaneScaffold
import io.github.mangi.nexo.ui.components.LocalHomeWallpaperHostedInShell
import io.github.mangi.nexo.ui.components.NexoMotion
import io.github.mangi.nexo.ui.components.MiuixBackButton
import io.github.mangi.nexo.ui.components.RoleplayChatUi
import io.github.mangi.nexo.ui.components.TopBarBackdrop
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.hasActiveChatWallpaper
import io.github.mangi.nexo.ui.components.nexoCardSurface
import io.github.mangi.nexo.ui.components.nexoPageAtmosphere
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.components.captureForTopBar
import io.github.mangi.nexo.ui.components.rememberTopBarBackdrop
import io.github.mangi.nexo.ui.components.topBarContainerColor
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.mangi.nexo.ui.model.ConversationFolderUi
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowListPopup as WindowListPopup

/**
 * Agent App 统一壳层。
 *
 * - 负责全局 Scaffold、状态栏/横向安全边距、顶层工具栏。
 * - 首页工具栏只保留历史入口与溢出菜单，保持聊天舞台干净。
 * - 非首页子路由统一提供返回按钮与标题，避免每个页面各自像独立设置页。
 * - Settings 由标准二级页骨架自己提供 TopAppBar，壳层在此路由不重复绘制。
 */
@Composable
internal fun AgentAppShell(
    currentRoute: AppRoute?,
    isCurrentRoute: Boolean,
    conversationPaneState: ConversationPaneUiState?,
    isConversationPaneOpen: Boolean,
    onBack: () -> Unit,
    onOpenConversationPane: () -> Unit,
    onDismissConversationPane: () -> Unit,
    onSearchConversations: (String) -> Unit,
    onConversationPaneModeChange: (showMeetings: Boolean, meetingRoomId: String?) -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenBranches: () -> Unit = {},
    onSelectConversation: (String) -> Unit,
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
    onOpenTools: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenCharacters: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAppControl: () -> Unit,
    onOpenModelProviders: () -> Unit,
    onOpenNotepad: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    homeTitle: String? = null,
    showMeetingsByDefault: Boolean = false,
    activeMeetingRoomId: String? = null,
    meetingArchiveViewOpen: Boolean = false,
    onMeetingArchiveViewChange: (Boolean) -> Unit = {},
    homeCharacter: RoleplayChatUi? = null,
    onOpenCharacter: () -> Unit = {},
    onDetachCharacter: (() -> Unit)? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val appearance = LocalAppearanceSettings.current
    // 首页内容区位于顶栏下方独立裁剪区域，不会滚入顶栏背后；跳过外层整屏二次 LayerBackdrop 录制与重复氛围绘制，消除双倍 FBO 带宽开销
    val isHomeStage = currentRoute is AppRoute.Home
    // 首页与设置页不挂载绑定 scrollBehavior 的 Miuix TopAppBar/SmallTopAppBar，必须禁用并跳过 nestedScroll，
    // 否则未初始化的 heightOffsetLimit (-Float.MAX_VALUE) 会吃掉聊天与会议室向下的全部拖拽位移。
    val attachesTopBarScrollBehavior = !isHomeStage && currentRoute !is AppRoute.Settings
    val scrollBehavior = MiuixScrollBehavior(canScroll = { attachesTopBarScrollBehavior })
    val hasActiveHomeWallpaper = isHomeStage && hasActiveChatWallpaper(appearance)
    val backdrop = rememberTopBarBackdrop(skipCapture = false)
    val topBarColor = topBarContainerColor(backdrop, transparentWallpaperMode = hasActiveHomeWallpaper)
    val pageContent: @Composable () -> Unit = {
        Box(modifier = Modifier.fillMaxSize()) {
            // Capture the full-bleed wallpaper or glass page atmosphere once in `backdrop` on Home
            // so the top bar, chat bubbles, meeting cards and popups all render real GPU Liquid Glass.
            if (isHomeStage) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .captureForTopBar(backdrop)
                        .then(
                            when {
                                hasActiveHomeWallpaper -> Modifier
                                glass || LocalNexoDesignTokens.current.atmosphereIntensity > 0.02f -> Modifier.nexoPageAtmosphere()
                                else -> Modifier.background(MiuixTheme.colorScheme.background)
                            },
                        ),
                ) {
                    if (hasActiveHomeWallpaper) {
                        ChatWallpaperLayer(
                            isConversationEmpty = false,
                            renderClock = false,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                }
            }
            CompositionLocalProvider(
                LocalHomeWallpaperHostedInShell provides hasActiveHomeWallpaper,
                io.github.mangi.nexo.ui.components.LocalNexoBackdrop provides if (isHomeStage) backdrop else io.github.mangi.nexo.ui.components.LocalNexoBackdrop.current,
            ) {
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = if (isHomeStage) Color.Transparent else MiuixTheme.colorScheme.background,
                    contentWindowInsets = WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                    ),
                    topBar = {
                        if (currentRoute !is AppRoute.Settings) {
                            TopBarBackdrop(
                                backdrop = backdrop,
                                transparentWallpaperMode = hasActiveHomeWallpaper,
                            ) {
                                Box {
                                    AgentTopBar(
                                        route = currentRoute,
                                        scrollBehavior = scrollBehavior,
                                        color = topBarColor,
                                        overWallpaper = hasActiveHomeWallpaper,
                                        onBack = onBack,
                                        onOpenConversationPane = onOpenConversationPane,
                                        onOpenTerminal = onOpenTerminal,
                                        onOpenBrowser = onOpenBrowser,
                                        onOpenBranches = onOpenBranches,
                                        homeTitle = homeTitle,
                                        homeCharacter = homeCharacter,
                                        onOpenCharacter = onOpenCharacter,
                                        onDetachCharacter = onDetachCharacter,
                                        onOpenAppControl = onOpenAppControl,
                                        onOpenNotepad = onOpenNotepad,
                                    )
                                    if (currentRoute is AppRoute.Home) {
                                        Box(
                                            modifier = Modifier
                                                .matchParentSize()
                                                .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            HomeModeSwitch(
                                                showMeetings = showMeetingsByDefault,
                                                overWallpaper = hasActiveHomeWallpaper,
                                                onSelect = { onConversationPaneModeChange(it, null) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    },
                ) { padding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (!isHomeStage) Modifier.captureForTopBar(backdrop) else Modifier)
                            .then(
                                when {
                                    isHomeStage -> Modifier
                                    glass || LocalNexoDesignTokens.current.atmosphereIntensity > 0.02f -> Modifier.nexoPageAtmosphere()
                                    else -> Modifier.background(MiuixTheme.colorScheme.background)
                                },
                            )
                            .then(
                                if (attachesTopBarScrollBehavior) {
                                    Modifier.nestedScroll(scrollBehavior.nestedScrollConnection)
                                } else {
                                    Modifier
                                },
                            ),
                    ) {
                        content(padding)
                    }
                }
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (conversationPaneState != null && currentRoute is AppRoute.Home) {
            ConversationSidePaneScaffold(
                state = conversationPaneState,
                visible = isConversationPaneOpen,
                backHandlerEnabled = isCurrentRoute,
                onOpen = onOpenConversationPane,
                onDismiss = onDismissConversationPane,
                onSearchChange = onSearchConversations,
                onConversationSelected = onSelectConversation,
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
                onPaneModeChange = onConversationPaneModeChange,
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
            ) {
                pageContent()
            }
        } else {
            pageContent()
        }
    }
}

@Composable
private fun AgentTopBar(
    route: AppRoute?,
    scrollBehavior: ScrollBehavior,
    color: Color,
    overWallpaper: Boolean = false,
    onBack: () -> Unit,
    onOpenConversationPane: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenBranches: () -> Unit,
    homeTitle: String?,
    homeCharacter: RoleplayChatUi?,
    onOpenCharacter: () -> Unit,
    onDetachCharacter: (() -> Unit)?,
    onOpenAppControl: () -> Unit,
    onOpenNotepad: (() -> Unit)? = null,
) {
    val isHome = route is AppRoute.Home
    val navigationIcon: @Composable () -> Unit = {
        if (isHome) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NexoGlassIconButton(
                    onClick = onOpenConversationPane,
                    modifier = Modifier.wallpaperTopBarPillBacking(overWallpaper),
                    size = 36.dp,
                ) {
                    NexoSculptedIcon(
                        icon = Icons.AutoMirrored.Outlined.ShortText,
                        contentDescription = stringResource(R.string.action_conversation_history),
                        tint = MiuixTheme.colorScheme.onSurface,
                        size = 20.dp,
                    )
                }
                // 角色对话的身份标识放在顶栏左侧，点按进入角色详情；普通对话保持空标题。
                homeCharacter?.let { character ->
                    CharacterTopBarIdentity(
                        character = character,
                        overWallpaper = overWallpaper,
                        onClick = onOpenCharacter,
                    )
                }
            }
        } else {
            MiuixBackButton(onClick = onBack)
        }
    }
    val actions: @Composable RowScope.() -> Unit = {
        if (isHome) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                onOpenNotepad?.let { openNotepad ->
                    NotepadQuickButton(onClick = openNotepad, overWallpaper = overWallpaper)
                }
                TopBarOverflowMenu(
                    overWallpaper = overWallpaper,
                    onDetachCharacter = onDetachCharacter,
                    onOpenTerminal = onOpenTerminal,
                    onOpenBrowser = onOpenBrowser,
                    onOpenBranches = onOpenBranches,
                    onOpenAppControl = onOpenAppControl,
                )
            }
        }
    }

    // 首页聊天舞台采用紧凑 48dp 顶栏让内容更靠上；终端使用紧凑标题，其余二级页使用可折叠大标题。
    val topBarTitle = if (isHome) "" else titleForRoute(route)
    if (isHome) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(color)
                .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
                .height(48.dp)
                .padding(horizontal = 12.dp),
        ) {
            Box(modifier = Modifier.align(Alignment.CenterStart)) {
                navigationIcon()
            }
            Row(
                modifier = Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
    } else if (route is AppRoute.Terminal) {
        SmallTopAppBar(
            title = topBarTitle,
            color = color,
            scrollBehavior = scrollBehavior,
            navigationIcon = navigationIcon,
            actions = actions,
        )
    } else {
        AdaptiveTopAppBar(
            title = topBarTitle,
            color = color,
            scrollBehavior = scrollBehavior,
            navigationIcon = navigationIcon,
            actions = actions,
        )
    }
}

/**
 * 首页主舞台的模式切换固定在顶栏正中，采用 iOS 27 流体滑动玻璃胶囊与弹簧手感，
 * 无论处于经典或清透液晶皮肤都保持统一的 38dp 精致高度。
 */
@Composable
private fun HomeModeSwitch(
    showMeetings: Boolean,
    overWallpaper: Boolean = false,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val themeTokens = LocalNexoThemeTokens.current
    val glass = tokens.skin.isGlass
    val clear = glass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val dark = themeTokens.isDark
    val haptic = LocalHapticFeedback.current
    val trackWidth = 132.dp
    val trackHeight = 34.dp
    val innerPad = 2.5.dp
    val pillWidth = (trackWidth - innerPad * 2) / 2
    val density = LocalDensity.current
    val targetOffset = if (showMeetings) pillWidth else 0.dp
    val targetOffsetPx = with(density) { targetOffset.toPx() }
    val pillWidthPx = with(density) { pillWidth.toPx().coerceAtLeast(1f) }
    val pillOffsetState = animateDpAsState(
        targetValue = targetOffset,
        animationSpec = if (clear) NexoMotion.liquidSpring() else NexoMotion.frostedSpring(),
        label = "home-mode-pill-slide",
    )
    val trackShape = remember { smoothShape(17.dp) }
    val trackFill = when {
        overWallpaper && dark -> Color(0xFF121620).copy(alpha = 0.62f)
        overWallpaper -> Color.White.copy(alpha = 0.70f)
        !glass -> themeTokens.surface.nestedWell
        dark -> Color.White.copy(alpha = if (clear) 0.11f else 0.14f)
        else -> Color(0xFF0F172A).copy(alpha = if (clear) 0.055f else 0.050f)
    }
    val trackBorderColor = when {
        overWallpaper && dark -> Color.White.copy(alpha = 0.22f)
        overWallpaper -> Color(0xFF0F172A).copy(alpha = 0.14f)
        !glass -> themeTokens.border.hairlineColor
        dark -> themeTokens.border.hairlineColor
        else -> themeTokens.border.specularTop.copy(alpha = if (clear) 0.62f else 0.54f)
    }

    // 直接透出顶栏模糊底图，零额外 GPU 模糊 pass 与零暗区错位，并匹配水滴弹性形变动效
    Box(
        modifier = modifier
            .width(trackWidth)
            .height(trackHeight)
            .clip(trackShape)
            .background(trackFill, trackShape)
            .border(
                width = themeTokens.border.hairlineWidth,
                color = trackBorderColor,
                shape = trackShape,
            )
            .padding(innerPad),
    ) {
        // 滑动的高亮玻璃胶囊滑块：仅在 graphicsLayer / offset 阶段读动画值（0 重组合）
        Box(
            modifier = Modifier
                .offset { IntOffset(pillOffsetState.value.roundToPx(), 0) }
                .graphicsLayer {
                    val deltaRatio = (kotlin.math.abs(targetOffsetPx - pillOffsetState.value.toPx()) / pillWidthPx).coerceIn(0f, 1f)
                    scaleX = if (clear) 1f + deltaRatio * 0.07f else 1f + deltaRatio * 0.025f
                    scaleY = if (clear) 1f + deltaRatio * 0.04f else 1f + deltaRatio * 0.015f
                }
                .width(pillWidth)
                .height(trackHeight - innerPad * 2)
                .nexoControlSurface(
                    cornerRadius = themeTokens.radius.innerFor(17.dp, innerPad),
                    elevated = true,
                    selected = false,
                    shadowElevation = if (glass) 1.5.dp else 1.dp,
                ),
        )
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HomeModeSwitchItem(
                label = "会话",
                selected = !showMeetings,
                overWallpaper = overWallpaper,
                onClick = {
                    if (showMeetings) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect(false)
                    }
                },
                modifier = Modifier.weight(1f),
            )
            HomeModeSwitchItem(
                label = "会议室",
                selected = showMeetings,
                overWallpaper = overWallpaper,
                onClick = {
                    if (!showMeetings) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect(true)
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun NotepadQuickButton(
    onClick: () -> Unit,
    overWallpaper: Boolean = false,
    modifier: Modifier = Modifier,
) {
    NexoGlassIconButton(
        onClick = onClick,
        modifier = modifier.wallpaperTopBarPillBacking(overWallpaper),
        size = 36.dp,
    ) {
        NexoSculptedIcon(
            icon = Icons.Rounded.EditNote,
            contentDescription = "打开记事本",
            size = 18.dp,
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun HomeModeSwitchItem(
    label: String,
    selected: Boolean,
    overWallpaper: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val textColor by animateColorAsState(
        targetValue = when {
            selected -> colors.onSurface
            overWallpaper -> colors.onSurface.copy(alpha = 0.80f)
            glass -> colors.onSurface.copy(alpha = 0.72f)
            else -> colors.onSurfaceVariantSummary
        },
        animationSpec = NexoMotion.standard(),
        label = "home-mode-text",
    )
    Box(
        modifier = modifier
            .fillMaxSize()
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.95f, label = "home-mode-$label")
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = textColor,
            maxLines = 1,
        )
    }
}

private val TopBarMenuIconSize = 18.dp

/**
 * 首页顶栏溢出菜单。WindowListPopup 以父布局为锚点，因此与触发按钮包在同一个 Box 中，
 * 弹层从按钮下方右对齐展开。
 */
@Composable
private fun TopBarOverflowMenu(
    overWallpaper: Boolean = false,
    onDetachCharacter: (() -> Unit)? = null,
    onOpenTerminal: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenBranches: () -> Unit,
    onOpenAppControl: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    var menuMounted by remember { mutableStateOf(false) }
    Box {
        NexoGlassIconButton(
            onClick = {
                menuMounted = true
                showMenu = true
            },
            modifier = Modifier.wallpaperTopBarPillBacking(overWallpaper),
            size = 36.dp,
        ) {
            NexoSculptedIcon(
                icon = Icons.Outlined.MoreHoriz,
                contentDescription = stringResource(R.string.action_more),
                tint = MiuixTheme.colorScheme.onSurface,
                size = 20.dp,
            )
        }
        if (showMenu || menuMounted) {
            val scope = rememberCoroutineScope()
            val speechSettings by remember { SpeechSettingsRepository.settingsFlow() }
                .collectAsStateWithLifecycle(initialValue = null)
            val hasSpeechPlayback = speechSettings?.let { it.tts != TtsProvider.NONE } == true
            val autoReadEnabled = speechSettings?.chatAutoSpeak == true
            WindowListPopup(
                show = showMenu,
                alignment = PopupPositionProvider.Align.End,
                enableWindowDim = false,
                onDismissRequest = { showMenu = false },
                onDismissFinished = { menuMounted = false },
            ) {
                val openTerminalText = stringResource(R.string.action_open_terminal)
                val appControlText = "软件管家"
                val openBrowserText = stringResource(R.string.action_open_browser)
                val branchesText = stringResource(R.string.branch_graph_title)
                val autoReadText = stringResource(
                    if (autoReadEnabled) R.string.speech_disable_auto_read else R.string.speech_enable_auto_read,
                )
                val menuItems = remember(
                    openTerminalText,
                    appControlText,
                    openBrowserText,
                    branchesText,
                    autoReadText,
                    hasSpeechPlayback,
                    autoReadEnabled,
                    onDetachCharacter != null,
                ) {
                    listOf(
                        DropdownItem(
                            text = appControlText,
                            icon = { modifier ->
                                Icon(
                                    imageVector = Icons.Rounded.SupportAgent,
                                    contentDescription = null,
                                    modifier = modifier.size(TopBarMenuIconSize),
                                )
                            },
                        ),
                        DropdownItem(
                            text = openTerminalText,
                            icon = { modifier ->
                                Icon(
                                    imageVector = Icons.Rounded.Terminal,
                                    contentDescription = null,
                                    modifier = modifier.size(TopBarMenuIconSize),
                                )
                            },
                        ),
                        DropdownItem(
                            text = openBrowserText,
                            icon = { modifier ->
                                Icon(
                                    imageVector = Icons.Rounded.Language,
                                    contentDescription = null,
                                    modifier = modifier.size(TopBarMenuIconSize),
                                )
                            },
                        ),
                        DropdownItem(
                            text = branchesText,
                            icon = { modifier ->
                                Icon(
                                    imageVector = Icons.Rounded.AccountTree,
                                    contentDescription = null,
                                    modifier = modifier.size(TopBarMenuIconSize),
                                )
                            },
                        ),
                    ) + (if (hasSpeechPlayback) {
                        listOf(
                            DropdownItem(
                                text = autoReadText,
                                icon = { modifier ->
                                    Icon(
                                        imageVector = if (autoReadEnabled) Icons.AutoMirrored.Rounded.VolumeUp
                                        else Icons.AutoMirrored.Rounded.VolumeOff,
                                        contentDescription = null,
                                        modifier = modifier.size(TopBarMenuIconSize),
                                    )
                                },
                            ),
                        )
                    } else emptyList()) + if (onDetachCharacter != null) {
                        listOf(DropdownItem(
                            text = "取消角色，恢复普通助手",
                            icon = { modifier ->
                                Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = modifier.size(TopBarMenuIconSize))
                            },
                        ))
                    } else emptyList()
                }
                ListPopupColumn {
                    menuItems.forEachIndexed { index, item ->
                        DropdownImpl(
                            item = item,
                            optionSize = menuItems.size,
                            isSelected = false,
                            index = index,
                            onSelectedIndexChange = {
                                showMenu = false
                                when {
                                    index == 0 -> onOpenAppControl()
                                    index == 1 -> onOpenTerminal()
                                    index == 2 -> onOpenBrowser()
                                    index == 3 -> onOpenBranches()
                                    onDetachCharacter != null && index == menuItems.lastIndex -> onDetachCharacter()
                                    hasSpeechPlayback && index == 4 -> speechSettings?.let { current ->
                                        scope.launch {
                                            SpeechSettingsRepository.save(current.copy(chatAutoSpeak = !current.chatAutoSpeak))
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
}

@Composable
private fun titleForRoute(route: AppRoute?): String = when (route) {
    is AppRoute.Home, is AppRoute.Browser -> ""
    is AppRoute.AppControlCenter -> "软件管家"
    is AppRoute.Terminal -> stringResource(R.string.route_terminal)
    is AppRoute.Tools -> stringResource(R.string.route_tools)
    is AppRoute.ToolsAndDevices -> "系统与权限"
    is AppRoute.WebToolsSettings -> stringResource(R.string.web_tools_settings_title)
    is AppRoute.CloudToolsSettings -> "云端工具"
    is AppRoute.Skills -> stringResource(R.string.route_skills)
    is AppRoute.PromptInjection -> "指令注入"
    is AppRoute.CapabilityCenter -> "能力中心"
    is AppRoute.Plugin2Center -> "插件工坊"
    is AppRoute.Plugin2Approval -> "应用详情"
    is AppRoute.Plugin2Page -> route.title.ifBlank { "插件界面" }
    is AppRoute.Plugin2Preferences -> "插件设置"
    is AppRoute.ApiConnectors -> "REST API 连接"
    is AppRoute.Subagents -> "Subagent"
    is AppRoute.TaskCenter -> stringResource(R.string.route_task_center)
    is AppRoute.ProactiveAssistant -> "主动助手"
    is AppRoute.TailscaleNetwork -> "Tailscale 组网"
    is AppRoute.A2AAgents -> stringResource(R.string.route_a2a_agents)
    is AppRoute.SelfLearning -> stringResource(R.string.route_self_learning)
    is AppRoute.Characters -> "角色库"
    is AppRoute.CharacterDetail -> "角色详情"
    is AppRoute.CharacterEditor -> "编辑角色"
    is AppRoute.CharacterPersona -> "我的人设"
    is AppRoute.CharacterMemory -> "剧情记忆"
    is AppRoute.ConversationInsights -> "会话详情"
    is AppRoute.ConnectorCenter -> "统一连接中心"
    is AppRoute.Permissions -> stringResource(R.string.route_permissions)
    is AppRoute.SystemEnhance -> stringResource(R.string.route_system_enhancements)
    is AppRoute.Settings -> stringResource(R.string.route_settings)
    is AppRoute.DigitalAssistantSettings -> stringResource(R.string.settings_digital_assistant_title)
    is AppRoute.SearchGestureSettings -> stringResource(R.string.settings_search_gestures_title)
    is AppRoute.SpeechSettings -> stringResource(R.string.speech_settings_title)
    is AppRoute.SpeechRecognition -> stringResource(R.string.speech_recognition_title)
    is AppRoute.SpeechSynthesis -> stringResource(R.string.speech_synthesis_title)
    is AppRoute.SpeechOss -> stringResource(R.string.speech_oss_title)
    is AppRoute.AppearanceSettings -> stringResource(R.string.appearance_title)
    is AppRoute.MessageTypography -> stringResource(R.string.message_typography_title)
    is AppRoute.LanguageAndGestures -> "语言与导航手势"
    is AppRoute.About -> stringResource(R.string.ui_about_bed172)
    is AppRoute.ConversationArchiveSettings -> stringResource(R.string.conversation_archive_settings_title)
    is AppRoute.MeetingRooms -> stringResource(R.string.meeting_rooms_title)
    is AppRoute.MeetingRoom -> stringResource(R.string.meeting_room_title)
    is AppRoute.MeetingSettings -> stringResource(R.string.meeting_settings_title)
    is AppRoute.DataBackup -> stringResource(R.string.data_backup_title)
    is AppRoute.Memory -> stringResource(R.string.route_memory)
    is AppRoute.LinuxEnvironment -> stringResource(R.string.route_linux_environment)
    is AppRoute.Workspace -> stringResource(R.string.capability_workspace)
    is AppRoute.Projects -> stringResource(R.string.capability_workspace)
    is AppRoute.SharedFolders -> stringResource(R.string.route_shared_folders)
    is AppRoute.LinuxFiles -> stringResource(R.string.route_linux_files)
    is AppRoute.ServiceConnections -> "服务账户与凭据"
    is AppRoute.ExistingImageConnection -> "已有图片连接"
    is AppRoute.ModelProviders -> stringResource(R.string.route_model_providers)
    is AppRoute.MagpieAccounts -> stringResource(R.string.magpie_accounts_title)
    is AppRoute.LocalModels -> stringResource(R.string.local_models_title)
    is AppRoute.CapabilitySettings -> "能力配置"
    is AppRoute.CommunityCatalog -> "从 models.dev 添加"
    is AppRoute.CommunityCatalogProvider -> "选择模型"
    is AppRoute.McpServers -> stringResource(R.string.route_mcp_servers)
    is AppRoute.AgentMetrics -> stringResource(R.string.route_agent_metrics)
    is AppRoute.ConversationBranches -> stringResource(R.string.branch_graph_title)
    is AppRoute.AgentMetricDetail -> stringResource(R.string.metrics_detail_title)
    is AppRoute.AgentTokenPricing -> stringResource(R.string.metrics_prices_title)
    is AppRoute.AgentTokenPriceEditor -> stringResource(R.string.metrics_prices_edit)
    is AppRoute.McpServerDetail -> stringResource(R.string.route_mcp_server_detail)
    is AppRoute.McpCatalog -> stringResource(R.string.mcp_catalog_title)
    is AppRoute.ModelProviderDetail -> stringResource(R.string.route_provider_details)
    is AppRoute.ModelProviderNew -> stringResource(R.string.route_new_provider)
    null -> stringResource(R.string.app_name)
}

@Composable
private fun Modifier.wallpaperTopBarPillBacking(
    overWallpaper: Boolean,
    shape: Shape = CircleShape,
): Modifier {
    if (!overWallpaper) return this
    val dark = LocalNexoThemeTokens.current.isDark
    val fill = if (dark) Color(0xFF121620).copy(alpha = 0.56f) else Color.White.copy(alpha = 0.68f)
    val rim = if (dark) Color.White.copy(alpha = 0.20f) else Color(0xFF0F172A).copy(alpha = 0.12f)
    return this
        .clip(shape)
        .background(fill, shape)
        .border(0.6.dp, rim, shape)
}

@Composable
private fun CharacterTopBarIdentity(
    character: RoleplayChatUi,
    overWallpaper: Boolean = false,
    onClick: () -> Unit,
) {
    val chipShape = remember { smoothShape(20.dp) }
    Row(
        modifier = Modifier
            .padding(start = if (overWallpaper) 6.dp else 0.dp)
            .wallpaperTopBarPillBacking(overWallpaper, chipShape)
            .clip(chipShape)
            .clickable(onClick = onClick)
            .padding(start = 4.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CharacterAvatar(
            name = character.characterName,
            avatarPath = character.avatarPath,
            size = 30.dp,
            shape = CircleShape,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = character.characterName,
            style = MiuixTheme.textStyles.body1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 180.dp),
        )
    }
}
