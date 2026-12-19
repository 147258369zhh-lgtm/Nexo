package io.github.mangi.nexo.agent.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeModelTaskDeliveryTest {
    private val result = AgentRuntimeWire.RunResult("owner", true, "completed", operation = AgentRuntimeWire.OP_MODEL_TASK)
    private fun ack(value: AgentRuntimeWire.RunResult, delivered: Boolean = true) =
        AgentRuntimeClient.Delivery(value, delivered).canAcknowledgeModelTask("owner")

    @Test fun acknowledgeOnlyOwnedCompleteModelTaskResultsIncludingFailures() {
        assertTrue(ack(result))
        assertTrue(ack(result.copy(ok = false, failureCode = "MODEL_REQUEST_FAILED")))
        assertFalse(ack(result.copy(runId = "other")))
        assertFalse(ack(result.copy(runId = "")))
        assertFalse(ack(result.copy(operation = AgentRuntimeWire.OP_CHAT)))
        assertFalse(ack(result.copy(contextSnapshotRef = "owner")))
        assertFalse(ack(result.copy(pause = AgentRuntimeWire.RunPause(AgentRuntimeWire.RunPause.KIND_AUTH_REQUIRED))))
    }

    @Test fun localFailuresAndAdmissionRejectionsDoNotAcknowledgeAnEarlierDelivery() {
        val failure = result.copy(ok = false, content = "", error = "unavailable")
        assertFalse(ack(failure, delivered = false))
        assertFalse(ack(failure.copy(contextSnapshotRef = "owner"), delivered = false))
        for (code in listOf("RUN_ID_CONFLICT", "RUN_ALREADY_TERMINAL", "RUN_RECOVERY_REQUIRED", "BACKUP_IN_PROGRESS")) {
            assertFalse(ack(failure.copy(failureCode = code)))
        }
    }
}
