package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.*
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderProbeTest {
    @Test fun draftProbeRestrictsToolsMetersOnceAndClosesTheCall() = runBlocking {
        val providers = object : ProviderStore<Unit>(
            preferences = object : SettingsStorage() {},
            openDao = { error("A draft must not touch saved providers") },
            initializeCredentials = {}, clearCredentials = {}, cancelDiscovery = {},
            catalog = { _, _ -> error("Unexpected catalog read") },
        ) {}
        val controller = SimpleModelCallControl()
        val model = Model(id = "first", modelId = "gpt-4o", displayName = "First")
        val draft = CustomProviderSetting(
            id = "draft", name = "Draft", baseUrl = "https://example.test/v1", apiKey = "test-key",
            models = listOf(model, model.copy(id = "second")),
        )
        var calls = 0
        var receipts = 0
        val provider = object : ModelProvider<SimpleModelCallControl> {
            override val id = "probe"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, false, false, false, false, false, false)
            override suspend fun completeSummary(
                request: ProviderRequest, runController: SimpleModelCallControl, onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse = error("Unexpected summary")
            override fun complete(
                request: ProviderRequest, runController: SimpleModelCallControl, onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                calls++
                assertSame(controller, runController)
                assertFalse(controller.isCancelled)
                assertFalse(request.config.supportsTools)
                assertFalse(request.config.subagentTools)
                assertFalse(request.config.deviceSensitiveActionTools)
                assertTrue(request.config.customBody.isEmpty())
                assertEquals(0, request.tools.length())
                assertEquals(512, request.budgetOutputTokenCeiling)
                return ProviderResponse(JSONObject().put("content", "OK"))
            }
        }
        val probe = ProviderProbe(
            providers, ProviderConnectionHealthStore, { error("Unexpected discovery") },
            { _, _ -> error("Unexpected account lookup") }, { error("Unexpected binding") },
            RuntimeModelRouting({ true }, { true }, { false }), { controller }, { provider },
        ) { context, selected, target, _, duration, ok ->
            receipts++
            assertNull(context)
            assertSame(draft, selected)
            assertSame(model, target)
            assertTrue(ok && duration >= 1)
        }
        assertEquals("first", probe.testDraft(draft).getOrThrow().modelId)
        assertTrue(controller.isCancelled)
        assertEquals(1, calls)
        assertEquals(1, receipts)
    }
}
