package io.github.mangi.nexo.ui.navigation

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import io.github.mangi.nexo.agent.browser.BrowserSessionRegistry
import top.yukonga.miuix.kmp.nav.core.NavKey

@Serializable
sealed interface AppRoute : NavKey {
    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Home")
    data object Home : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.AppControlCenter")
    data object SettingsHistory : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Browser")
    data class Browser(val sessionKey: String = BrowserSessionRegistry.MANUAL_SESSION_KEY) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Terminal")
    data object Terminal : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Tools")
    data object Tools : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ToolsAndDevices")
    data object ToolsAndDevices : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.WebToolsSettings")
    data object WebToolsSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CloudToolsSettings")
    data object CloudToolsSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Skills")
    data object Skills : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.PromptInjection")
    data object PromptInjection : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CapabilityCenter")
    data object CapabilityCenter : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ApiConnectors")
    data object ApiConnectors : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ConnectorCenter")
    data object ConnectorCenter : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Subagents")
    data object Subagents : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.TaskCenter")
    data object TaskCenter : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.A2AAgents")
    data object A2AAgents : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SelfLearning")
    data object SelfLearning : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Characters")
    data object Characters : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CharacterDetail")
    data class CharacterDetail(val characterId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CharacterEditor")
    data class CharacterEditor(val characterId: String? = null) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CharacterPersona")
    data object CharacterPersona : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CharacterMemory")
    data class CharacterMemory(val characterId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Permissions")
    data object Permissions : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SystemEnhance")
    data object SystemEnhance : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Settings")
    data object Settings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.DigitalAssistantSettings")
    data object DigitalAssistantSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SearchGestureSettings")
    data object SearchGestureSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.AppearanceSettings")
    data object AppearanceSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.MessageTypography")
    data object MessageTypography : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.LanguageAndGestures")
    data object LanguageAndGestures : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.About")
    data object About : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ConversationArchiveSettings")
    data object ConversationArchiveSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.MeetingRooms")
    data class MeetingRooms(val openCreateOnStart: Boolean = false) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.MeetingRoom")
    data class MeetingRoom(val roomId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.MeetingSettings")
    data object MeetingSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SpeechSettings")
    data object SpeechSettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SpeechRecognition")
    data object SpeechRecognition : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SpeechSynthesis")
    data object SpeechSynthesis : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SpeechOss")
    data object SpeechOss : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.DataBackup")
    data object DataBackup : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Memory")
    data object Memory : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.LinuxEnvironment")
    data object LinuxEnvironment : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.TailscaleNetwork")
    data object TailscaleNetwork : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ProactiveAssistant")
    data object ProactiveAssistant : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.SharedFolders")
    data object SharedFolders : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Workspace")
    data object Workspace : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Projects")
    data object Projects : AppRoute

    @Serializable
    data class ProjectWorkbench(val conversationId: String, val projectId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.LinuxFiles")
    data class LinuxFiles(val distribution: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ModelProviders")
    data object ModelProviders : AppRoute

    @Serializable
    data object MagpieAccounts : AppRoute

    @Serializable
    data class ServiceConnections(val section: String = "网页") : AppRoute

    @Serializable
    data object ExistingImageConnection : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.LocalModels")
    data object LocalModels : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CapabilitySettings")
    data object CapabilitySettings : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CommunityCatalog")
    data object CommunityCatalog : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.CommunityCatalogProvider")
    data class CommunityCatalogProvider(val catalogId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.McpServers")
    data object McpServers : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.AgentMetrics")
    data object AgentMetrics : AppRoute
    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ConversationBranches")
    data class ConversationBranches(val conversationId: String? = null) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ConversationInsights")
    data class ConversationInsights(
        val conversationId: String = "",
        val meetingRoomId: String = "",
    ) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.AgentMetricDetail")
    data class AgentMetricDetail(val recordId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.AgentTokenPricing")
    data object AgentTokenPricing : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.AgentTokenPriceEditor")
    data class AgentTokenPriceEditor(val providerId: String, val modelId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.McpServerDetail")
    data class McpServerDetail(val serverId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.McpCatalog")
    data class McpCatalog(val serverId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ModelProviderDetail")
    data class ModelProviderDetail(val providerId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.ModelProviderNew")
    data class ModelProviderNew(val providerType: NewProviderType) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Plugin2Center")
    data object Plugin2Center : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Plugin2Approval")
    data class Plugin2Approval(val pluginId: String) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Plugin2Page")
    data class Plugin2Page(
        val pluginId: String,
        val pagePath: String,
        val title: String = "",
    ) : AppRoute

    @Serializable
    @SerialName("io.github.mangi.nexo.ui.navigation.AppRoute.Plugin2Preferences")
    data class Plugin2Preferences(val pluginId: String) : AppRoute
}

@Serializable
enum class NewProviderType { OpenAiCompatible, LocalRuntime, Anthropic, Gemini }
