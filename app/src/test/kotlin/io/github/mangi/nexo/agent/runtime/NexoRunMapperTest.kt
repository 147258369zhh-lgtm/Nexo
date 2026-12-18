package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoRunMapperTest {
    @Test fun workflowModeAndStableMeetingSessionReachTheCanonicalRequest() {
        fun workflow(mode: String) = request(AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE).let { legacy ->
            legacy.copy(handoff = legacy.handoff!!.copy(payload = AgentUiHandoffPayload("chat-1", workflowMode = mode).toJson()))
        }
        assertEquals(RunMode.PLAN, NexoRunMapper.fromLegacy(workflow("PLAN")).request.mode)
        assertEquals(RunSource.GOAL, NexoRunMapper.fromLegacy(workflow("GOAL")).request.source)
        assertEquals(RunMode.GOAL, NexoRunMapper.fromLegacy(workflow("GOAL")).request.mode)
        val meeting = request(AgentRuntimeWire.MEETING_HANDOFF_SOURCE).copy(modelSessionId = "meeting:room-1:host")
        val first = NexoRunMapper.fromLegacy(meeting).request
        val second = NexoRunMapper.fromLegacy(meeting.copy(runId = "run-2")).request
        assertEquals(first.sessionId, second.sessionId)
        org.junit.Assert.assertNotEquals(first.runId, second.runId)
    }

    @Test fun arbitraryLegacyNamesDoNotCrashOrCollapseIntoOneCanonicalId() {
        val legacy = request("meeting").copy(runId = "meeting-软件工程师-1", modelSessionId = "room:我的会议")
        val first = NexoRunMapper.fromLegacy(legacy).request
        val repeated = NexoRunMapper.fromLegacy(legacy).request
        val other = NexoRunMapper.fromLegacy(legacy.copy(runId = "meeting-资料专家-1")).request
        assertEquals(first.runId, repeated.runId)
        org.junit.Assert.assertNotEquals(first.runId, other.runId)
        assertTrue(first.runId.value.matches(Regex("[A-Za-z0-9._:-]+")))
    }

    private fun request(source: String, scope: PromptRunScope = PromptRunScope()) = AgentRuntimeWire.RunRequest(
        runId = "run-1",
        prompt = "test",
        config = ModelConfig(
            baseUrl = "https://fixture.invalid/v1",
            apiKey = "fixture",
            model = "fixture",
            systemPrompt = "fixture",
        ),
        images = emptyList(),
        promptScope = scope,
        handoff = AgentRuntimeWire.EntryHandoff(id = "handoff", source = source, payload = "task-1"),
    )

    @Test fun mapsAllCurrentRuntimeSourcesToCanonicalModes() {
        assertEquals(RunSource.CHAT, NexoRunMapper.fromLegacy(request(AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE)).request.source)
        assertEquals(RunSource.MEETING_HOST, NexoRunMapper.fromLegacy(request(AgentRuntimeWire.MEETING_HANDOFF_SOURCE)).request.source)
        assertEquals(
            RunSource.MEETING_PARTICIPANT,
            NexoRunMapper.fromLegacy(request(AgentRuntimeWire.MEETING_HANDOFF_SOURCE, PromptRunScope(meetingParticipant = "reviewer"))).request.source,
        )
        assertEquals(RunSource.AUTOMATION, NexoRunMapper.fromLegacy(request("scheduled_task")).request.source)
        assertEquals(RunSource.A2A_INBOUND, NexoRunMapper.fromLegacy(request("a2a")).request.source)
        assertEquals(RunMode.TASK, NexoRunMapper.fromLegacy(request("scheduled_task")).request.mode)
        assertEquals("task-1", NexoRunMapper.fromLegacy(request("scheduled_task")).request.taskId?.value)
    }

    @Test fun onlyLocallyBoundGoalBudgetCanReplaceTheInteractiveDefault() {
        val wire = request(AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE).let {
            it.copy(handoff = it.handoff!!.copy(payload = AgentUiHandoffPayload("chat", workflowMode = "GOAL").toJson()))
        }
        val goal = io.github.zhh_lgtm.nexo.kernel.api.GoalId("goal")
        val requested = io.github.zhh_lgtm.nexo.kernel.api.RunBudget(hardRounds = 100, hardToolCalls = 700,
            hardDurationMs = 7_200_000, costLimitMicros = 42)
        val proposed = NexoRunContext(goalId = goal, goalBudget = requested)
        val saved = proposed.copy(ownerApprovedBudget = true)
        assertEquals(300, NexoRunMapper.fromLegacy(wire).request.budget.hardToolCalls)
        val restricted = NexoRunMapper.fromLegacy(wire, context = proposed).request.budget
        assertEquals(64, restricted.hardRounds)
        assertEquals(300, restricted.hardToolCalls)
        assertEquals(42L, restricted.costLimitMicros)
        assertEquals(requested, NexoRunMapper.fromLegacy(wire, context = saved).request.budget)
        assertEquals(6, NexoRunMapper.fromLegacy(wire,
            budget = io.github.zhh_lgtm.nexo.kernel.api.RunBudget(hardToolCalls = 6), context = saved).request.budget.hardToolCalls)
        assertEquals(48, NexoRunMapper.fromLegacy(request("a2a"), context = saved).request.budget.hardToolCalls)
    }

    @Test fun canonicalBudgetIsAlwaysBounded() {
        val budget = NexoRunMapper.fromLegacy(request("a2a")).request.budget
        assertTrue(budget.hardRounds != null && budget.hardRounds!! > 0)
        assertTrue(budget.hardDurationMs != null && budget.hardDurationMs!! > 0)
        assertTrue(budget.hardToolCalls != null && budget.hardToolCalls!! > 0)
    }
}
