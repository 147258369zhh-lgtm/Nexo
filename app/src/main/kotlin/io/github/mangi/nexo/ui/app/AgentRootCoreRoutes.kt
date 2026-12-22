package io.github.mangi.nexo.ui.app

import android.content.Context
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import io.github.mangi.nexo.fork.meeting.MeetingRoomEntity
import io.github.mangi.nexo.ui.AboutRouteScreen
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.components.RoleplayChatUi
import io.github.mangi.nexo.ui.components.SubjectArtifactPreview
import io.github.mangi.nexo.ui.model.AgentMemoryAction
import io.github.mangi.nexo.ui.model.AgentSkillsAction
import io.github.mangi.nexo.ui.model.AgentToolsAction
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.screens.backup.DataBackupScreen
import io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity
import io.github.mangi.nexo.ui.screens.capability.CapabilityCenterScreen
import io.github.mangi.nexo.ui.screens.characters.CharacterDetailScreen
import io.github.mangi.nexo.ui.screens.characters.CharacterEditorScreen
import io.github.mangi.nexo.ui.screens.characters.CharacterLibraryScreen
import io.github.mangi.nexo.ui.screens.characters.CharacterMemoryScreen
import io.github.mangi.nexo.ui.screens.characters.CharacterPersonaScreen
import io.github.mangi.nexo.ui.screens.control.SettingsHistoryDialog
import io.github.mangi.nexo.ui.screens.conversations.ConversationBranchesScreen
import io.github.mangi.nexo.ui.screens.conversations.ConversationInsightsScreen
import io.github.mangi.nexo.ui.screens.meeting.MeetingRoomScreen
import io.github.mangi.nexo.ui.screens.meeting.MeetingRoomsScreen
import io.github.mangi.nexo.ui.screens.memory.AgentMemoryScreen
import io.github.mangi.nexo.ui.screens.plugin2.Plugin2CenterScreen
import io.github.mangi.nexo.ui.screens.plugin2.Plugin2PageHost
import io.github.mangi.nexo.ui.screens.plugin2.Plugin2PreferencesScreen
import io.github.mangi.nexo.ui.screens.skills.AgentSkillsScreen
import io.github.mangi.nexo.ui.screens.tasks.AgentTaskCenterScreen
import io.github.mangi.nexo.ui.screens.tasks.AutomationConversationDraft
import io.github.mangi.nexo.ui.screens.terminal.TerminalEntryScreen
import io.github.mangi.nexo.ui.screens.tools.AgentToolsScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.nav.core.NavEntryBuilder
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransition

internal fun NavEntryBuilder.registerCoreDestinations(
    context: Context,
    appViewModel: AgentAppViewModel,
    controller: AgentRootController,
    agentState: AgentAppState,
    skills: AgentSkillsStore,
    memory: AgentMemoryStore,
    characterStore: CharacterLibraryStore,
    activeMeetingRoom: State<MeetingRoomEntity?>,
    chatCharacter: State<RoleplayChatUi?>,
    exportLaunchers: AgentRootExportLaunchers,
    requestExecutionNotifications: () -> Unit,
    uiScope: CoroutineScope,
    swipeDismiss: NavSwipeDirection?,
    transition: NavTransition,
) {
    nexoPageEntry<AppRoute.ProjectWorkbench>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        ProjectWorkbenchDestination(route, agentState.modelPickerState.selectedModel?.id, controller::popRoute)
    }
    nexoPageEntry<AppRoute.Browser> { route ->
        // 保留已保存路由的恢复入口；新打开操作直接进入原生浏览器窗口。
        LaunchedEffect(route) {
            context.startActivity(AgentBrowserActivity.createIntent(context, route.sessionKey))
            controller.backStack.remove(route)
            if (controller.backStack.isEmpty()) controller.backStack.add(AppRoute.Home)
        }
    }
    nexoPageEntry<AppRoute.Terminal>(swipeDismiss = swipeDismiss) {
        LaunchedEffect(Unit) { requestExecutionNotifications() }
        AgentRootRoutedShell(
            route = AppRoute.Terminal,
            controller = controller,
            agentState = agentState,
            activeMeetingRoom = activeMeetingRoom.value?.takeIf { it.id == controller.activeMeetingRoomId },
            chatCharacter = chatCharacter.value,
            exportLaunchers = exportLaunchers,
            uiScope = uiScope,
        ) {
            TerminalEntryScreen(
                terminalStore = appViewModel.terminalStore,
                consoleStore = appViewModel.consoleStore,
                onOpenEnvironment = { controller.pushRoute(AppRoute.LinuxEnvironment) },
                isVisible = controller.backStack.lastOrNull() == AppRoute.Terminal,
            )
        }
    }
    nexoPageEntry<AppRoute.Tools>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            val toolsState = remember(context, LocalConfiguration.current) {
                buildToolsState(context)
            }
            AgentToolsScreen(
                state = toolsState,
                onAction = { action ->
                    when (action) {
                        AgentToolsAction.NavigateBack -> controller.popRoute()
                        AgentToolsAction.OpenBrowser -> controller.openConversationBrowser()
                        AgentToolsAction.OpenWebToolsSettings -> controller.pushRoute(AppRoute.WebToolsSettings)
                        AgentToolsAction.OpenEnhancements -> controller.pushRoute(AppRoute.SystemEnhance)
                        AgentToolsAction.OpenPermissions -> controller.pushRoute(AppRoute.Permissions)
                    }
                },
            )
        }
    }
    nexoPageEntry<AppRoute.SettingsHistory>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme { SettingsHistoryDialog(onDismiss = controller::popRoute) }
    }
    nexoPageEntry<AppRoute.TaskCenter>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            val requestedTask = controller.taskToOpen
            AgentTaskCenterScreen(
                onBack = controller::closeTaskCenter,
                initialTaskId = requestedTask,
                initialDraft = controller.automationConversationDraft,
            )
        }
    }
    nexoPageEntry<AppRoute.Skills>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            LaunchedEffect(Unit) {
                skills.refreshSkills()
            }
            AgentSkillsScreen(
                state = skills.skillsState,
                onAction = { action ->
                    when (action) {
                        AgentSkillsAction.NavigateBack -> controller.popRoute()
                        AgentSkillsAction.Refresh -> skills.refreshSkills()
                        is AgentSkillsAction.ImportZip -> skills.importSkillZip(action.uri)
                        AgentSkillsAction.ConfirmZipReplacement -> skills.confirmSkillZipReplacement()
                        AgentSkillsAction.CancelZipReplacement -> skills.cancelSkillZipReplacement()
                        AgentSkillsAction.DismissNotice -> skills.dismissSkillNotice()
                        is AgentSkillsAction.ToggleSkill -> skills.toggleSkill(action.skillId, action.enabled)
                        is AgentSkillsAction.DeleteSkill -> skills.deleteSkill(action.skillId)
                        is AgentSkillsAction.ReinstallBuiltin -> skills.reinstallBuiltin(action.skillId)
                        is AgentSkillsAction.OpenEditor -> skills.openEditor(action.skillId)
                        is AgentSkillsAction.SaveEditor -> skills.saveEditor(
                            action.skillId,
                            action.name,
                            action.body,
                            action.revision,
                        )
                        AgentSkillsAction.CloseEditor -> skills.closeEditor()
                        is AgentSkillsAction.RestoreSkillVersion ->
                            skills.restoreSkillVersion(action.skillId, action.backupId)
                    }
                },
            )
        }
    }
    nexoPageEntry<AppRoute.CapabilityCenter>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            val forgeScope = rememberCoroutineScope()
            CapabilityCenterScreen(
                onBack = controller::popRoute,
                onOpenSkills = { controller.pushRoute(AppRoute.Skills) },
                onOpenMcp = { controller.pushRoute(AppRoute.McpServers) },
                onOpenMcpCatalog = { serverId -> controller.pushRoute(AppRoute.McpCatalog(serverId)) },
                onOpenApiConnectors = { controller.pushRoute(AppRoute.ApiConnectors) },
                onOpenA2A = { controller.pushRoute(AppRoute.A2AAgents) },
                onOpenTools = { controller.pushRoute(AppRoute.Tools) },
                onOpenLinux = { controller.pushRoute(AppRoute.LinuxEnvironment) },
                onOpenPermissions = { controller.pushRoute(AppRoute.Permissions) },
                onOpenLocalModels = { controller.pushRoute(AppRoute.LocalModels) },
                onLaunchForgePrompt = { prompt ->
                    val targetCid = agentState.conversationPaneState.selectedConversationId
                    forgeScope.launch { agentState.insertPluginDraft(targetCid, prompt) }
                    controller.popRoute()
                },
            )
        }
    }
    nexoPageEntry<AppRoute.Plugin2Center>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            val forgeScope = rememberCoroutineScope()
            Plugin2CenterScreen(
                onBack = controller::popRoute,
                onNavigate = { controller.pushRoute(it) },
                onLaunchForgePrompt = { prompt ->
                    val targetCid = agentState.conversationPaneState.selectedConversationId
                    forgeScope.launch { agentState.insertPluginDraft(targetCid, prompt) }
                    controller.popRoute()
                },
            )
        }
    }
    nexoPageEntry<AppRoute.Plugin2Approval>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            val forgeScope = rememberCoroutineScope()
            Plugin2CenterScreen(
                onBack = controller::popRoute,
                onNavigate = { controller.pushRoute(it) },
                initialPluginId = route.pluginId,
                initialApprovalPluginId = route.pluginId,
                onOpenReviewedPage = controller::popRoute,
                onLaunchForgePrompt = { prompt ->
                    val targetCid = agentState.conversationPaneState.selectedConversationId
                    forgeScope.launch { agentState.insertPluginDraft(targetCid, prompt) }
                    controller.popRoute()
                },
            )
        }
    }
    nexoPageEntry<AppRoute.Plugin2Page>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            Plugin2PageHost(
                pluginId = route.pluginId,
                pagePath = route.pagePath,
                title = route.title,
                onBack = controller::popRoute,
                onOpenApproval = { pid -> controller.pushRoute(AppRoute.Plugin2Approval(pid)) },
                approvalReviewActive = (controller.backStack.lastOrNull() as? AppRoute.Plugin2Approval)?.pluginId == route.pluginId,
                onOpenPreferences = { pid -> controller.pushRoute(AppRoute.Plugin2Preferences(pid)) },
                onAgentPrompt = { text, requestId, stillCurrent ->
                    val targetCid = agentState.conversationPaneState.selectedConversationId
                    agentState.insertPluginDraft(targetCid, text, route.pluginId, requestId, stillCurrent)
                },
            )
        }
    }
    nexoPageEntry<AppRoute.Plugin2Preferences>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            Plugin2PreferencesScreen(
                pluginId = route.pluginId,
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.Characters>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            LaunchedEffect(controller.backStack.lastOrNull() == AppRoute.Characters) {
                if (controller.backStack.lastOrNull() == AppRoute.Characters) characterStore.loadLibrary()
            }
            CharacterLibraryScreen(
                store = characterStore,
                onNavigate = { if (controller.navigator.current() == AppRoute.Characters) controller.pushRoute(it) },
                onOpenInstructions = {
                    if (controller.navigator.current() == AppRoute.Characters) {
                        controller.pushRoute(AppRoute.PromptInjection)
                    }
                },
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.CharacterDetail>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        LaunchedEffect(route.characterId, controller.backStack.lastOrNull() == route) {
            if (controller.backStack.lastOrNull() == route) characterStore.loadDetail(route.characterId)
        }
        CharacterDetailScreen(
            id = route.characterId,
            store = characterStore,
            onNavigate = { if (controller.navigator.current() == route) controller.pushRoute(it) },
            onBack = controller::popRoute,
            onContinue = { id ->
                if (controller.navigator.current() == route) {
                    agentState.selectConversation(id)
                    controller.returnHomeWithReset()
                }
            },
        ) { binding, greeting ->
            if (controller.navigator.current() == route) {
                agentState.startCharacterConversation(binding, greeting)
                // 开始新故事直接呈现首页；重置导航呈现态，避免多层退栈扫过角色列表。
                controller.returnHomeWithReset()
            }
        }
    }
    nexoPageEntry<AppRoute.CharacterEditor>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        LaunchedEffect(route.characterId, controller.backStack.lastOrNull() == route) {
            if (controller.backStack.lastOrNull() == route) characterStore.loadEditor(route.characterId)
        }
        CharacterEditorScreen(route.characterId, characterStore, controller::popRoute) { id ->
            if (controller.navigator.current() == route) controller.navigator.replace(AppRoute.CharacterDetail(id))
        }
    }
    nexoPageEntry<AppRoute.CharacterPersona>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            LaunchedEffect(controller.backStack.lastOrNull() == AppRoute.CharacterPersona) {
                if (controller.backStack.lastOrNull() == AppRoute.CharacterPersona) characterStore.loadPersona()
            }
            CharacterPersonaScreen(characterStore) {
                if (controller.navigator.current() == AppRoute.CharacterPersona) controller.popRoute()
            }
        }
    }
    nexoPageEntry<AppRoute.CharacterMemory>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        LaunchedEffect(route.characterId, controller.backStack.lastOrNull() == route) {
            if (controller.backStack.lastOrNull() == route) characterStore.loadMemory(route.characterId)
        }
        CharacterMemoryScreen(route.characterId, characterStore, controller::popRoute)
    }
    nexoPageEntry<AppRoute.MeetingRooms>(swipeDismiss = swipeDismiss) { route ->
        MeetingRoomsScreen(
            onOpenRoom = controller::openMeetingRoomFromList,
            onBack = controller::popRoute,
            openCreateOnStart = route.openCreateOnStart,
        )
    }
    nexoPageEntry<AppRoute.MeetingRoom>(swipeDismiss = swipeDismiss) { route ->
        MeetingRoomScreen(
            roomId = route.roomId,
            onBack = controller::popRoute,
            onOpenSettings = { controller.pushRoute(AppRoute.MeetingSettings) },
            onCreateTaskFromSummary = { handoff ->
                controller.openTaskCenterWithDraft(AutomationConversationDraft.fromMeeting(handoff))
            },
        )
    }
    nexoPageEntry<AppRoute.About>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            AboutRouteScreen(onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.DataBackup>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            DataBackupScreen(
                context = context,
                onBack = controller::popRoute,
                onExport = agentState::exportBackup,
                onImport = agentState::importBackup,
                onImportEta = agentState::importEtaBackup,
            )
        }
    }
    nexoPageEntry<AppRoute.Memory>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            LaunchedEffect(Unit) {
                memory.refreshMemory()
            }
            AgentMemoryScreen(
                state = memory.memoryState,
                onOpenCharacterMemory = { characterId -> controller.pushRoute(AppRoute.CharacterMemory(characterId)) },
                onAction = { action ->
                    when (action) {
                        AgentMemoryAction.NavigateBack -> controller.popRoute()
                        is AgentMemoryAction.ToggleEnabled -> memory.setMemoryEnabled(action.enabled)
                        is AgentMemoryAction.DraftChanged -> memory.updateMemoryDraft(action.content)
                        AgentMemoryAction.Save -> memory.saveMemory()
                        AgentMemoryAction.Clear -> memory.clearMemory()
                        AgentMemoryAction.DismissNotice -> memory.dismissMemoryNotice()
                        is AgentMemoryAction.ScopeSelected -> memory.selectScope(action.scope)
                    }
                },
            )
        }
    }
    nexoPageEntry<AppRoute.ConversationBranches>(swipeDismiss = swipeDismiss) { route ->
        ConversationBranchesScreen(
            conversationId = route.conversationId,
            onBack = controller::popRoute,
            onOpenConversation = { id ->
                controller.activeMeetingRoomId = null
                agentState.selectConversation(id)
                controller.popRoute()
            },
            onDelete = { id -> if (!agentState.isConversationBusy(id)) agentState.deleteConversation(id) },
            isBusy = agentState::isConversationBusy,
            onOpenRun = { controller.pushRoute(AppRoute.AgentMetricDetail(it)) },
        )
    }
    nexoPageEntry<AppRoute.ConversationInsights>(swipeDismiss = swipeDismiss) { route ->
        var insightArtifactPreview by remember(route.conversationId, route.meetingRoomId) {
            mutableStateOf<String?>(null)
        }
        insightArtifactPreview?.let { id ->
            SubjectArtifactPreview(id) { insightArtifactPreview = null }
        }
        ConversationInsightsScreen(
            conversationId = route.conversationId,
            meetingRoomId = route.meetingRoomId,
            onBack = controller::popRoute,
            onRunClick = { controller.pushRoute(AppRoute.AgentMetricDetail(it)) },
            onArtifactClick = { insightArtifactPreview = it },
        )
    }
}
