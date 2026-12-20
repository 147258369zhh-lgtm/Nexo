package io.github.mangi.nexo.ui.screens.control

import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.application.api.AppControlNavigation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AppControlRouteTest {
    @Test
    fun everyPublishedControlRouteHasAnAppDestination() {
        for (page in AppControlNavigation.pages) {
            val key = page.route(if (page.parameter == null) null else " demo ")
            assertNotNull("${page.id}: $key", appControlRoute(key))
        }
    }

    @Test
    fun dynamicDestinationsValidateTheIdentifierBeforeNavigation() {
        val page = AppControlNavigation.pages.single { it.id == "navigation.mcp_server" }
        assertEquals(AppRoute.McpServerDetail("server-a"), appControlRoute(page.route(" server-a ")))
        for (id in listOf(null, "  ", "ab\ncd", "a".repeat(257))) {
            assertThrows(IllegalArgumentException::class.java) { page.route(id) }
        }
    }

    @Test
    fun staticRoutesCoverControlAndKnowledgeAreas() {
        assertEquals(AppRoute.SettingsHistory, appControlRoute("settings_history"))
        assertEquals(AppRoute.SharedFolders, appControlRoute("shared_folders"))
        assertEquals(AppRoute.SpeechRecognition, appControlRoute("speech_recognition"))
        assertEquals(AppRoute.SpeechSynthesis, appControlRoute("speech_synthesis"))
        assertEquals(AppRoute.Memory, appControlRoute("learning"))
        assertEquals(AppRoute.ApiConnectors, appControlRoute("api_connectors"))
    }

    @Test
    fun dynamicRoutesPreserveStableIdentifiers() {
        assertEquals(AppRoute.ModelProviderDetail("provider-a"), appControlRoute("model_provider:provider-a"))
        assertEquals(AppRoute.McpServerDetail("server-a"), appControlRoute("mcp_server:server-a"))
        assertEquals(AppRoute.MeetingRoom("room-a"), appControlRoute("meeting_room:room-a"))
        assertNull(appControlRoute("model_provider:"))
        assertNull(appControlRoute("unknown-route"))
    }
}
