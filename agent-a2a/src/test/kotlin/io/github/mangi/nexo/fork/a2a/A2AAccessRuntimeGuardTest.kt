package io.github.mangi.nexo.fork.a2a

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A2AAccessRuntimeGuardTest {
    private val original = A2AToolAccess("peer", "original", setOf("read_file", "subagent"))
    private val task = A2AInboundTaskEntity(
        taskId = "id", requestMessageId = "request", contextId = "context", prompt = "",
        state = A2ATaskState.WORKING.name, statusMessage = null, answer = null,
        createdAt = 1L, updatedAt = 1L, accessJson = A2A_JSON.encodeToString(A2AToolAccess.serializer(), original),
    )

    @Test fun missingMalformedAndStoppedTasksFailBeforeAccessLookup() {
        for (record in listOf(null, task.copy(accessJson = "{"), task.copy(state = "STOPPED"))) {
            val grant = A2AAccessRuntimeGuard.evaluate(record, A2AInboundRuntimeOutcome.INPUT_TOOL) {
                error("No lookup expected")
            }
            assertFalse(grant.allowed)
        }
        assertTrue(A2AAccessRuntimeGuard.evaluate(task, A2AInboundRuntimeOutcome.INPUT_TOOL) {
            error("Requesting input does not grant device access")
        }.allowed)
    }

    @Test fun bothGrantsAreRequiredAndHighRiskRemainsDenied() {
        fun grant(tool: String, vararg allowed: String) = A2AAccessRuntimeGuard.evaluate(task, tool) { peer ->
            assertEquals("peer", peer)
            A2AToolAccess(peer, "current", allowed.toSet())
        }
        assertTrue(grant("read_file", "read_file").allowed)
        assertFalse(grant("read_file").allowed)
        assertFalse(grant("write_file", "write_file").allowed)
        assertFalse(grant("subagent", "subagent").allowed)
    }
}
