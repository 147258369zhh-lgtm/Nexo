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
            group, false, pool, {}, { it.takeIf { sent.add(it.config.model) } }, { _, _ -> }, {}, {},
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

    @Test fun backgroundAndSubagentsSwitchSilentlyOnAllFallbackFailures() {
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

    @Test fun serverHintAppliesAcrossRequestsButOtherFailuresDoNotCool() {
        for (code in listOf(403, 408, 500, 529, 429)) {
            run { req, _ ->
                if (req.config == primary) throw AgentModelFailure.http(code, "", retryAfter = "7")
                ok
            }
            time += 6999
            run { _, _ -> ok }
            assertEquals(if (code == 403 || code == 408) "outside" else "backup", calls.last())
            time++
            run { _, _ -> ok }
            assertEquals("outside", calls.last())
        }
    }

    @Test fun aLateSuccessDoesNotClearAnActiveRetryAfter() {
        val circuit = PassiveCooldown<String>(45_000L)
        assertTrue(circuit.acquire("a", time))
        assertTrue(circuit.acquire("a", time))
        circuit.failed("a", AgentModelFailure.http(429, "", retryAfter = "100"), time)
        circuit.succeeded("a", time + 1)
        assertEquals(99_999L, circuit.remaining("a", time + 1))
    }

    @Test fun onlyTheInternalGatewayCanMarkASyntheticFailure() {
        val magpie = primary.copy(openAiEndpointMode = io.github.mangi.nexo.data.model.OpenAiEndpointMode.MAGPIE_GATEWAY)
        for (config in listOf(magpie, primary)) {
            run(config) { req, emit ->
                if (req.config == config) {
                    emit(ProviderEvent.ResponseHeaders(503, localGatewayError = true))
                    throw AgentModelFailure.http(503, "")
                }
                ok
            }
            assertEquals("backup", calls.last())
            run(config) { _, _ -> ok }
            assertEquals(if (config == magpie) "outside" else "backup", calls.last())
        }
    }

    @Test fun passiveCircuitUsesOneHalfOpenCallerAndReleasesCancellation() {
        val circuit = PassiveCooldown<String>(45_000L)
        repeat(3) {
            assertTrue(circuit.acquire("a", time))
            circuit.failed("a", AgentModelFailure.http(500, ""), time)
            circuit.release("a")
            assertEquals(if (it == 2) 30_000L else 45_000L, circuit.remaining("a", time))
            time += circuit.remaining("a", time)
        }
        assertTrue(circuit.acquire("a", time))
        assertFalse(circuit.acquire("a", time))
        assertTrue(circuit.acquire("b", time))
        circuit.release("a")
        assertTrue(circuit.acquire("a", time))
        circuit.succeeded("a", time)
        assertTrue(circuit.acquire("a", time))
        assertTrue(circuit.acquire("a", time))
        circuit.failed("a", AgentModelFailure.http(429, "", retryAfter = "999999999999999999999"), time)
        assertTrue(circuit.remaining("a", time) > 0L)
    }

    @Test fun reasoningOnlyStopReachesTurnOwnerWithoutRoutingAnotherRequest() {
        val empty = ProviderResponse(JSONObject().put("content", "").put("finish_reason", "stop"))
        val result = run(pool = { error("must not select fallback") }) { _, emit ->
            emit(ProviderEvent.Usage(io.github.mangi.nexo.agent.runtime.AgentTokenUsage(reasoningTokens = 17)))
            empty
        }
        assertSame(empty, result)
        assertEquals(listOf("outside"), calls)
    }

    @Test fun publicChannelsCannotBecomeAutomaticAlternates() {
        run(pool = { listOf(backup.copy(providerId = "public-opencode", model = "public"), backup) }) { req, _ ->
            if (req.config == primary) throw AgentModelFailure.http(500, "")
            ok
        }
        assertEquals(listOf("outside", "backup"), calls)
    }
}
