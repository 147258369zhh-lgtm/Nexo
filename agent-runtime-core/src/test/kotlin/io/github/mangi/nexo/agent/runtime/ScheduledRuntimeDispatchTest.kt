package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledRuntimeDispatchTest {
    private val primary = ModelConfig(baseUrl = "", apiKey = "", model = "base", systemPrompt = "system")
    private val policy = AgentToolPolicy(listOf("read"))
    private val skill = AgentRuntimeWire.PreloadedWorkflowSkill("skill", listOf("read"))

    @Test fun routesTheExactPromptAndPreservesScheduledIdentityAndPolicy() = runBlocking {
        val prompt = "trigger and continuation"
        val routed = primary.copy(model = "scheduled")
        val runtime = ScheduledRuntimeDispatch({ primary }) { source, profile, tokens ->
            assertEquals(primary, source)
            assertEquals("default", profile)
            assertEquals(ContextBudgetPolicy.estimateTextTokens(prompt) +
                ContextBudgetPolicy.estimateTextTokens(primary.systemPrompt), tokens)
            routed
        }
        val ready = runtime.prepare("step", "def", " ", prompt, policy, true, skill) as ScheduledRuntimeDispatch.Ready
        val request = ready.request
        assertEquals(routed, request.config)
        assertEquals("step", request.runId)
        assertEquals(prompt, request.prompt)
        assertEquals(AgentRuntimeWire.EntryHandoff("step", "scheduled_task", "def"), request.handoff)
        assertEquals("scheduled-task:def", request.effectiveModelSessionId)
        assertEquals(policy, request.toolPolicy)
        assertEquals(skill, request.preloadedWorkflowSkill)
        assertTrue(request.quietProgress)
        assertTrue(request.images.isEmpty() && request.history.isEmpty())
    }

    @Test fun unavailableRouteCannotProduceARequestAndOtherFailuresPropagate() = runBlocking {
        val runtime = ScheduledRuntimeDispatch({ primary }) { _, profile, _ ->
            assertEquals("chosen", profile)
            error("no route")
        }
        val outcome = runtime.prepare("r", "d", "chosen", "", policy, false, null)
        assertFalse(outcome is ScheduledRuntimeDispatch.Ready)
        assertEquals("no route", (outcome as ScheduledRuntimeDispatch.Unavailable).message)
        val failure = java.io.IOException("source")
        val unavailable = ScheduledRuntimeDispatch({ primary }) { _, _, _ -> throw failure }
        assertEquals(failure, runCatching { unavailable.prepare("r", "d", "", "", policy, false, null) }.exceptionOrNull())
    }
}
