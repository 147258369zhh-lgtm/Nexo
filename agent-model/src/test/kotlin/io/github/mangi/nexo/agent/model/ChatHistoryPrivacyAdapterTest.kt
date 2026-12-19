package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryPrivacyAdapterTest {
    @Test
    fun legacyRestrictedTextRemainsPrivateAndExplicitCloudChoiceTakesPrecedence() {
        val restricted = listOf(
            ConversationMessage("user", "请将这份内容仅在本机处理"),
            ConversationMessage("assistant", "本轮回答"),
        )
        assertTrue(ChatHistoryPrivacy.cloudHistory(restricted).isEmpty())

        val explicitlyCloud = restricted.mapIndexed { index, message ->
            message.copy(onDeviceOnly = if (index == 0) false else null)
        }
        assertEquals(explicitlyCloud, ChatHistoryPrivacy.cloudHistory(explicitlyCloud))
    }

    @Test
    fun journalRestoresPrivateRunMarkersToCheckpointMessages() {
        val checkpoint = listOf(
            ConversationMessage(
                "user", "原始请求", messageId = "user-turn", historyRunId = "run-1", onDeviceOnly = false,
            ),
            ConversationMessage(
                "assistant", "已完成的步骤", messageId = "assistant-turn", historyRunId = "run-1",
            ),
            ConversationMessage(
                "user", "下一轮", messageId = "user-next", historyRunId = "run-2", onDeviceOnly = false,
            ),
        )
        val journal = checkpoint + ConversationMessage(
            "user", "仅本机处理", messageId = "user-turn-supplement-1", historyRunId = "run-1",
            onDeviceOnly = true,
        )

        val restored = ChatHistoryPrivacy.restoreFromJournal(checkpoint, journal)

        assertEquals(listOf(true, true, false), restored.map { it.onDeviceOnly })
    }

    @Test
    fun journalRestoresByMessageIdAndAnonymousSummaryIdentity() {
        val checkpoint = listOf(
            ConversationMessage("user", "旧请求", messageId = "user-turn", onDeviceOnly = false),
            ConversationMessage(
                "assistant", "执行步骤", messageId = "assistant-turn", historyRunId = "run-1",
            ),
            ConversationMessage("assistant", "匿名本地摘要", contextSummary = true),
            ConversationMessage(
                "user", "新请求", messageId = "user-next", historyRunId = "run-2", onDeviceOnly = false,
            ),
        )
        val journal = checkpoint + ConversationMessage(
            "user", "仅本机处理", messageId = "user-turn-supplement-1", historyRunId = "run-1",
            onDeviceOnly = true,
        )

        val restored = ChatHistoryPrivacy.restoreFromJournal(checkpoint, journal)

        assertEquals(listOf(true, true, true, false), restored.map { it.onDeviceOnly })
    }
}
