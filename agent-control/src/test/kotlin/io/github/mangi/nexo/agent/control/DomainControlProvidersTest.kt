package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.data.datastore.ModelOrderSnapshot
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DomainControlProvidersTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun mcpDoesNotPublishCredentialsOrMutateAfterStopFailure() = runBlocking {
        val server = McpServerSetting(
            "fixture", "MCP", "https://private.invalid/", launchCommand = "private-command",
        )
        var updates = 0
        val registrations = McpControlProvider(
            initialize = {}, servers = { listOf(server) }, serverById = { server },
            update = { _, _ -> updates++ }, setToolEnabled = { _, _, _ -> error("unexpected tool change") },
            stopLocal = { false }, refresh = { error("unexpected refresh") }, delete = { error("unexpected delete") },
        ).capabilities()
        assertEquals(listOf("state.mcp_servers", "settings.mcp_server", "settings.mcp_server.refresh",
            "settings.mcp_tool", "mcp_server.delete"), registrations.map { it.info.id })
        val state = requireNotNull(registrations.first().read)(context)
        assertEquals(server.id, state.getJSONArray("servers").getJSONObject(0).getString("id"))
        assertFalse(state.toString().contains("private"))
        val change = registrations.single { it.info.id == "settings.mcp_server" }
        val args = JSONObject().put("serverId", server.id).put("enabled", false)
        val before = requireNotNull(change.snapshot)(context, args)
        assertTrue(runCatching { change.execute(context, args) }.exceptionOrNull() is IllegalStateException)
        val rollback = requireNotNull(change.rollback)
        assertTrue(runCatching { rollback(context, before) }.exceptionOrNull() is IllegalStateException)
        assertEquals(0, updates)
    }

    @Test fun modelOrderAuditPreservesLegacyReceiptsAndTracksIndependentSelectionChanges() {
        val order = ModelCandidateSettings(globalOrder = true, candidates = listOf(
            ModelCandidateBinding("p", "first"), ModelCandidateBinding("p", "second"),
        )).normalized()
        val selected = ModelOrderSnapshot(order, "p", "first", 2L)
        assertTrue(SettingsControlSnapshots.equal(order.toJson(), selected.auditJson()))
        assertEquals(order, selected.auditJson().toModelCandidateSettings())
        val changed = selected.copy(selectedModelId = "second")
        assertFalse(SettingsControlSnapshots.equal(selected.auditJson(), changed.auditJson()))
        assertEquals("second", changed.auditJson().getString("selectedModelId"))
        val cleared = selected.copy(selectedProviderId = null, selectedModelId = null).auditJson()
        assertTrue(cleared.has("selectedModelId") && cleared.isNull("selectedModelId"))
    }

    @Test fun learningRegistrationKeepsApprovalAndReadOnlyBoundaries() {
        val definitions = LearningControlProvider { error("Registration must not open Room") }
            .capabilities().associateBy { it.info.id }
        assertEquals(NexoControlDanger.CONFIRM, definitions.getValue("learning.rule.rollback").info.danger)
        assertEquals(NexoControlDanger.WRITE, definitions.getValue("learning.candidate.review").info.danger)
        assertEquals(NexoControlDanger.CONFIRM, definitions.getValue("learning.candidate.promote").info.danger)
        assertTrue(definitions.getValue("settings.learning").reversible)
        assertNotNull(definitions.getValue("state.learning").read)
    }
}
