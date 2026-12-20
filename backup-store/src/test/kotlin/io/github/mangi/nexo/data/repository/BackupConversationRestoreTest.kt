package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.ConversationBranchSetupEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupConversationRestoreTest {
    private val setup = ConversationBranchSetupEntity(
        conversationId = "chat", setupId = "previous", projectId = "project",
        createdAt = 1L, completedAt = 2L, completionMode = "current_settings", errorCode = "old",
    )

    @Test
    fun skippedInheritanceStaysCompleteWithFreshReceipt() {
        val restored = setup.forRestore()
        assertNotEquals(setup.setupId, restored.setupId)
        assertEquals(setup.copy(setupId = restored.setupId, errorCode = null), restored)
    }

    @Test
    fun ordinaryCompletionCannotReusePriorReceiptOrError() {
        val restored = setup.copy(completionMode = "inherited").forRestore()
        assertNotEquals(setup.setupId, restored.setupId)
        assertNull(restored.completedAt)
        assertNull(restored.completionMode)
        assertNull(restored.errorCode)
        assertEquals(setup.projectId, restored.projectId)
    }
}
