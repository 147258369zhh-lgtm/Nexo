package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.fork.a2a.A2AMessage
import io.github.mangi.nexo.fork.a2a.A2APart
import io.github.mangi.nexo.fork.a2a.A2ARole
import io.github.mangi.nexo.fork.a2a.A2ATask
import io.github.mangi.nexo.fork.a2a.A2ATaskState
import io.github.mangi.nexo.fork.a2a.A2AArtifact
import io.github.mangi.nexo.fork.a2a.A2ATaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class A2AParticipantCallTest {
    private fun message(text: String, role: A2ARole = A2ARole.AGENT) =
        A2AMessage("id", role, listOf(A2APart(text = text)))

    @Test fun keepsStatusThenLatestAgentReplyThenDistinctArtifacts() {
        val task = A2ATask(
            "task", A2ATaskStatus(A2ATaskState.COMPLETED, message("status")),
            history = listOf(message("old"), message("reply"), message("prompt", A2ARole.USER)),
            artifacts = listOf(A2AArtifact("doc", parts = listOf(A2APart(text = "reply"), A2APart(text = "notes")))),
        )
        assertEquals("status\nreply\nnotes", task.participantReply())
    }

    @Test fun rejectsPartialAndFailedOutputsEvenWithText() {
        for (state in A2ATaskState.entries.filter { it != A2ATaskState.COMPLETED }) {
            val task = A2ATask("task", A2ATaskStatus(state, message("partial")))
            assertThrows(IllegalStateException::class.java) { task.participantReply() }
        }
    }

    @Test fun completedTaskMustContainText() {
        val task = A2ATask("task", A2ATaskStatus(A2ATaskState.COMPLETED))
        assertThrows(IllegalStateException::class.java) { task.participantReply() }
    }
}
