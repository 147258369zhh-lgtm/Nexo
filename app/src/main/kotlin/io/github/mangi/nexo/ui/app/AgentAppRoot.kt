package io.github.mangi.nexo.ui.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomEntity
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.zhh_lgtm.nexo.ui.foundation.NexoMotionHost
import io.github.mangi.nexo.ui.components.NexoGlassWindowHost
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.model.roleplayChatUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.LocalSubpageBackRegistry
import io.github.mangi.nexo.ui.navigation.SubpageBackRegistry
import io.github.mangi.nexo.ui.navigation.subpageSwipeBack
import io.github.mangi.nexo.ui.screens.control.LocalRunInputDock
import io.github.mangi.nexo.ui.screens.control.NexoAppControlConfirmationHost
import io.github.mangi.nexo.ui.screens.control.RunInputDockState
import io.github.mangi.nexo.ui.screens.control.RunUserInputHost
import io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator
import kotlinx.coroutines.flow.flowOf
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection

private val AgentNavDisplayEffects = NavDisplayEffects(
    enableCornerClip = false,
    dimAmount = 0f,
)

/**
 * Agent App 根组件：持有本地导航栈，并把 Screen actions 交给 [AgentAppState]。
 */
@Composable
internal fun AgentAppRoot(
    appViewModel: AgentAppViewModel,
    assistantConversationKey: String? = null,
    requestedConversationId: String? = null,
    onRequestedConversationOpened: () -> Unit = {},
    requestedArchivedConversation: ArchivedConversationRequest? = null,
    onArchivedConversationOpened: () -> Unit = {},
    requestedScheduledTaskId: String? = null,
    onScheduledTaskOpened: () -> Unit = {},
    sharedContent: IncomingShareRequest? = null,
    onSharedContentAccepted: () -> Unit = {},
    openSpeechSettings: Boolean = false,
    openTerminal: Boolean = false,
    openProactiveAssistant: Boolean = false,
    onProactiveAssistantOpened: () -> Unit = {},
    onTerminalOpened: () -> Unit = {},
    onSpeechSettingsOpened: () -> Unit = {},
    onAssistantConversationOpened: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val uiScope = rememberCoroutineScope()
    val backStack = rememberNavBackStack<AppRoute>(AppRoute.Home)

    AgentRootStartupEffects(
        appContext = appContext,
        backStack = backStack,
        openSpeechSettings = openSpeechSettings,
        onSpeechSettingsOpened = onSpeechSettingsOpened,
        openTerminal = openTerminal,
        openProactiveAssistant = openProactiveAssistant,
        onProactiveAssistantOpened = onProactiveAssistantOpened,
        onTerminalOpened = onTerminalOpened,
    )

    val agentState = appViewModel.state
    if (agentState == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (appViewModel.startupFailed) {
                TextButton(text = "会话加载失败，点击重试", onClick = appViewModel::loadConversations)
            } else {
                Text("正在加载会话…")
            }
        }
        return
    }

    val controller = rememberAgentRootController(
        backStack = backStack,
        agentState = agentState,
        uiScope = uiScope,
    )
    val activeMeetingRoomFlow = remember(controller.activeMeetingRoomId, appContext) {
        controller.activeMeetingRoomId?.let { roomId ->
            MeetingRepository.room(appContext, roomId)
        } ?: flowOf<MeetingRoomEntity?>(null)
    }
    val activeMeetingRoom = androidx.compose.runtime.key(controller.activeMeetingRoomId) {
        activeMeetingRoomFlow.collectAsStateWithLifecycle(initialValue = null)
    }
    val selectedChatId = remember(agentState) {
        derivedStateOf(structuralEqualityPolicy()) { agentState.conversationPaneState.selectedConversationId }
    }
    val chatStreaming by remember(agentState) {
        derivedStateOf(structuralEqualityPolicy()) { agentState.homeState.isStreaming }
    }
    val chatCharacter = remember(agentState) {
        derivedStateOf(structuralEqualityPolicy()) { agentState.homeState.roleplayChatUi() }
    }

    val skills = appViewModel.skills
    val memory = appViewModel.memory
    val permissionHealth = appViewModel.permissionHealth
    val characterStore = viewModel<CharacterLibraryViewModel>().store
    val communityCatalogStore = viewModel<CommunityCatalogViewModel>().store
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val permissionActionState = rememberPermissionItemActionState(permissionHealth)
    val exportLaunchers = rememberAgentRootExportLaunchers(controller, agentState, uiScope)

    AgentRootLifecycleEffects(
        controller = controller,
        agentState = agentState,
        activeMeetingRoom = activeMeetingRoom.value,
        chatStreaming = chatStreaming,
        assistantConversationKey = assistantConversationKey,
        requestedConversationId = requestedConversationId,
        onRequestedConversationOpened = onRequestedConversationOpened,
        requestedArchivedConversation = requestedArchivedConversation,
        onArchivedConversationOpened = onArchivedConversationOpened,
        requestedScheduledTaskId = requestedScheduledTaskId,
        onScheduledTaskOpened = onScheduledTaskOpened,
        sharedContent = sharedContent,
        onSharedContentAccepted = onSharedContentAccepted,
        onAssistantConversationOpened = onAssistantConversationOpened,
    )

    val swipeBackDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
        NavSwipeDirection.RightToLeft
    } else {
        NavSwipeDirection.LeftToRight
    }
    val subpageBackRegistry = remember { SubpageBackRegistry() }
    val swipeDismissSettingEnabled = LocalAppearanceSettings.current.swipeDismissEnabled
    val hasActiveSubpageBack by remember(subpageBackRegistry, backStack) {
        derivedStateOf { backStack.size > 1 && subpageBackRegistry.hasActiveHandler() }
    }
    val swipeDismiss = swipeBackDirection.takeIf {
        swipeDismissSettingEnabled && !hasActiveSubpageBack
    }
    val onSubpageSwipeCommit = remember(subpageBackRegistry) {
        { subpageBackRegistry.dispatchTopBack(); Unit }
    }
    val onNavBack = remember(subpageBackRegistry, controller) {
        {
            if (!subpageBackRegistry.dispatchTopBack()) {
                controller.popRoute()
            }
        }
    }
    val pushRoute = remember(controller) { { route: AppRoute -> controller.pushRoute(route) } }

    NexoMotionHost {
        NexoGlassWindowHost {
            val decisionDock = remember { RunInputDockState() }
            val inputFields = rememberSaveableStateHolder()
            CompositionLocalProvider(
                LocalRunInputDock provides decisionDock,
                LocalPlugin2Navigator provides pushRoute,
                LocalSubpageBackRegistry provides subpageBackRegistry,
            ) {
                key(controller.navigationResetKey) {
                    NavDisplay(
                        backStack = backStack,
                        modifier = Modifier.subpageSwipeBack(
                            enabled = swipeDismissSettingEnabled && hasActiveSubpageBack,
                            direction = swipeBackDirection,
                            onCommit = onSubpageSwipeCommit,
                        ),
                        onBack = onNavBack,
                        transition = SettingsNavTransition,
                        effects = AgentNavDisplayEffects,
                    ) {
                        registerHomeDestination(
                            controller = controller,
                            agentState = agentState,
                            activeMeetingRoom = activeMeetingRoom,
                            selectedChatId = selectedChatId,
                            chatCharacter = chatCharacter,
                            exportLaunchers = exportLaunchers,
                            requestExecutionNotifications = requestExecutionNotifications,
                            uiScope = uiScope,
                        )
                        registerCoreDestinations(
                            context = context,
                            appViewModel = appViewModel,
                            controller = controller,
                            agentState = agentState,
                            skills = skills,
                            memory = memory,
                            characterStore = characterStore,
                            activeMeetingRoom = activeMeetingRoom,
                            chatCharacter = chatCharacter,
                            exportLaunchers = exportLaunchers,
                            requestExecutionNotifications = requestExecutionNotifications,
                            uiScope = uiScope,
                            swipeDismiss = swipeDismiss,
                            transition = SettingsNavTransition,
                        )
                        registerSettingsDestinations(
                            context = context,
                            swipeDismiss = swipeDismiss,
                            transition = SettingsNavTransition,
                            pushRoute = pushRoute,
                            popRoute = controller::popRoute,
                            onOpenArchivedConversation = controller::selectConversation,
                            onOpenArchivedMeeting = controller::openArchivedMeeting,
                        )
                        registerFeatureAndProviderDestinations(
                            context = context,
                            controller = controller,
                            permissionHealth = permissionHealth,
                            permissionActionState = permissionActionState,
                            communityCatalogStore = communityCatalogStore,
                            uiScope = uiScope,
                            swipeDismiss = swipeDismiss,
                            transition = SettingsNavTransition,
                        )
                    }
                }

                AgentRootDialogsAndSheets(
                    controller = controller,
                    agentState = agentState,
                    characterStore = characterStore,
                    uiScope = uiScope,
                )
                NexoAppControlConfirmationHost(
                    isHome = backStack.lastOrNull() == AppRoute.Home && controller.activeMeetingRoomId == null,
                    selectedChatId = selectedChatId.value,
                )
                AgentRootRunInputHost(
                    backStack = backStack,
                    selectedChatId = selectedChatId.value,
                    activeMeetingRoomId = controller.activeMeetingRoomId,
                    agentState = agentState,
                    fields = inputFields,
                )
            }
        }
    }
}

@Composable
private fun AgentRootRunInputHost(
    backStack: List<*>,
    selectedChatId: String?,
    activeMeetingRoomId: String?,
    agentState: AgentAppState,
    fields: androidx.compose.runtime.saveable.SaveableStateHolder,
) {
    val isHome by remember(backStack) {
        derivedStateOf { backStack.lastOrNull() == AppRoute.Home }
    }
    RunUserInputHost(
        onRecoveredAnswer = { request, answer -> agentState.resumeRecoveredRunInput(request, answer) },
        conversationId = selectedChatId.takeIf { isHome },
        meetingRoomId = activeMeetingRoomId.takeIf { isHome },
        fields = fields,
    )
}
