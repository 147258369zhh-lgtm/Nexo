package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.ConversationMessage
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.After

class SubagentPersistenceTest {
    @After fun reset() = SubagentSessionStore.resetPersistenceForTest()

    @Test fun serializedSessionsRestoreProfilePolicyAndHistory() {
        val json = Json { ignoreUnknownKeys = true }
        val rows = mutableMapOf<Pair<String, String>, Pair<String, String>>()
        val storage = object : SubagentSessionStore.Persistence {
            override fun save(conversationKey: String, entry: SubagentSessionStore.Entry) {
                rows[conversationKey to entry.subagentId] =
                    json.encodeToString(SubagentProfile.serializer(), entry.profile) to
                    json.encodeToString(ListSerializer(ConversationMessage.serializer()), entry.history)
            }

            override fun load(conversationKey: String, subagentId: String): SubagentSessionStore.Entry? {
                val (profile, history) = rows[conversationKey to subagentId] ?: return null
                return SubagentSessionStore.Entry(
                    subagentId,
                    json.decodeFromString(SubagentProfile.serializer(), profile),
                    json.decodeFromString(ListSerializer(ConversationMessage.serializer()), history),
                )
            }
        }
        SubagentSessionStore.configurePersistence(storage)
        val profile = SubagentProfile.CODER.withRequestedTools(listOf("read_file"))
        val created = SubagentSessionStore.create("persistent-test", profile)
        val history = listOf(ConversationMessage(role = "user", content = "task"), ConversationMessage(role = "assistant", content = "result"))
        SubagentSessionStore.complete("persistent-test", created, history)
        val restored = requireNotNull(SubagentSessionStore.get("persistent-test", created.subagentId))
        assertEquals(history, restored.history)
        assertFalse(restored.profile.isToolAllowed("write_file"))
        assertNull(SubagentSessionStore.get("another-conversation", created.subagentId))
        val claimed = requireNotNull(SubagentSessionStore.resume("persistent-test", restored))
        assertNull(SubagentSessionStore.resume("persistent-test", restored))
        SubagentSessionStore.releaseRunning("persistent-test", claimed)
    }
}
