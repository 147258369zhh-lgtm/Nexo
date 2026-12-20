package io.github.mangi.nexo.agent.subagent

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.model.ChatHistoryPrivacy
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SubagentSqlitePersistenceTest {
    private lateinit var context: Context
    private lateinit var storage: SubagentSqlitePersistence

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("subagent-sessions.db")
        storage = SubagentSqlitePersistence(context)
    }

    @After
    fun tearDown() {
        storage.close()
        context.deleteDatabase("subagent-sessions.db")
    }

    @Test
    fun closedDatabaseRestoresPolicyHistoryAndPrivacyWithinItsConversation() {
        val profile = SubagentProfile.CODER.withRequestedTools(listOf("read_file"))
        val history = listOf(
            ConversationMessage(role = "user", content = "local request", historyRunId = "local", onDeviceOnly = true),
            ConversationMessage(role = "tool", content = "private result", historyRunId = "local", boundarySensitive = true),
            ConversationMessage(role = "user", content = "public request", historyRunId = "public", onDeviceOnly = false),
            ConversationMessage(role = "assistant", content = "public result", historyRunId = "public", onDeviceOnly = false),
        )
        storage.save("conversation-a", SubagentSessionStore.Entry("child", profile, history))
        storage.close()
        storage = SubagentSqlitePersistence(context)

        val restored = requireNotNull(storage.load("conversation-a", "child"))
        assertEquals(history, restored.history)
        assertFalse(restored.running.get())
        assertTrue(restored.profile.isToolAllowed("read_file"))
        assertFalse(restored.profile.isToolAllowed("write_file"))
        assertNull(storage.load("conversation-b", "child"))
        assertEquals(history.takeLast(2), ChatHistoryPrivacy.cloudHistory(restored.history))
        assertEquals(true, restored.history[1].boundarySensitive)
    }

    @Test
    fun registeredSecretsAreRedactedBeforePersistence() {
        val vault = OtpPlaceholderVault.Default
        vault.registerDisplaySecret("subagent-persistence-test", "829104")
        try {
            val profile = SubagentProfile.EXPLORE.copy(roleInstruction = "secret 829104")
            val history = listOf(ConversationMessage(role = "user", content = "code 829104"))
            storage.save("conversation", SubagentSessionStore.Entry("child", profile, history))
            storage.close()
            storage = SubagentSqlitePersistence(context)
            val restored = requireNotNull(storage.load("conversation", "child"))
            assertFalse(restored.profile.roleInstruction.contains("829104"))
            assertFalse(restored.history.single().content.contains("829104"))
        } finally {
            vault.clearRun("subagent-persistence-test")
        }
    }

    @Test
    fun storageBoundsSessionsPerConversationAndConversationCount() {
        for (index in 0..16) {
            storage.save("same", SubagentSessionStore.Entry("child-$index", SubagentProfile.EXPLORE))
        }
        assertNull(storage.load("same", "child-0"))
        assertTrue(storage.load("same", "child-16") != null)
        for (index in 0..15) {
            storage.save("conversation-$index", SubagentSessionStore.Entry("child", SubagentProfile.EXPLORE))
        }
        assertNull(storage.load("same", "child-16"))
        assertTrue(storage.load("conversation-15", "child") != null)
    }
}
