package io.github.mangi.nexo.ui.app

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.ui.ConversationArchiveSettingsScreen
import io.github.mangi.nexo.ui.MeetingSettingsScreen
import io.github.mangi.nexo.ui.ToolsAndDevicesSettingsScreen
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.model.AgentSystemEnhanceAction
import io.github.mangi.nexo.ui.model.PermissionHealthAction
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.NewProviderType
import io.github.mangi.nexo.ui.pages.providers.CommunityCatalogProviderScreen
import io.github.mangi.nexo.ui.pages.providers.CommunityCatalogScreen
import io.github.mangi.nexo.ui.pages.providers.MagpieAccountsScreen
import io.github.mangi.nexo.ui.pages.providers.ModelProviderDetailScreen
import io.github.mangi.nexo.ui.pages.providers.ModelProviderListScreen
import io.github.mangi.nexo.ui.pages.providers.OnlineImageSettingsPage
import io.github.mangi.nexo.ui.pages.providers.ServiceConnectionsScreen
import io.github.mangi.nexo.ui.screens.a2a.A2ASettingsScreen
import io.github.mangi.nexo.ui.screens.capability.ApiConnectorsScreen
import io.github.mangi.nexo.ui.screens.capability.ConnectorCenterScreen
import io.github.mangi.nexo.ui.screens.enhance.SystemEnhanceScreen
import io.github.mangi.nexo.ui.screens.localmodel.LocalModelsScreen
import io.github.mangi.nexo.ui.screens.mcp.McpCatalogScreen
import io.github.mangi.nexo.ui.screens.mcp.McpServerDetailScreen
import io.github.mangi.nexo.ui.screens.mcp.McpServersScreen
import io.github.mangi.nexo.ui.screens.metrics.AgentMetricDetailScreen
import io.github.mangi.nexo.ui.screens.metrics.AgentMetricsScreen
import io.github.mangi.nexo.ui.screens.metrics.AgentTokenPriceEditorScreen
import io.github.mangi.nexo.ui.screens.metrics.AgentTokenPricingScreen
import io.github.mangi.nexo.ui.screens.permissions.PermissionHealthScreen
import io.github.mangi.nexo.ui.screens.prompt.PromptInjectionScreen
import io.github.mangi.nexo.ui.screens.subagent.SubagentSettingsScreen
import io.github.mangi.nexo.ui.screens.terminal.LinuxEnvironmentScreen
import io.github.mangi.nexo.ui.screens.terminal.LinuxFilesScreen
import io.github.mangi.nexo.ui.screens.terminal.SharedFoldersScreen
import io.github.mangi.nexo.ui.screens.tools.CloudToolsSettingsScreen
import io.github.mangi.nexo.ui.screens.tools.WebToolsSettingsScreen
import kotlinx.coroutines.CoroutineScope
import top.yukonga.miuix.kmp.nav.core.NavEntryBuilder
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransition

internal fun NavEntryBuilder.registerFeatureAndProviderDestinations(
    context: Context,
    controller: AgentRootController,
    permissionHealth: PermissionHealthStore,
    permissionActionState: PermissionItemActionState,
    communityCatalogStore: CommunityCatalogStore,
    uiScope: CoroutineScope,
    swipeDismiss: NavSwipeDirection?,
    transition: NavTransition,
) {
    nexoPageEntry<AppRoute.ToolsAndDevices>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            ToolsAndDevicesSettingsScreen(
                onBack = controller::popRoute,
                onNavigate = { controller.pushRoute(it) },
            )
        }
    }
    nexoPageEntry<AppRoute.WebToolsSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            WebToolsSettingsScreen(
                onBack = controller::popRoute,
                onOpenConnections = { controller.pushRoute(AppRoute.ModelProviders) },
            )
        }
    }
    nexoPageEntry<AppRoute.CloudToolsSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            CloudToolsSettingsScreen(
                onBack = controller::popRoute,
                onNavigate = { controller.pushRoute(it) },
            )
        }
    }
    nexoPageEntry<AppRoute.Subagents>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SubagentSettingsScreen(onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.A2AAgents>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            A2ASettingsScreen(
                onBack = controller::popRoute,
                onOpenTailscale = { controller.pushRoute(AppRoute.TailscaleNetwork) },
            )
        }
    }
    nexoPageEntry<AppRoute.TailscaleNetwork>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            io.github.mangi.nexo.ui.screens.network.TailscaleSettingsScreen(
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.ProactiveAssistant>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            io.github.mangi.nexo.ui.screens.tasks.ProactiveAssistantScreen(
                onBack = controller::popRoute,
                onNavigate = { route -> controller.pushRoute(route) },
            )
        }
    }
    nexoPageEntry<AppRoute.SelfLearning>(swipeDismiss = swipeDismiss, transition = transition) {
        LaunchedEffect(controller.backStack.lastOrNull()) {
            if (controller.navigator.current() == AppRoute.SelfLearning) {
                controller.navigator.replace(AppRoute.Memory)
            }
        }
    }
    nexoPageEntry<AppRoute.PromptInjection>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            PromptInjectionScreen(onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.ApiConnectors>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            ApiConnectorsScreen(onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.ConnectorCenter>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            ConnectorCenterScreen(
                onBack = controller::popRoute,
                onOpenA2A = { controller.pushRoute(AppRoute.A2AAgents) },
                onOpenMcp = { controller.pushRoute(AppRoute.McpServers) },
                onOpenRest = { controller.pushRoute(AppRoute.ApiConnectors) },
            )
        }
    }
    nexoPageEntry<AppRoute.Permissions>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            if (controller.backStack.lastOrNull() == AppRoute.Permissions) {
                LifecycleResumeEffect(permissionHealth) {
                    permissionHealth.startObserving()
                    onPauseOrDispose { permissionHealth.stopObserving() }
                }
            }
            PermissionHealthScreen(
                state = permissionHealth.permissionHealthState,
                onAction = { action ->
                    when (action) {
                        PermissionHealthAction.NavigateBack -> controller.popRoute()
                        is PermissionHealthAction.SetRootAccessibilityRecovery ->
                            permissionHealth.setRootAccessibilityRecovery(action.enabled)
                        PermissionHealthAction.RetryRootAccessibilityRecovery ->
                            permissionHealth.retryRootAccessibilityRecovery()
                        is PermissionHealthAction.SetAgentPermissionMode ->
                            permissionHealth.setAgentPermissionMode(action.mode)
                        is PermissionHealthAction.PairWirelessAdb ->
                            permissionHealth.pairWirelessAdb(action.code)
                        is PermissionHealthAction.SetWirelessAdbEnabled ->
                            permissionHealth.setWirelessAdbEnabled(action.enabled)
                        PermissionHealthAction.CheckWirelessAdb -> permissionHealth.checkWirelessAdb()
                        PermissionHealthAction.ForgetWirelessAdb -> permissionHealth.forgetWirelessAdb()
                        PermissionHealthAction.OpenWirelessAdbSettings -> openFirstAvailableSettings(
                            context,
                            listOf(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)),
                        )
                        is PermissionHealthAction.OpenItemAction -> dispatchPermissionItemAction(
                            itemId = action.itemId,
                            context = context,
                            uiScope = uiScope,
                            permissionHealth = permissionHealth,
                            actionState = permissionActionState,
                            pushRoute = { controller.pushRoute(it) },
                        )
                    }
                },
            )
        }
    }
    nexoPageEntry<AppRoute.SystemEnhance>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SystemEnhanceScreen(
                onNavigate = { controller.pushRoute(it) },
                onAction = { action ->
                    when (action) {
                        AgentSystemEnhanceAction.NavigateBack -> controller.popRoute()
                        AgentSystemEnhanceAction.RequestRoot -> { RootAccess.request(context) }
                        AgentSystemEnhanceAction.RefreshRoot -> { RootAccess.refresh(context) }
                    }
                },
            )
        }
    }
    nexoPageEntry<AppRoute.ConversationArchiveSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            ConversationArchiveSettingsScreen(
                onBack = controller::popRoute,
                onOpenConversation = controller::selectConversation,
                onOpenMeeting = controller::openArchivedMeeting,
            )
        }
    }
    nexoPageEntry<AppRoute.MeetingSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            MeetingSettingsScreen(onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.LinuxEnvironment>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            LinuxEnvironmentScreen(
                context = context,
                onNavigate = { route -> controller.pushRoute(route) },
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.SharedFolders>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SharedFoldersScreen(
                context = context,
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.LinuxFiles>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        LinuxFilesScreen(
            context = context,
            distribution = route.distribution,
            onBack = controller::popRoute,
        )
    }
    nexoPageEntry<AppRoute.ServiceConnections>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            ServiceConnectionsScreen(route.section, onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.ExistingImageConnection>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            OnlineImageSettingsPage(onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.MagpieAccounts>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            MagpieAccountsScreen(
                onBack = controller::popRoute,
                onOpenProvider = { controller.pushRoute(AppRoute.ModelProviderDetail(it)) },
            )
        }
    }
    nexoPageEntry<AppRoute.ModelProviders>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            ModelProviderListScreen(
                onNavigate = { route -> controller.pushRoute(route) },
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.LocalModels>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            LocalModelsScreen(
                onBack = controller::popRoute,
                onOpenSpeechSynthesis = { controller.pushRoute(AppRoute.SpeechSynthesis) },
                onOpenLocalService = {
                    controller.pushRoute(AppRoute.ModelProviderNew(NewProviderType.LocalRuntime))
                },
            )
        }
    }
    nexoPageEntry<AppRoute.CommunityCatalog>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            CommunityCatalogScreen(
                store = communityCatalogStore,
                onNavigate = { route -> controller.pushRoute(route) },
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.CommunityCatalogProvider>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            CommunityCatalogProviderScreen(
                catalogId = route.catalogId,
                store = communityCatalogStore,
                onImported = { providerId ->
                    controller.navigator.replace(AppRoute.ModelProviderDetail(providerId))
                },
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.McpServers>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            McpServersScreen(
                onNavigate = { route -> controller.pushRoute(route) },
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.McpServerDetail>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            McpServerDetailScreen(
                serverId = route.serverId,
                onBack = controller::popRoute,
                onOpenCatalog = { controller.pushRoute(AppRoute.McpCatalog(route.serverId)) },
            )
        }
    }
    nexoPageEntry<AppRoute.McpCatalog>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            McpCatalogScreen(serverId = route.serverId, onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.AgentMetrics>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            AgentMetricsScreen(
                onBack = controller::popRoute,
                onOpenRun = { controller.pushRoute(AppRoute.AgentMetricDetail(it)) },
                onOpenPrices = { controller.pushRoute(AppRoute.AgentTokenPricing) },
            )
        }
    }
    nexoPageEntry<AppRoute.AgentTokenPricing>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            AgentTokenPricingScreen(
                onBack = controller::popRoute,
                onEdit = { provider, model ->
                    controller.pushRoute(AppRoute.AgentTokenPriceEditor(provider, model))
                },
            )
        }
    }
    nexoPageEntry<AppRoute.AgentTokenPriceEditor>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            AgentTokenPriceEditorScreen(route.providerId, route.modelId, onBack = controller::popRoute)
        }
    }
    nexoPageEntry<AppRoute.AgentMetricDetail>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            AgentMetricDetailScreen(
                recordId = route.recordId,
                onBack = controller::popRoute,
                onOpenConversation = controller::selectConversation,
                onOpenMeeting = { controller.pushRoute(AppRoute.MeetingRoom(it)) },
                onOpenTasks = { controller.pushRoute(AppRoute.TaskCenter) },
            )
        }
    }
    nexoPageEntry<AppRoute.ModelProviderDetail>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            ModelProviderDetailScreen(
                providerId = route.providerId,
                onBack = controller::popRoute,
            )
        }
    }
    nexoPageEntry<AppRoute.ModelProviderNew>(swipeDismiss = swipeDismiss, transition = transition) { route ->
        NexoSettingsTheme {
            ModelProviderDetailScreen(
                newType = route.providerType,
                onBack = controller::popRoute,
            )
        }
    }
}
