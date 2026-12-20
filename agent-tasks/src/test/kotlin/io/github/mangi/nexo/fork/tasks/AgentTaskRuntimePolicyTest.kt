package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskRuntimePolicyTest {
    @Test fun stoppedAndUnconfirmedAreNeverTransient() {
        assertFalse(isTransientRuntimeFailure("RUNTIME_STOPPED", "HTTP 503"))
        assertFalse(isTransientRuntimeFailure(RUNTIME_RESULT_UNCONFIRMED, "timed out"))
    }

    @Test fun networkFailuresAreRecognized() {
        assertTrue(isTransientRuntimeFailure("NETWORK_ERROR", ""))
        assertTrue(isTransientRuntimeFailure("OTHER", "HTTP 503"))
        assertFalse(isTransientRuntimeFailure("OTHER", "permanent failure"))
    }

    @Test fun stepUsesOnlyPreparedInputAndOwnsItsRuntimePolicy() {
        val spec = AutomationSpec(quietProgress = true)
        val request = AgentTaskExecutionRequest(
            "task", "runtime", "def", AgentTaskRunKind.CHAT, "target", "prompt", "{}", spec.json(),
            0, 1, continuationInput = "already used", executionOwner = "owner",
        )
        val step = WorkflowStep("s", WorkflowStepKind.SKILL, "title", target = "step-target")
        val scope = AgentToolPolicy(emptyList(), listOf("write"))
        val prepared = request.forAgentStep("step", step, "input", spec, " guide", scope)
        assertEquals("input guide", prepared.resumePrompt())
        assertEquals("step", prepared.runtimeRunId)
        assertEquals("step-target", prepared.targetId)
        assertEquals("owner", prepared.executionOwner)
        assertEquals(null, prepared.continuationInput)
        assertEquals(spec.copy(allowedTools = emptyList(), disallowedTools = listOf("write")),
            AutomationSpec.parse(prepared.policyJson))
        assertEquals(spec.json(), request.forAgentStep("step", step, "", spec, "", null).policyJson)
    }
}
