package io.github.mangi.nexo.ui.app

import android.content.Context
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.ui.AppearanceSettingsScreen
import io.github.mangi.nexo.ui.SettingsScreen
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.model.AgentSystemEnhanceAction
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.pages.providers.CapabilitySettingsScreen
import io.github.mangi.nexo.ui.screens.enhance.SystemEnhanceScreen
import io.github.mangi.nexo.ui.voice.SpeechOssScreen
import io.github.mangi.nexo.ui.voice.SpeechRecognitionScreen
import io.github.mangi.nexo.ui.voice.SpeechSynthesisScreen
import top.yukonga.miuix.kmp.nav.core.NavEntryBuilder
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransition

/** Static settings destinations. The shell retains navigation and back-stack ownership. */
internal fun NavEntryBuilder.registerSettingsDestinations(
    context: Context,
    swipeDismiss: NavSwipeDirection?,
    transition: NavTransition,
    pushRoute: (AppRoute) -> Unit,
    popRoute: () -> Unit,
    onOpenArchivedConversation: (String) -> Unit,
    onOpenArchivedMeeting: (String) -> Unit,
) {
    nexoPageEntry<AppRoute.Workspace>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            io.github.mangi.nexo.ui.screens.terminal.FilesAndArchiveScreen(popRoute, onOpenArchivedConversation, onOpenArchivedMeeting)
        }
    }
    nexoPageEntry<AppRoute.Projects>(swipeDismiss = swipeDismiss, transition = transition) {
        // Old saved navigation routes now open the same folder, never a separate workspace owner.
        NexoSettingsTheme {
            io.github.mangi.nexo.ui.screens.terminal.FilesAndArchiveScreen(popRoute, onOpenArchivedConversation, onOpenArchivedMeeting)
        }
    }
    nexoPageEntry<AppRoute.Settings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SettingsScreen(context = context, onNavigate = pushRoute, onBack = popRoute)
        }
    }
    nexoPageEntry<AppRoute.DigitalAssistantSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SystemEnhanceScreen(
                initialTab = 2,
                onNavigate = pushRoute,
                onAction = { action ->
                    when (action) {
                        AgentSystemEnhanceAction.NavigateBack -> popRoute()
                        AgentSystemEnhanceAction.RequestRoot -> { RootAccess.request(context) }
                        AgentSystemEnhanceAction.RefreshRoot -> { RootAccess.refresh(context) }
                    }
                },
            )
        }
    }
    nexoPageEntry<AppRoute.SearchGestureSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            io.github.mangi.nexo.ui.SearchGestureSettingsScreen(
                onBack = popRoute, onNavigate = { pushRoute(it) },
            )
        }
    }
    nexoPageEntry<AppRoute.CapabilitySettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            CapabilitySettingsScreen(onBack = popRoute, onNavigate = pushRoute, initialTab = 0)
        }
    }
    nexoPageEntry<AppRoute.SpeechSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            CapabilitySettingsScreen(onBack = popRoute, onNavigate = pushRoute, initialTab = 0)
        }
    }
    nexoPageEntry<AppRoute.SpeechRecognition>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SpeechRecognitionScreen(
                onBack = popRoute,
                onOpenOss = { pushRoute(AppRoute.SpeechOss) },
                onOpenLocalModels = { pushRoute(AppRoute.LocalModels) },
            )
        }
    }
    nexoPageEntry<AppRoute.SpeechSynthesis>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SpeechSynthesisScreen(
                onBack = popRoute,
                onOpenLocalModels = { pushRoute(AppRoute.LocalModels) },
            )
        }
    }
    nexoPageEntry<AppRoute.SpeechOss>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            SpeechOssScreen(onBack = popRoute, onOpenConnections = { pushRoute(AppRoute.ServiceConnections("OSS")) })
        }
    }
    nexoPageEntry<AppRoute.AppearanceSettings>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            AppearanceSettingsScreen(onBack = popRoute,
                onOpenMessageTypography = { pushRoute(AppRoute.MessageTypography) })
        }
    }
    nexoPageEntry<AppRoute.MessageTypography>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            io.github.mangi.nexo.ui.MessageTypographyScreen(onBack = popRoute)
        }
    }
    nexoPageEntry<AppRoute.LanguageAndGestures>(swipeDismiss = swipeDismiss, transition = transition) {
        NexoSettingsTheme {
            io.github.mangi.nexo.ui.LanguageAndGesturesScreen(onBack = popRoute, onNavigate = pushRoute)
        }
    }
}
