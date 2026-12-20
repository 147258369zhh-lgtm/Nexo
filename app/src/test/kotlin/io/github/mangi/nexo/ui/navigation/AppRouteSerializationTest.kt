package io.github.mangi.nexo.ui.navigation

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class AppRouteSerializationTest {
    @Test
    fun browserRouteUsesTheCurrentNamespace() {
        val restored = Json.decodeFromString<AppRoute>(
            """{"type":"io.github.mangi.nexo.ui.navigation.AppRoute.Browser"}""",
        )
        assertEquals(AppRoute.Browser(), restored)
    }

    @Test
    fun oldControlRouteRestoresOnlyTheSettingsHistory() {
        val restored = Json.decodeFromString<AppRoute>(
            """{"type":"io.github.mangi.nexo.ui.navigation.AppRoute.AppControlCenter"}""",
        )
        assertEquals(AppRoute.SettingsHistory, restored)
    }

    @Test
    fun allRoutesRoundTripWithMiuixNavJsonConfiguration() {
        val routes = listOf<AppRoute>(
            AppRoute.Home,
            AppRoute.SettingsHistory,
            AppRoute.ConversationInsights(conversationId = "conversation-a"),
            AppRoute.Browser(),
            AppRoute.Browser("conversation-a"),
            AppRoute.Browser("conversation-b"),
            AppRoute.Terminal,
            AppRoute.Tools,
            AppRoute.ToolsAndDevices,
            AppRoute.WebToolsSettings,
            AppRoute.Skills,
            AppRoute.PromptInjection,
            AppRoute.CapabilityCenter,
            AppRoute.ApiConnectors,
            AppRoute.Subagents,
            AppRoute.Characters,
            AppRoute.CharacterDetail("character"),
            AppRoute.CharacterEditor(),
            AppRoute.CharacterEditor("character"),
            AppRoute.CharacterPersona,
            AppRoute.CharacterMemory("character"),
            AppRoute.Permissions,
            AppRoute.SystemEnhance,
            AppRoute.Settings,
            AppRoute.DigitalAssistantSettings,
            AppRoute.SearchGestureSettings,
            AppRoute.AppearanceSettings,
            AppRoute.MessageTypography,
            AppRoute.LanguageAndGestures,
            AppRoute.About,
            AppRoute.SpeechSettings,
            AppRoute.SpeechRecognition,
            AppRoute.SpeechSynthesis,
            AppRoute.SpeechOss,
            AppRoute.DataBackup,
            AppRoute.Memory,
            AppRoute.LinuxEnvironment,
            AppRoute.SharedFolders,
            AppRoute.Workspace,
            AppRoute.LinuxFiles("debian"),
            AppRoute.ModelProviders,
            AppRoute.LocalModels,
            AppRoute.CommunityCatalog,
            AppRoute.CommunityCatalogProvider("provider"),
            AppRoute.McpServers,
            AppRoute.McpServerDetail("mcp-server"),
            AppRoute.ModelProviderDetail("provider"),
            AppRoute.ModelProviderNew(NewProviderType.OpenAiCompatible),
            AppRoute.ModelProviderNew(NewProviderType.Anthropic),
            AppRoute.ModelProviderNew(NewProviderType.Gemini),
        )
        val json = Json { ignoreUnknownKeys = true }

        val encoded = json.encodeToString(routes)

        assertEquals(routes, json.decodeFromString<List<AppRoute>>(encoded))
    }
}
