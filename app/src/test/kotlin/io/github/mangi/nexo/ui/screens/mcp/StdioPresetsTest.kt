package io.github.mangi.nexo.ui.screens.mcp

import io.github.mangi.nexo.agent.mcp.ConnectorAuth
import io.github.mangi.nexo.agent.mcp.ConnectorCatalog
import io.github.mangi.nexo.agent.mcp.McpPresetServerIds
import io.github.mangi.nexo.agent.mcp.StdioPresets
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.data.model.McpExecutionTarget
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class StdioPresetsTest {
    private val assets = File("src/main/assets").takeIf(File::isDirectory) ?: File("app/src/main/assets")

    @Test fun catalogEntriesHaveAnIconAndAConfigurationRoute() {
        val entries = ConnectorCatalog.parse(File(assets, ConnectorCatalog.assetPath).readText())
        val local = StdioPresets.parse(File(assets, StdioPresets.assetPath).readText())
        assertEquals(185, entries.size)
        assertEquals(entries.size, entries.map { it.id }.distinct().size)
        assertTrue(entries.all { it.mark.isNotBlank() && it.tint.startsWith("#") })
        assertEquals(local.keys, entries.filter { it.auth == ConnectorAuth.COMMAND }.map { it.id }.toSet())
        assertEquals(MailDirectory.providers.map { it.id }.toSet(), entries.filter { it.auth == ConnectorAuth.EMAIL }.map { it.id }.toSet())
        assertEquals(setOf("pan115", "pan123"), entries.filter { it.auth == ConnectorAuth.CLOUD_DRIVE }.map { it.id }.toSet())
        assertTrue(entries.filter { it.toRemotePreset() != null }.all { !it.toRemotePreset()!!.draft().enabled })
        assertEquals(setOf("lexiang", "custom"), entries.filter { !it.isNonMcp && it.id !in local && it.toRemotePreset() == null }
            .map { it.id }.toSet())
        for (row in entries.filter { it.id in local }) {
            val recipe = local.getValue(row.id)
            val draft = recipe.draft(row, McpExecutionTarget.DEBIAN, "fixture-project")
            assertEquals("nexo-mcp-${row.id}", draft.id)
            val stored = draft.copy(id = "eta-mcp-${row.id}", enabled = true)
            assertSame(stored, McpPresetServerIds.installedStdio(listOf(draft, stored), row.id))
            assertSame(draft, McpPresetServerIds.installedStdio(listOf(draft), row.id))
            assertNull(McpPresetServerIds.installedStdio(listOf(stored.copy(transportType = "http")), row.id))
            if (row.id == "playwright") assertEquals("nexo-playwright-mcp", draft.stdioCommand)
            else {
                assertFalse("${row.id} must not hardcode --offline by default", draft.stdioArguments.contains("--offline"))
                assertFalse("${row.id} must not hardcode --no by default", draft.stdioArguments.contains("--no"))
                if (recipe.runner == "npx") assertEquals(listOf("-y", "--"), draft.stdioArguments.take(2))
                val offlineDraft = recipe.draft(row, McpExecutionTarget.DEBIAN, "fixture-project", offlineOnly = true)
                assertTrue("${row.id} offline toggle must re-add --offline", offlineDraft.stdioArguments.contains("--offline"))
            }
            assertFalse(draft.enabled)
            assertEquals("proot", draft.linuxBackend)
            val chrootDraft = recipe.draft(row, McpExecutionTarget.DEBIAN, "fixture-project", linuxBackend = "chroot")
            assertEquals("chroot", chrootDraft.linuxBackend)
            assertTrue(draft.launchCommand.isEmpty() && draft.url.isEmpty())
        }
        val mongoEntry = entries.single { it.id == "mongodb" }
        val mongoRecipe = local.getValue("mongodb")
        assertTrue(mongoRecipe.needsConnectionString)
        val customUri = "mongodb+srv://user:pass@cluster.example.net/mydb"
        val mongoDraft = mongoRecipe.draft(mongoEntry, McpExecutionTarget.DEBIAN, "", linuxBackend = "chroot", connectionString = customUri)
        assertTrue(mongoDraft.stdioArguments.contains(customUri))
        assertFalse(mongoDraft.stdioArguments.contains("mongodb://127.0.0.1:27017"))
        assertThrows(IllegalArgumentException::class.java) {
            mongoRecipe.draft(mongoEntry, McpExecutionTarget.DEBIAN, "", connectionString = "http://not-mongo")
        }
    }
}

