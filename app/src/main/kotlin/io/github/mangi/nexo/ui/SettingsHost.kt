package io.github.mangi.nexo.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.SettingsNavigationHints
import io.github.zhh_lgtm.nexo.ui.settings.SettingsDestination
import io.github.zhh_lgtm.nexo.ui.settings.SettingsScreen as SettingsHome
import io.github.zhh_lgtm.nexo.ui.settings.SettingsSearchHit

@Composable
internal fun SettingsScreen(
    context: Context,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val appContext = context.applicationContext
    val skills = stringResource(R.string.route_skills)
    val mcp = stringResource(R.string.route_mcp_servers)
    val a2a = stringResource(R.string.route_a2a_agents)
    val tools = stringResource(R.string.route_tools)
    val appearance = stringResource(R.string.appearance_title)
    val typography = stringResource(R.string.message_typography_title)
    val catalog by remember(skills, mcp, a2a, tools, appearance, typography) {
        lazy {
            defaultSettingsSearchEntries(
                skillsTitle = skills,
                mcpTitle = mcp,
                a2aTitle = a2a,
                toolsTitle = tools,
                appearanceTitle = appearance,
                typographyTitle = typography,
            )
        }
    }

    SettingsHome(
        slots = SettingsHostSlots,
        searchLabel = stringResource(R.string.settings_find_label),
        emptyLabel = stringResource(R.string.settings_find_empty),
        search = { query ->
            filterSettingsSearchEntries(catalog, query).map { entry ->
                SettingsSearchHit(catalog.indexOf(entry), entry.title, entry.group) {
                    when (val target = entry.target) {
                        is SettingsSearchTarget.Route -> {
                            target.permissionsTab?.let(SettingsNavigationHints::requestPermissionsTab)
                            target.appearanceTab?.let(SettingsNavigationHints::requestAppearanceTab)
                            onNavigate(target.route)
                        }
                        SettingsSearchTarget.PendingApprovalInbox -> PendingApprovalInboxService.openSheet()
                    }
                }
            }
        },
        summary = { settingsSummary(appContext, it) },
        onNavigate = {
            if (it == SettingsDestination.Permissions) {
                SettingsNavigationHints.requestPermissionsTab(SettingsNavigationHints.PERMISSIONS_TAB_SYSTEM)
            }
            onNavigate(it.appRoute())
        },
        onInbox = { PendingApprovalInboxService.openSheet() },
        onBack = onBack,
    )
}

private fun SettingsDestination.appRoute(): AppRoute = when (this) {
    SettingsDestination.ModelProviders -> AppRoute.ModelProviders
    SettingsDestination.LocalModels -> AppRoute.LocalModels
    SettingsDestination.CapabilitySettings -> AppRoute.CapabilitySettings
    SettingsDestination.Memory -> AppRoute.Memory
    SettingsDestination.Characters -> AppRoute.Characters
    SettingsDestination.PromptInjection -> AppRoute.PromptInjection
    SettingsDestination.Subagents -> AppRoute.Subagents
    SettingsDestination.CapabilityCenter -> AppRoute.CapabilityCenter
    SettingsDestination.ProactiveAssistant -> AppRoute.ProactiveAssistant
    SettingsDestination.TaskCenter -> AppRoute.TaskCenter
    SettingsDestination.AgentMetrics -> AppRoute.AgentMetrics
    SettingsDestination.Permissions -> AppRoute.Permissions
    SettingsDestination.LinuxEnvironment -> AppRoute.LinuxEnvironment
    SettingsDestination.TailscaleNetwork -> AppRoute.TailscaleNetwork
    SettingsDestination.SystemEnhance -> AppRoute.SystemEnhance
    SettingsDestination.AppearanceSettings -> AppRoute.AppearanceSettings
    SettingsDestination.Workspace -> AppRoute.Workspace
    SettingsDestination.DataBackup -> AppRoute.DataBackup
    SettingsDestination.About -> AppRoute.About
}
