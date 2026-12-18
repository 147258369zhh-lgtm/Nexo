package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_KIND
import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.mangi.nexo.agent.prompt.PROMPT_KIND_DEPTH
import io.github.mangi.nexo.agent.prompt.PROMPT_KIND_DIALOGUE
import io.github.mangi.nexo.agent.prompt.PROMPT_KIND_POST_HISTORY
import io.github.mangi.nexo.agent.prompt.PROMPT_KIND_PREFILL
import io.github.mangi.nexo.agent.prompt.PromptBlockRole
import io.github.mangi.nexo.agent.prompt.PromptDialogueTurn
import io.github.mangi.nexo.agent.prompt.ResolvedDepthInjection
import io.github.mangi.nexo.agent.prompt.ResolvedDialoguePair
import io.github.mangi.nexo.agent.prompt.ResolvedPostHistoryItem
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.prompt.TestPromptModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptConversationBuilderTest {

    @Test
    fun ordinaryRequestPlacesDialoguePairsBeforeHistoryAndFormatsCurrentUserMessage() {
        val history = listOf(
            ConversationMessage(role = "user", content = "历史问题", messageId = "user-1"),
            ConversationMessage(role = "assistant", content = "历史回答", messageId = "assistant-1"),
        )
        val originalHistory = history.toList()
        val injection = ResolvedPromptInjection(
            dialoguePairs = listOf(
                ResolvedDialoguePair(
                    listOf(
                        PromptDialogueTurn("user", " 示例问题 "),
                        PromptDialogueTurn("assistant", " 示例回答 "),
                    ),
                ),
            ),
            userPrefixText = "前缀",
            userSuffixText = "后缀",
            rawModeActive = true,
        )

        val result = build(history, "本轮问题", injection)

        assertEquals(1, result.systemCount)
        assertEquals(
            listOf(
                "示例问题",
                "示例回答",
                "历史问题",
                "历史回答",
                "前缀\n\n本轮问题\n\n后缀",
            ),
            conversationalMessages(result.messages, result.systemCount).map { it.getString("content") },
        )
        val dialogueMessages = conversationalMessages(result.messages, result.systemCount).take(2)
        assertEquals(listOf("user", "assistant"), dialogueMessages.map { it.getString("role") })
        dialogueMessages.forEach { message ->
            assertTrue(message.getBoolean(PROMPT_INJECTION_MARKER))
            assertEquals(PROMPT_KIND_DIALOGUE, message.getString(PROMPT_INJECTION_KIND))
        }
        assertEquals(originalHistory, history)
    }

    @Test
    fun depthMessagesAreInsertedAroundHistoryAndPostHistoryAndPrefillKeepTheirOrder() {
        val history = listOf(
            ConversationMessage(role = "user", content = "历史问题"),
            ConversationMessage(role = "assistant", content = "历史回答"),
        )
        val originalHistory = history.toList()
        val injection = ResolvedPromptInjection(
            depthInjections = listOf(
                ResolvedDepthInjection(depth = 1, content = "靠近本轮", role = PromptBlockRole.ASSISTANT),
                ResolvedDepthInjection(depth = 3, content = "较早位置", role = PromptBlockRole.DEVELOPER),
            ),
            postHistoryItems = listOf(
                ResolvedPostHistoryItem("后置一", PromptBlockRole.SYSTEM),
                ResolvedPostHistoryItem("后置二", PromptBlockRole.USER),
            ),
            assistantPrefillText = "续写起点",
            rawModeActive = true,
        )

        val result = build(history, "本轮问题", injection)
        val conversation = conversationalMessages(result.messages, result.systemCount)

        assertEquals(
            listOf("较早位置", "历史问题", "历史回答", "靠近本轮", "本轮问题", "后置一", "后置二", "续写起点"),
            conversation.map { it.getString("content") },
        )
        assertEquals(
            listOf("developer", "user", "assistant", "assistant", "user", "system", "user", "assistant"),
            conversation.map { it.getString("role") },
        )
        assertEquals(
            listOf(
                PROMPT_KIND_DEPTH,
                null,
                null,
                PROMPT_KIND_DEPTH,
                null,
                PROMPT_KIND_POST_HISTORY,
                PROMPT_KIND_POST_HISTORY,
                PROMPT_KIND_PREFILL,
            ),
            conversation.map { it.optString(PROMPT_INJECTION_KIND).takeIf(String::isNotEmpty) },
        )
        assertTrue(conversation[0].getBoolean(PROMPT_INJECTION_MARKER))
        assertTrue(conversation[3].getBoolean(PROMPT_INJECTION_MARKER))
        assertTrue(conversation[5].getBoolean(PROMPT_INJECTION_MARKER))
        assertTrue(conversation[6].getBoolean(PROMPT_INJECTION_MARKER))
        assertTrue(conversation[7].getBoolean(PROMPT_INJECTION_MARKER))
        assertEquals(originalHistory, history)
    }

    @Test
    fun resumeRequestKeepsHistoryAndPromptButSkipsTransientInjectionMessages() {
        val history = listOf(
            ConversationMessage(role = "user", content = "待续历史", messageId = "user-resume"),
            ConversationMessage(role = "assistant", content = "工具执行前的消息", messageId = "assistant-resume"),
        )
        val originalHistory = history.toList()
        val injection = ResolvedPromptInjection(
            dialoguePairs = listOf(
                ResolvedDialoguePair(listOf(PromptDialogueTurn("user", "不应插入示例"))),
            ),
            depthInjections = listOf(ResolvedDepthInjection(depth = 0, content = "不应插入深度")),
            postHistoryItems = listOf(ResolvedPostHistoryItem("不应插入后置")),
            assistantPrefillText = "不应插入预填",
            userPrefixText = "不应更改前缀",
            userSuffixText = "不应更改后缀",
        )

        val result = build(history, "  原始工具结果  ", injection, resumeToolResult = true)
        val conversation = conversationalMessages(result.messages, result.systemCount)

        assertEquals(
            listOf("待续历史", "工具执行前的消息", "  原始工具结果  "),
            conversation.map { it.getString("content") },
        )
        assertFalse(conversation.any { it.optBoolean(PROMPT_INJECTION_MARKER) })
        assertEquals(originalHistory, history)
    }

    private fun build(
        history: List<ConversationMessage>,
        prompt: String,
        injection: ResolvedPromptInjection,
        resumeToolResult: Boolean = false,
    ): PromptInitialMessages = PromptConversationBuilder.buildInitialMessages(
        config = TestPromptModel("provider", "model", "base system prompt", supportsTools = false),
        prompt = prompt,
        images = emptyList(),
        history = history,
        skillPrompt = PromptSkillProvider.EMPTY,
        promptInjection = injection,
        resumeToolResult = resumeToolResult,
        simpleChat = true,
    )

    private fun conversationalMessages(messages: JSONArray, systemCount: Int): List<JSONObject> =
        (systemCount until messages.length()).map(messages::getJSONObject)
}
