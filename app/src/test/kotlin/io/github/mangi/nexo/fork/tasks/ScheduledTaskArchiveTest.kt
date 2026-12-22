package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.scheduledTaskRunContextFromHandoff
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledTaskArchiveTest {
    @Test
    fun dedicatedRunArchivesOriginalInputAndKeepsTheRoutedPromptAndToolRestrictions() {
        val spec = AutomationSpec(deliveryMode = AutomationDeliveryMode.ON_CHANGE, sessionMode = AutomationSessionMode.DEDICATED)
        val task = AgentTaskExecutionRequest(
            taskRunId = "run", runtimeRunId = "dispatch", definitionId = "def", kind = AgentTaskRunKind.CHAT,
            targetId = "default", prompt = "original", participantConfigJson = "{}", policyJson = spec.json(),
            scheduledFor = 1000L, attempt = 1, runStartedAt = 1100L, definitionTitle = "Report",
            idempotencyKey = "schedule:def", memo = "prior result",
        )
        val prepared = AgentRuntimeWire.RunRequest(
            runId = "dispatch", prompt = "resumed",
            config = ModelConfig(baseUrl = "", apiKey = "", model = "routed", systemPrompt = "system"),
            images = emptyList(), toolPolicy = AgentToolPolicy(listOf("read_file", "automation_manage")),
        )
        val routed = prepared.withScheduledArchive(task, spec)
        val handoff = requireNotNull(routed.handoff)
        val archive = requireNotNull(AgentExternalArchivePayload.from(handoff.payload))
        assertEquals("dispatch", handoff.id)
        assertEquals("original", archive.userText)
        assertEquals("resumed", routed.prompt)
        assertEquals(prepared.config, routed.config)
        assertEquals("task-def", routed.modelSessionId)
        assertEquals(routed.modelSessionId, archive.conversationKey)
        assertEquals("def", scheduledTaskIdFromHandoffPayload(handoff.payload))
        val context = requireNotNull(scheduledTaskRunContextFromHandoff(handoff))
        assertEquals("prior result", context.memo)
        assertEquals(ScheduledTaskTriggerSource.SCHEDULE, context.triggerSource)
        assertEquals(AutomationDeliveryMode.ON_CHANGE, context.deliveryMode)
        assertTrue(routed.toolPolicy.isAllowed("read_file"))
        assertTrue(ScheduledTaskSelfTools.NAMES.all(routed.toolPolicy::isAllowed))
        assertFalse(routed.toolPolicy.isAllowed("automation_manage"))
        assertFalse(routed.toolPolicy.isAllowed("write_file"))
        assertNull(scheduledTaskRunContextFromHandoff(handoff.copy(source = "breeno")))
        assertNull(scheduledTaskRunContextFromHandoff(handoff.copy(payload = "def")))
    }

    @Test
    fun unrelatedArchiveCannotClaimAnAutomationResult() {
        val payload = JSONObject().put("task_id", "def")
        val archive = AgentExternalArchivePayload("input", "key", "title", adapterPayload = payload)
        assertEquals("", scheduledTaskIdFromHandoffPayload(archive.toJson()))
        payload.put("scheduled_task", true).put("task_id", JSONObject.NULL)
        assertEquals("", scheduledTaskIdFromHandoffPayload(archive.toJson()))
    }
}
