package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConversationHistoryToolTest {
    @Test fun privateCursorAndSearchCannotExposeEntriesAfterSwitchingToCloud() = runBlocking {
        val restricted = ConversationMessage("user", "PRIVATE".repeat(150), onDeviceOnly = true)
        val visible = ConversationMessage("user", "PUBLIC".repeat(150), onDeviceOnly = false)
        var local = true
        var privateReads = 0
        val tool = ConversationHistoryTool({ local }, { privateReads++ }) { listOf(restricted, visible) }
        suspend fun read(args: JSONObject) = JSONObject(tool.execute(AgentToolProtocol.ToolCall("r", "conversation_history", args.toString())).content)
        val first = read(JSONObject().put("max_chars", 256))
        assertTrue(first.toString().contains("PRIVATE"))
        assertEquals(2, first.getInt("total_messages"))
        local = false
        val next = read(JSONObject().put("message_index", first.getInt("next_message_index")).put("offset", first.getInt("next_offset")))
        assertEquals(1, next.getInt("total_messages"))
        assertTrue(next.toString().contains("PUBLIC"))
        assertFalse(next.toString().contains("PRIVATE"))
        assertEquals(0, read(JSONObject().put("query", "PRIVATE")).getJSONArray("entries").length())
        assertEquals(1, privateReads)
    }

    @Test fun pagesReconstructEveryCharacterOfLargeMessage() = runBlocking {
        val message = ConversationMessage("assistant", "事实😀".repeat(15_000))
        var loads = 0
        val tool = ConversationHistoryTool { loads++; listOf(message) }
        val rebuilt = StringBuilder()
        var index = 0
        var offset = 0
        do {
            val result = JSONObject(tool.execute(AgentToolProtocol.ToolCall("call", "conversation_history",
                JSONObject().put("message_index", index).put("offset", offset).put("max_chars", 8000).toString())).content)
            val entries = result.getJSONArray("entries")
            for (i in 0 until entries.length()) rebuilt.append(entries.getJSONObject(i).getString("text"))
            index = result.getInt("next_message_index")
            offset = result.getInt("next_offset")
        } while (result.getBoolean("has_more"))
        assertEquals(AgentConversationCodec.toJsonObject(message).toString(), rebuilt.toString())
        assertEquals(1, loads)
    }

    @Test fun searchReturnsOnlyMatchingCurrentSessionMessages() = runBlocking {
        val tool = ConversationHistoryTool { listOf(
            ConversationMessage("user", "旧请求"),
            ConversationMessage("tool", "关键标识 FileABC"),
        ) }
        val result = JSONObject(tool.execute(AgentToolProtocol.ToolCall("c", "conversation_history", """{"query":"fileabc"}""")).content)
        assertEquals(1, result.getJSONArray("entries").length())
        assertEquals(1, result.getJSONArray("entries").getJSONObject(0).getInt("message_index"))
    }
}
