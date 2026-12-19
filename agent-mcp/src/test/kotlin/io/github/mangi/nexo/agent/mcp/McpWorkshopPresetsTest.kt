package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class McpWorkshopPresetsTest {
    @Test
    fun allowlistContainsOnlyPlainRemoteEndpointsAndNeverAutoEnablesThem() {
        val presets = McpWorkshopPresets.all
        assertTrue(presets.map { it.id }.containsAll(setOf(
            "slack", "tencent_meeting", "wps365", "aihot", "bocha", "metaso", "baidu_aisearch",
            "zhipu_search", "zhipu_reader", "github", "zhipu_zread", "tencent_lbs", "juhe",
        )))
        assertEquals(1, presets.count { it.auth == McpPresetAuth.PUBLIC })
        assertEquals(presets.size, presets.map { it.serverId }.toSet().size)
        assertEquals(presets.size, presets.map { it.endpoint.toHttpUrl() }.toSet().size)
        for (preset in presets) {
            val draft = preset.draft()
            assertEquals("nexo-mcp-${preset.id}", draft.id)
            val url = draft.url.toHttpUrl()
            assertTrue(url.isHttps)
            assertEquals("", url.username)
            assertEquals("", url.password)
            assertNull(url.query)
            assertNull(url.fragment)
            assertEquals(McpTransportType.HTTP, draft.transportType)
            assertEquals(preset.auth.setting, draft.authorizationType)
            assertFalse(draft.enabled)
            assertTrue(draft.tools.isEmpty())
            assertTrue(draft.enabledToolNames.isEmpty())
            assertTrue(draft.stdioCommand.isEmpty() && draft.stdioArguments.isEmpty())
            assertTrue(draft.launchCommand.isEmpty() && draft.workingDirectory.isEmpty())
        }
    }

    @Test
    fun matchingExistingEndpointsAvoidsDuplicatesButDoesNotMatchLocalLaunchers() {
        val preset = McpWorkshopPresets.all.first { it.id == "slack" }
        val imported = McpServerSetting(id = "imported", name = "My Slack", url = "https://MCP.SLACK.COM:443/mcp")
        val saved = preset.draft()
        assertSame(imported, preset.installedIn(listOf(imported)))
        assertSame(saved, preset.installedIn(listOf(imported, saved)))
        assertNull(preset.installedIn(listOf(imported.copy(launchCommand = "local-launch"))))
        assertNull(preset.installedIn(listOf(imported.copy(transportType = McpTransportType.STDIO))))
        assertNull(preset.installedIn(listOf(saved.copy(url = "https://example.invalid/mcp"))))

        val stored = saved.copy(id = "eta-mcp-slack", name = "My existing Slack", enabled = true)
        assertSame(stored, preset.installedIn(listOf(imported, stored)))
        assertSame(stored, preset.installedIn(listOf(saved, stored)))
        assertSame(saved, preset.installedIn(listOf(stored.copy(url = "https://example.invalid/mcp"), saved)))
        assertEquals("slack", McpPresetServerIds.catalogId(stored.id))
        assertEquals("slack", McpPresetServerIds.catalogId(saved.id))
        assertNull(McpPresetServerIds.catalogId(imported.id))
    }

    @Test
    fun searchFindsServiceCategoryAndAuthenticationMethod() {
        assertEquals(listOf("github"), McpWorkshopPresets.search("  gItHuB  ").map { it.id })
        assertTrue(McpWorkshopPresets.search("办公").all { it.group == McpPresetGroup.OFFICE })
        assertEquals(setOf("aihot"), McpWorkshopPresets.search("无需凭证").map { it.id }.toSet())
        assertTrue(McpWorkshopPresets.search("no such service").isEmpty())
    }

    @Test
    fun catalogModelRejectsUnsafeUrlForms() {
        val seed = McpWorkshopPresets.all.first()
        for (url in listOf(
            "http://example.invalid/mcp",
            "https://user:secret@example.invalid/mcp",
            "https://example.invalid/mcp?key=secret",
            "https://example.invalid/mcp#fragment",
        )) {
            assertThrows(IllegalArgumentException::class.java) { seed.copy(endpoint = url) }
        }
    }
}

