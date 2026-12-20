package io.github.mangi.nexo.agent.model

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
