package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ModelPool
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelGatewayTest {
    private var time = 0L
    private val gateway = ModelGateway(ModelCircuit(now = { time }))
    private val primary = ModelConfig(
        providerId = "p", model = "outside", baseUrl = "https://example.invalid", apiKey = "test", systemPrompt = "",
    )
    private val backup = primary.copy(model = "backup", providerId = "q", supportsImageInput = false)
    private val calls = mutableListOf<String>()
    private val notices = mutableListOf<ModelSwitch>()
    private val ok = ProviderResponse(JSONObject().put("content", "done").put("finish_reason", "stop"))

    private fun run(
        config: ModelConfig = primary,
        group: ModelPool = ModelPool.CHAT,
        history: JSONArray = JSONArray(),
        pool: () -> List<ModelConfig> = { listOf(backup, primary, backup) },
        send: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse,
    ): ProviderResponse {
        val sent = mutableSetOf<String>()
        return gateway.execute(
            ProviderRequest(config, history, JSONArray(), onModelSwitch = { notices.add(it) }),
            group, false, pool, {}, { it.takeIf { sent.add(it.config.model) } }, {}, {}, {},
        ) { request, emit ->
            calls.add(request.config.model)
            emit(ProviderEvent.RequestStarted)
            send(request, emit)
        }
    }

    @Test fun primaryOutsidePoolIsNeverPreemptedAndSwitchIsImmediate() {
        run(pool = { error("must not load") }) { _, _ -> ok }
        val start = System.nanoTime()
        run { request, _ ->
            if (request.config == primary) throw AgentModelFailure.http(503, "")
            ok
        }
        assertTrue(System.nanoTime() - start < 1_000_000_000L)
        assertEquals(listOf("outside", "outside", "backup"), calls)
        assertEquals(ModelSwitch("p", "outside", "q", "backup", "HTTP_503", 180000, 1, 1), notices.single())
        time = 179999
        run { _, _ -> ok }
        assertEquals("backup", calls.last())
        time++
        run { _, _ -> ok }
        assertEquals("outside", calls.last())
    }

    @Test fun backgroundAndSubagentsSwitchSilentlyAndAllFailureTypesTrip() {
        for (code in listOf("HTTP_403", "HTTP_429", "HTTP_502", "STREAM_INCOMPLETE", "MODEL_TIMEOUT", "empty")) {
            time += 180000
            run(group = if (code == "empty") ModelPool.SUBAGENT else ModelPool.BACKGROUND) { req, _ ->
                when {
                    req.config.model == "backup" -> ok
                    code == "empty" -> ProviderResponse(JSONObject().put("content", ""))
                    else -> throw AgentModelFailure(code, true, "down")
                }
            }
            assertEquals(listOf("outside", "backup"), calls.takeLast(2))
        }
        assertTrue(notices.isEmpty())
    }

    @Test fun invalidPrimaryScrubsProtocolFieldsWithoutMutatingArgumentsOrSource() {
        val history = JSONArray("""[{"role":"assistant","reasoning_content":"secret","content":[
            {"type":"thinking","signature":"private"},{"type":"image_url","image_url":{"url":"data:abc"}},
            {"type":"text","text":"keep","thoughtSignature":"private"}],
            "tool_calls":[{"function":{"arguments":{"signature":"user"}}}]}]""")
        run(primary.copy(baseUrl = ""), history = history) { req, _ ->
            val clean = req.messages.toString()
            assertFalse(clean.contains("private"))
            assertFalse(clean.contains("data:"))
            assertFalse(clean.contains("secret"))
            assertTrue(clean.contains("keep") && clean.contains("user"))
            ok
        }
        assertTrue(history.toString().contains("private"))
        assertEquals(listOf("backup"), calls)
    }

    @Test fun noReplayAfterHostedEffectsOrStopAndNoRetryAfterExhaustion() {
        assertThrows(CancellationException::class.java) { run { _, _ -> throw CancellationException() } }
        assertThrows(AgentModelFailure::class.java) {
            run { _, emit ->
                emit(ProviderEvent.HostedToolStarted("1", "web"))
                throw AgentModelFailure.incompleteStream("interrupted")
            }
        }
        val failure = assertThrows(AgentModelFailure::class.java) {
            run { _, _ -> throw AgentModelFailure.http(429, "") }
        }
        assertFalse(failure.retryable)
        assertEquals(listOf("outside", "outside", "outside", "backup"), calls)
    }

    @Test fun localTextModelsRemainManualAndNeverBecomeAutomaticFallbacks() {
        val local = primary.copy(providerId = "nexo-local-model-runtime-gguf")
        val blocked = try {
            run(local, ModelPool.BACKGROUND) { _, _ -> error("automatic load") }
            error("must reject automatic local load")
        } catch (failure: AgentModelFailure) { failure }
        assertEquals("BACKGROUND_LOCAL_MODEL_DISABLED", blocked.code)
        assertTrue(calls.isEmpty())
        run(local) { _, _ -> ok }
        run(pool = { listOf(local.copy(model = "local"), backup) }) { req, _ ->
            if (req.config == primary) throw AgentModelFailure.http(503, "")
            ok
        }
        assertEquals(listOf("outside", "outside", "backup"), calls)
    }

    @Test fun explicitEmptyIsDifferentFromInheritance() {
        val settings = ModelFallbackSettings(
            defaultPool = listOf(ModelCandidateBinding("p", "one")),
            chatPool = emptyList(), subagentPool = listOf(ModelCandidateBinding("q", "two")),
        ).normalized()
        assertTrue(settings.pool(ModelPool.CHAT)!!.isEmpty())
        assertEquals("one", settings.pool(ModelPool.BACKGROUND)!!.single().modelId)
        assertEquals("two", settings.pool(ModelPool.SUBAGENT)!!.single().modelId)
    }
}
