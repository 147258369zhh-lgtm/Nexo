package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.RunLifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRunHistoryTest {
    private val entries = listOf(ConversationMessage("user", "private", onDeviceOnly = true))
    private val snapshot = AgentContextSnapshot(operationId = "test", messages = entries)

    private fun history(
        owner: RunLifecycle, embedded: Boolean = false, compact: Boolean = false,
        rewrite: Boolean = false, resume: Boolean = false,
    ) = ModelRunHistory(entries, embedded, owner, { null }, compact, rewrite, resume, ChatHistoryPrivacy::project)

    @Test fun cloudProjectionCannotPersistOffsetsOrDriveHistoryDependentOperations() {
        val owner = RunLifecycle()
        val projected = history(owner)
        assertTrue(projected.messages.isEmpty())
        assertNull(projected.durableSnapshot(snapshot))
        for (operation in listOf("compact", "rewrite", "resume")) {
            val failure = assertThrows(AgentModelFailure::class.java) {
                history(owner, compact = operation == "compact", rewrite = operation == "rewrite", resume = operation == "resume")
            }
            assertEquals("PRIVATE_HISTORY_REQUIRES_LOCAL_MODEL", failure.code)
        }
    }

    @Test fun embeddedProjectionKeepsOffsetsAndRequiresDeviceButRewriteNeverPersists() {
        val owner = RunLifecycle()
        val projected = history(owner, embedded = true)
        assertTrue(owner.isOnDeviceOnly)
        assertSame(snapshot, projected.durableSnapshot(snapshot))
        assertNull(history(owner, embedded = true, rewrite = true).durableSnapshot(snapshot))
    }
}
