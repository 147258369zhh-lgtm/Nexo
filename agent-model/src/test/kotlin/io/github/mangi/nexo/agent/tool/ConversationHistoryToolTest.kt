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
        val tool = ConversationHistoryReader({ local }, { privateReads++ }) { listOf(restricted, visible) }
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
        val tool = ConversationHistoryReader { loads++; listOf(message) }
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
        val tool = ConversationHistoryReader { listOf(
            ConversationMessage("user", "旧请求"),
            ConversationMessage("tool", "关键标识 FileABC"),
        ) }
        val result = JSONObject(tool.execute(AgentToolProtocol.ToolCall("c", "conversation_history", """{"query":"fileabc"}""")).content)
        assertEquals(1, result.getJSONArray("entries").length())
        assertEquals(1, result.getJSONArray("entries").getJSONObject(0).getInt("message_index"))
    }

    @Test fun cursorNeverAdoptsPrivateEntriesAddedToALivePublicTranscript() = runBlocking {
        val live = mutableListOf(ConversationMessage("user", "public".repeat(90)))
        val tool = ConversationHistoryReader { live }
        val request = AgentToolProtocol.ToolCall("call", "conversation_history", """{"max_chars":256}""")
        val page = JSONObject(tool.execute(request).content)
        live += ConversationMessage("user", "PRIVATE", onDeviceOnly = true)
        val cursor = JSONObject().put("message_index", page.getInt("next_message_index"))
            .put("offset", page.getInt("next_offset"))
        val next = JSONObject(tool.execute(request.copy(argumentsJson = cursor.toString())).content)
        assertEquals(1, next.getInt("total_messages"))
        assertFalse(next.toString().contains("PRIVATE"))
    }

    @Test fun losingLocalAccessDuringLoadDiscardsThePrivateProjection() = runBlocking {
        var allowed = true
        val tool = ConversationHistoryReader({ allowed }, { error("private access was revoked") }) {
            allowed = false
            listOf(ConversationMessage("user", "PRIVATE", onDeviceOnly = true))
        }
        val result = tool.execute(AgentToolProtocol.ToolCall("read", "conversation_history", "{}"))
        assertEquals(0, JSONObject(result.content).getInt("total_messages"))
    }

    @Test fun callerCannotStartInsideASurrogatePair() {
        val message = ConversationMessage("user", "😀")
        val text = AgentConversationCodec.toJsonObject(message).toString()
        val offset = text.indexOf("😀") + 1
        assertTrue(offset > 0)
        val tool = ConversationHistoryReader { listOf(message) }
        val request = AgentToolProtocol.ToolCall("call", "conversation_history", JSONObject().put("offset", offset).toString())
        assertThrows(IllegalArgumentException::class.java) { runBlocking { tool.execute(request) } }
    }
}
