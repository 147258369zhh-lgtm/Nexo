package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AgentModelResponse
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentEvent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentModelAttemptsTest {
    private val config = ModelConfig(baseUrl = "", apiKey = "", model = "base", systemPrompt = "child")
    private val alternate = config.copy(model = "next", systemPrompt = "other", subagentTools = true)
    private val timeout = AgentModelFailure("MODEL_TIMEOUT", true, "timeout")

    @Test fun fallbackInheritsChildScopeOnlyBeforeProgress() = runBlocking {
        val response = runSubagentModels(config, { listOf(alternate) }, { false }) { candidate, _ ->
            if (candidate == config) throw timeout
            assertEquals("child", candidate.systemPrompt)
            assertFalse(candidate.subagentTools || candidate.supportsSearchSuggestions)
            AgentModelResponse.Text(candidate.model)
        }
        assertEquals("next", response.content)
        val failed = runCatching {
            runSubagentModels(config, { listOf(alternate) }, { false }) { candidate, progress ->
                assertEquals(config, candidate)
                progress.accept(AgentEvent.ToolStarted(1, "id", "read", "read"))
                throw timeout
            }
        }
        assertEquals(timeout, failed.exceptionOrNull())
    }

    @Test fun cancellationAndParentStopDoNotDispatchFallback() = runBlocking {
        for (cause in listOf(CancellationException("stop"), timeout)) {
            val failure = runCatching {
                runSubagentModels(config, { listOf(alternate) }, { cause === timeout }) { candidate, _ ->
                    assertEquals(config, candidate)
                    throw cause
                }
            }
            assertEquals(cause, failure.exceptionOrNull())
        }
    }

    @Test fun progressPublishesTheCachedWireSnapshotWithForcedTerminalUpdate() {
        var now = 0L
        val latest = ConcurrentHashMap<String, String>()
        val events = mutableListOf<AgentEvent.SubagentProgress>()
        val publisher = SubagentProgressPublisher(
            SubagentActivitySnapshot(subagentId = "child"), 2, "call", { now }, latest,
        ) { event ->
            assertEquals(latest["call"], event.snapshotJson)
            events.add(event)
        }
        publisher.publishSnapshot(true)
        now = 79_999_999L
        publisher.publishSnapshot(false)
        assertEquals(1, events.size)
        now++
        publisher.publishSnapshot(false)
        publisher.tracker.markCompleted("answer")
        publisher.publishSnapshot(true)
        assertEquals(3, events.size)
        assertEquals("child", events.last().subagentId)
        assertEquals("answer", org.json.JSONObject(events.last().snapshotJson).getString("output"))
    }
}
