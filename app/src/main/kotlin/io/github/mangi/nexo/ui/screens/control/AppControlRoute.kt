package io.github.mangi.nexo.ui.screens.control

import io.github.mangi.nexo.ui.navigation.AppRoute

internal fun appControlRoute(key: String): AppRoute? = when (key) {
    "home" -> AppRoute.Home
    "models" -> AppRoute.ModelProviders
    "local_models" -> AppRoute.LocalModels
    "memory" -> AppRoute.Memory
    "capabilities" -> AppRoute.CapabilityCenter
    "skills" -> AppRoute.Skills
    "mcp" -> AppRoute.McpServers
    "prompt_injection" -> AppRoute.PromptInjection
    "api_connectors" -> AppRoute.ApiConnectors
    "automations" -> AppRoute.TaskCenter
    "subagents" -> AppRoute.Subagents
    "learning" -> AppRoute.Memory
    "a2a" -> AppRoute.A2AAgents
    "metrics" -> AppRoute.AgentMetrics
    "permissions" -> AppRoute.Permissions
    "speech" -> AppRoute.SpeechSettings
    "speech_recognition" -> AppRoute.SpeechRecognition
    "speech_synthesis" -> AppRoute.SpeechSynthesis
    "system_enhance" -> AppRoute.SystemEnhance
    "characters" -> AppRoute.Characters
    "workspace" -> AppRoute.Workspace
    "projects" -> AppRoute.Workspace
    "shared_folders" -> AppRoute.SharedFolders
    "backup" -> AppRoute.DataBackup
    "terminal" -> AppRoute.Terminal
    "settings_history" -> AppRoute.SettingsHistory
    "settings" -> AppRoute.Settings
    "plugins" -> AppRoute.Plugin2Center
    else -> when {
        key.startsWith("model_provider:") -> key.substringAfter(':').takeIf(String::isNotBlank)
            ?.let(AppRoute::ModelProviderDetail)
        key.startsWith("mcp_server:") -> key.substringAfter(':').takeIf(String::isNotBlank)
            ?.let(AppRoute::McpServerDetail)
        key.startsWith("meeting_room:") -> key.substringAfter(':').takeIf(String::isNotBlank)
            ?.let(AppRoute::MeetingRoom)
        key.startsWith("plugin_detail:") -> key.substringAfter(':').takeIf(String::isNotBlank)
            ?.let(AppRoute::Plugin2Preferences)
        key.startsWith("plugin_app:") -> {
            val payload = key.substringAfter(':')
            val pluginId = payload.substringBefore('|').trim()
            val pagePath = payload.substringAfter('|', "").trim()
            pluginId.takeIf(String::isNotBlank)?.let { AppRoute.Plugin2Page(pluginId = it, pagePath = pagePath, title = "") }
        }
        else -> null
    }
}
