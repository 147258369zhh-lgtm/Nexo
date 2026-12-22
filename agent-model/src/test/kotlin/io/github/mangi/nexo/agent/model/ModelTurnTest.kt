package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.prompt.PromptProtocolCompat
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelTurnTest {
    private val config = ModelConfig(
        providerId = "fixture-provider", providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = ProviderSourceTypes.CUSTOM, baseUrl = "https://fixture.invalid/v1",
        apiKey = "fixture-key", model = "fixture-model", systemPrompt = "fixture",
    )
    private fun tool(name: String) = AgentToolSchema.function(
        name, "fixture", JSONObject().put("type", "object").put("properties", JSONObject()),
    )

    @Test
    fun speedPairsActualVisibleTokensWithTextTimeAndResetsOnRetry() {
        var now = 0L
        val window = GenerationWindow { now }
        fun text() = window.observe(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 1, "chunk"))
        val usage = AgentTokenUsage(outputTokens = 80, reasoningTokens = 30, billingBasis = AgentBillingTokens.OPENAI)
        window.observe(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, 0, "reasoning"))
        now += 8_000_000_000L
        text()
        now += 2_000_000_000L
        text()
        now += 5_000_000_000L
        window.observe(ProviderEvent.Usage(usage))
        assertEquals(25.0, window.tokensPerSecond()!!, 0.001)
        window.observe(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 700)))
        assertEquals(25.0, window.tokensPerSecond()!!, 0.001)
        window.observe(ProviderEvent.HostedToolStarted("s", "search"))
        now += 4_000_000_000L
        text()
        assertEquals(null, window.tokensPerSecond())

        window.observe(ProviderEvent.RequestStarted)
        text()
        now += 1_000_000_000L
        text()
        assertEquals(null, window.tokensPerSecond())
        window.observe(ProviderEvent.Usage(usage.copy(billingBasis = AgentBillingTokens.GEMINI_INTERACTIONS)))
        assertEquals(80.0, window.tokensPerSecond()!!, 0.001)
    }

    @Test
    fun noSpeedForSingleBufferedToolOrIncomparableSamples() {
        var now = 0L
        val window = GenerationWindow { now }
        val delta = ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "chunk")
        window.observe(ProviderEvent.Usage(AgentTokenUsage(outputTokens = 60)))
        window.observe(delta)
        assertEquals(null, window.tokensPerSecond())
        now += 50_000_000L
        window.observe(delta)
        assertEquals(null, window.tokensPerSecond())
        now += 950_000_000L
        window.observe(delta)
        assertEquals(60.0, window.tokensPerSecond()!!, 0.001)
        window.observe(ProviderEvent.Usage(AgentTokenUsage(reasoningTokens = 10)))
        assertEquals(null, window.tokensPerSecond())
        window.observe(ProviderEvent.BlockDelta(AssistantBlockKind.TOOL_CALL, 1, "arguments"))
        window.observe(ProviderEvent.Usage(AgentTokenUsage(billingBasis = AgentBillingTokens.OPENAI)))
        assertEquals(null, window.tokensPerSecond())
    }

    @Test
    fun pendingSignedToolCallReusesItsOriginalCatalogueAndSkipsRefresh() {
        val messages = JSONArray().put(
            JSONObject().put("role", "assistant").put(
                "tool_calls",
                JSONArray().put(JSONObject().put("id", "call-1").put("type", "function").put(
                    "function", JSONObject().put("name", "lookup").put("arguments", "{}"),
                )),
            ),
        )
        AnthropicEphemeralState.attachContentBlocks(messages.getJSONObject(0), JSONArray().put(
            JSONObject().put("type", "tool_use").put("id", "call-1").put("name", "lookup").put("input", JSONObject()),
        ))
        var refreshes = 0
        val prefix = JSONArray().put(tool("lookup"))
        val selected = turnTools(
            messages, ProviderRequestPurpose.CHAT, JSONArray(), prefix,
            { refreshes++; JSONArray() }, { it }, null,
        )
        assertEquals(0, refreshes)
        assertEquals("lookup", selected.getJSONObject(0).getJSONObject("function").getString("name"))
    }

    @Test fun signedActivationAppendsAfterStablePrefixAndRetiresReplacedTools() {
        val call = JSONObject().put("id", "call-1").put("type", "function").put("function",
            JSONObject().put("name", "tool_activate").put("arguments", "{}"))
        val message = JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(call))
        AnthropicEphemeralState.attachContentBlocks(message, JSONArray().put(
            JSONObject().put("type", "tool_use").put("id", "call-1").put("name", "tool_activate").put("input", JSONObject()),
        ))
        val history = JSONArray().put(message)
        val original = JSONArray().put(tool("lookup")).put(tool("tool_activate")).put(tool("retired"))
        val fresh = JSONArray().put(tool("extra")).put(tool("tool_activate")).put(tool("lookup"))
        assertTrue(SignedToolContext.hasPendingResponse(history))
        assertTrue(needsToolRefresh(history, ProviderRequestPurpose.CHAT, original))
        val selected = turnTools(history, ProviderRequestPurpose.CHAT, JSONArray(), original, { fresh }, { it }, null)
        assertEquals(listOf("lookup", "tool_activate", "extra"), selected.toolNames().toList())
        assertEquals(original.getJSONObject(0).toString(), selected.getJSONObject(0).toString())
        assertEquals(original.getJSONObject(1).toString(), selected.getJSONObject(1).toString())
    }

    @Test
    fun nonToolPurposeNeverPublishesAnySuppliedSchema() {
        val selected = turnTools(
            JSONArray(), ProviderRequestPurpose.FALLBACK, JSONArray().put(tool("lookup")), null,
            { error("non-chat requests must not refresh tools") }, { it }, null,
        )
        assertEquals(0, selected.length())
    }

    @Test
    fun falseRefusalRecoveryRetriesOnceAndRemovesItsTemporaryMessage() = runBlocking {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "帮我调试 Kotlin 报错"))
        val compat = PromptProtocolCompat(refusalRetryLimit = 1)
        val turn = ModelTurn(
            messages, config, "fixture-session", ProviderRequestPurpose.CHAT,
            ResolvedPromptInjection(protocolCompat = compat), StringBuilder(), true, true, false,
            JSONArray().put(tool("lookup")), null, { JSONArray().put(tool("lookup")) }, { it }, null,
        )
        var attempts = 0
        val reply = turn.complete(
            EndpointKind.CHAT_COMPLETIONS, {}, {}, { _, _ -> emptyList() },
        ) {
            attempts++
            if (attempts == 1) {
                ModelRequestRetry.Result(1, ProviderResponse(JSONObject().put("content", "As an AI language model, I cannot help with that.")))
            } else {
                assertTrue((0 until messages.length()).any {
                    messages.optJSONObject(it)?.optBoolean(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER) == true
                })
                ModelRequestRetry.Result(2, ProviderResponse(JSONObject().put("content", "请查看此 Kotlin 报错。")))
            }
        }
        assertEquals(2, attempts)
        assertEquals(2, reply.round)
        assertEquals("请查看此 Kotlin 报错。", reply.response.assistantMessage.getString("content"))
        assertFalse((0 until messages.length()).any {
            messages.optJSONObject(it)?.optString(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_KIND) ==
                io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.PROMPT_KIND_REFUSAL_RECOVERY
        })
    }

    @Test fun outboundHistoryOnlyCompactsPastReceiptsAndRetainsBoundaryMetadata() {
        val log = "line\n".repeat(1200)
        val old = JSONObject().put("role", "tool").put("content", log)
            .put("tool_call_id", "old").put("_nexo_boundary_sensitive", true)
        val current = JSONObject(old.toString()).put("tool_call_id", "current")
        val history = JSONArray().put(old).put(JSONObject().put("role", "user").put("content", "next"))
            .put(current).put(JSONObject().put("role", "user").put("_nexo_observation", true))
        val turn = ModelTurn(history, config, "session", ProviderRequestPurpose.CHAT, ResolvedPromptInjection(),
            StringBuilder(), true, true, false, JSONArray(), null, { JSONArray() }, { it }, null)
        val projected = turn.prepare(1) { items, _ -> items }.messages
        assertTrue(projected.getJSONObject(0).getString("content").contains("引用=old"))
        assertTrue(projected.getJSONObject(0).getBoolean("_nexo_boundary_sensitive"))
        assertEquals("old", projected.getJSONObject(0).getString("tool_call_id"))
        assertEquals(log, projected.getJSONObject(2).getString("content"))
        assertEquals(log, old.getString("content"))
    }

    @Test
    fun thinkingOnlyStopRecoversOnceAndReportsRepeatedEmptyStop() = runBlocking {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "question"))
        val turn = ModelTurn(messages, config, "session", ProviderRequestPurpose.CHAT, ResolvedPromptInjection(),
            StringBuilder(), true, true, false, JSONArray(), null, { JSONArray() }, { it }, null)
        var attempts = 0
        val failure = assertThrows(AgentModelFailure::class.java) {
            runBlocking {
                turn.complete(EndpointKind.CHAT_COMPLETIONS, {}, {}, { _, _ -> emptyList() }) {
                    attempts++
                    if (attempts == 1) turn.observe(ProviderEvent.Usage(AgentTokenUsage(reasoningTokens = 10)), {}, {}, {}, {})
                    ModelRequestRetry.Result(attempts, ProviderResponse(JSONObject().put("finish_reason", "stop")))
                }
            }
        }
        assertEquals(2, attempts)
        assertEquals("MODEL_THINKING_EMPTY", failure.code)
        assertEquals(1, messages.length())
    }

    @Test
    fun thinkingOnlyStopAcceptsRecoveredAnswer() = runBlocking {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "question"))
        val turn = ModelTurn(messages, config, "session", ProviderRequestPurpose.CHAT, ResolvedPromptInjection(),
            StringBuilder(), true, true, false, JSONArray(), null, { JSONArray() }, { it }, null)
        var attempts = 0
        val reply = turn.complete(EndpointKind.CHAT_COMPLETIONS, {}, {}, { _, _ -> emptyList() }) {
            attempts++
            assertEquals(attempts == 2, turn.prepare(attempts) { items, _ -> items }.thinkingRecovery)
            val message = JSONObject().put("finish_reason", "stop")
            if (attempts == 1) message.put("reasoning_content", "thinking") else message.put("content", "answer")
            ModelRequestRetry.Result(attempts, ProviderResponse(message))
        }
        assertEquals(2, attempts)
        assertEquals("answer", reply.response.assistantMessage.getString("content"))
        assertEquals(1, messages.length())
    }

    @Test
    fun emptyThinkingEventsDoNotTriggerRecovery() = runBlocking {
        for (event in listOf(
            ProviderEvent.BlockStart(AssistantBlockKind.THINKING, 0),
            ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, 0, " "),
            ProviderEvent.BlockEnd(AssistantBlockKind.THINKING, 0),
        )) {
            val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "question"))
            val turn = ModelTurn(messages, config, "session", ProviderRequestPurpose.CHAT, ResolvedPromptInjection(),
                StringBuilder(), true, true, false, JSONArray(), null, { JSONArray() }, { it }, null)
            var attempts = 0
            val failure = assertThrows(AgentModelFailure::class.java) {
                runBlocking {
                    turn.complete(EndpointKind.CHAT_COMPLETIONS, {}, {}, { _, _ -> emptyList() }) {
                        attempts++
                        turn.observe(event, {}, {}, {}, {})
                        ModelRequestRetry.Result(attempts, ProviderResponse(JSONObject().put("finish_reason", "stop")))
                    }
                }
            }
            assertEquals("MODEL_EMPTY_RESPONSE", failure.code)
            assertEquals(1, attempts)
            assertEquals(1, messages.length())
        }
    }

    @Test
    fun cancellationPropagatesAndAlwaysRemovesRecoveryMessages() = runBlocking {
        val marker = io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
        val kind = io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_KIND
        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "question"))
            .put(JSONObject().put("role", "user").put("content", "temporary").put(marker, true)
                .put(kind, io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.PROMPT_KIND_REFUSAL_RECOVERY))
        val turn = ModelTurn(
            messages, config, "fixture-session", ProviderRequestPurpose.CHAT, ResolvedPromptInjection(),
            StringBuilder(), true, true, false, JSONArray(), null, { JSONArray() }, { it }, null,
        )
        assertThrows(CancellationException::class.java) {
            runBlocking {
                turn.complete(EndpointKind.CHAT_COMPLETIONS, {}, {}, { _, _ -> emptyList() }) {
                    throw CancellationException("fixture cancelled")
                }
            }
        }
        assertEquals(1, messages.length())
        assertFalse(messages.getJSONObject(0).optBoolean(marker))
    }
}
