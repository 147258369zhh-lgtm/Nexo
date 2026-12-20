package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.runBlocking
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.PromptAssemblyAuditStore
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRequestPublicationTest {
    private val config = ModelConfig(
        providerId = "fixture-provider",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = ProviderSourceTypes.CUSTOM,
        baseUrl = "https://fixture.invalid/v1",
        apiKey = "fixture-key",
        model = "fixture-model",
        systemPrompt = "fixture",
    )

    private fun tool(name: String) = AgentToolSchema.function(
        name, "fixture", JSONObject().put("type", "object").put("properties", JSONObject()),
    )

    @Test
    fun toolsBecomePublishedOnlyAtRequestStartAndTraceOncePerAttempt() {
        val traces = mutableListOf<Pair<Int, Set<String>>>()
        val publication = ModelRequestPublication(3) { round, names -> traces += round to names }
        val request = ProviderRequest(config, JSONArray(), JSONArray().put(tool("lookup")))
        val record = publication.recorder(request)

        assertFalse(publication.wasPublished("lookup"))
        record()
        assertTrue(publication.wasPublished("lookup"))
        record()
        assertEquals(listOf(3 to setOf("lookup")), traces)

        publication.beginRound(4)
        val nextAttempt = publication.recorder(request.copy(tools = JSONArray().put(tool("search"))))
        assertFalse(publication.wasPublished("search"))
        nextAttempt()
        assertTrue(publication.wasPublished("search"))
        assertFalse(publication.wasPublished("lookup"))
        assertEquals(listOf(3 to setOf("lookup"), 4 to setOf("search")), traces)
    }

    @Test
    fun nonToolRequestDoesNotPublishOrTraceSchemas() {
        val traces = mutableListOf<Pair<Int, Set<String>>>()
        val publication = ModelRequestPublication(1) { round, names -> traces += round to names }
        val record = publication.recorder(
            ProviderRequest(config, JSONArray(), JSONArray().put(tool("lookup")), purpose = ProviderRequestPurpose.FALLBACK),
        )
        record()
        assertFalse(publication.wasPublished("lookup"))
        assertTrue(traces.isEmpty())
    }

    @Test fun summaryIsMeteredOnceAndOnlySuccessfulRequestsConfirmUsage() = runBlocking {
        var sent = 0
        var confirmed = 0
        var audited = 0
        val control = SimpleModelCallControl()
        val request = ProviderRequest(config, JSONArray().put(JSONObject().put("role", "user").put("content", "input")), JSONArray())
        val delegate = object : SuspendingModelProvider<SimpleModelCallControl> {
            override val id = "test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, false, false, false, false, false, false)
            override suspend fun completeSummary(request: ProviderRequest, runController: SimpleModelCallControl,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse = error("Summary must not reserve a second time")

            override fun complete(request: ProviderRequest, runController: SimpleModelCallControl,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse = throw IllegalStateException("transport failed")

            override suspend fun completeSuspend(request: ProviderRequest, runController: SimpleModelCallControl,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                sent++
                return ProviderResponse(JSONObject().put("content", "ok"))
            }
        }
        val audit = PromptAssemblyAuditStore({ null }) { audited++; "test" to JSONObject() }
        val provider = AuditedModelProvider(
            delegate, ModelRequestPublication(1) { _, _ -> }, ResolvedPromptInjection(), PromptRunScope(),
            "run", compactOnly = false, rewriteReply = false, thresholdPercent = { 70 }, audit = audit,
            confirmUsage = { _, _ -> confirmed++ },
        )
        provider.completeSummary(request, control) {}
        assertEquals(1, sent)
        assertEquals(1, confirmed)
        val failure = runCatching { provider.complete(request, control) }.exceptionOrNull()
        assertEquals("transport failed", failure?.message)
        assertEquals(2, audited)
        assertEquals(1, confirmed)
    }

    @Test fun dynamicTailIsProjectedPerRequestWithoutMutatingHistory() = runBlocking {
        val sent = mutableListOf<JSONArray>()
        val control = SimpleModelCallControl()
        val history = JSONArray().put(JSONObject().put("role", "system").put("content", "stable"))
            .put(JSONObject().put("role", "user").put("content", "question"))
        val delegate = object : SuspendingModelProvider<SimpleModelCallControl> {
            override val id = "test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, false, false, false, false, false, false)
            override suspend fun completeSummary(request: ProviderRequest, runController: SimpleModelCallControl,
                onEvent: (ProviderEvent) -> Unit) = completeSuspend(request, runController, onEvent)
            override fun complete(request: ProviderRequest, runController: SimpleModelCallControl,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse = error("unexpected")
            override suspend fun completeSuspend(request: ProviderRequest, runController: SimpleModelCallControl,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                sent.add(request.messages)
                return ProviderResponse(JSONObject().put("content", "ok"))
            }
        }
        var tail = "Meter ctx=1%"
        val provider = AuditedModelProvider(
            delegate, ModelRequestPublication(1) { _, _ -> }, ResolvedPromptInjection(), PromptRunScope(),
            "run", false, false, { 70 }, PromptAssemblyAuditStore({ null }) { "test" to JSONObject() }, null,
            dynamicTail = { tail },
        )
        val request = ProviderRequest(config, history, JSONArray())
        provider.completeSuspend(request, control) {}
        tail = "Meter ctx=2%"
        provider.completeSuspend(request, control) {}
        assertEquals(2, history.length())
        assertEquals(sent[0].getJSONObject(0).toString(), sent[1].getJSONObject(0).toString())
        assertEquals("Meter ctx=1%", sent[0].getJSONObject(2).getString("content"))
        assertEquals("Meter ctx=2%", sent[1].getJSONObject(2).getString("content"))
    }

    @Test fun unpublishedCallsNeverReachTheLiveGateOrDiscovery() = runBlocking {
        val publication = ModelRequestPublication(1) { _, _ -> }
        val guarded = publication.guardedExecutor(
            AgentToolProtocol.ToolExecutor { error("unexpected execution") },
            { error("unexpected boundary query") }, { error("unexpected capability query") },
            { error("unexpected catalog query") }, { _, _ -> error("unexpected discovery") },
        )
        val result = guarded.execute(AgentToolProtocol.ToolCall("id", "lookup", "invalid"))
        assertEquals("TOOL_NOT_AVAILABLE", JSONObject(result.content).getString("code"))
    }

    @Test fun eachDispatchRechecksBoundaryThenDeviceThenCatalogBeforeExecution() = runBlocking {
        val publication = ModelRequestPublication(1) { _, _ -> }
        publication.recorder(ProviderRequest(config, JSONArray(), JSONArray().put(tool("lookup"))))()
        val order = mutableListOf<String>()
        var blocked = "boundary"
        fun checkGate(name: String): JSONObject? {
            order.add(name)
            return if (blocked == name) JSONObject().put("code", name) else null
        }
        val guarded = publication.guardedExecutor(
            AgentToolProtocol.ToolExecutor { order.add("execute"); AgentToolProtocol.ToolResult("done") },
            { checkGate("boundary") }, { checkGate("device") }, { checkGate("catalog") },
            { _, _ -> checkGate("discovery") },
        )
        val stages = listOf("boundary", "device", "catalog", "discovery", "execute")
        val call = AgentToolProtocol.ToolCall("id", "lookup", "")
        for ((index, stage) in stages.withIndex()) {
            blocked = stage
            order.clear()
            val result = guarded.execute(call)
            if (stage == "execute") assertEquals("done", result.content)
            else assertEquals(stage, JSONObject(result.content).getString("code"))
            assertEquals(stages.take(index + 1), order)
        }
    }

    @Test fun absentCatalogDoesNotParseArgumentsAndDispatchSeesOriginalCall() = runBlocking {
        val publication = ModelRequestPublication(1) { _, _ -> }
        publication.recorder(ProviderRequest(config, JSONArray(), JSONArray().put(tool("lookup"))))()
        val guarded = publication.guardedExecutor(
            AgentToolProtocol.ToolExecutor { AgentToolProtocol.ToolResult(it.argumentsJson) },
            { null }, { null }, null, null,
        )
        assertEquals("invalid", guarded.execute(AgentToolProtocol.ToolCall("id", "lookup", "invalid")).content)
    }
}
