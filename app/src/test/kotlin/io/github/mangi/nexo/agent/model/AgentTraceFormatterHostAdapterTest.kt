package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.subagent.SubagentActivitySnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTraceFormatterHostAdapterTest {
    @Test
    fun subagentDisplayCommandSerializesCurrentSnapshotFieldsAndIgnoresUnknownArguments() {
        val call = AgentToolProtocol.ToolCall(
            id = "subagent-call",
            name = "subagent",
            argumentsJson = JSONObject()
                .put("resume", "subagent-42")
                .put("subagent_type", "research")
                .put("description", "核对本地资料")
                .put("prompt", "只检查本地资料")
                .put("access_token", "private-token-marker")
                .toString(),
        )

        val serialized = requireNotNull(AgentTraceFormatter().displayCommand(call))
        val snapshot = JSONObject(serialized)

        assertEquals(
            setOf(
                "subagentId",
                "subagentType",
                "description",
                "prompt",
                "model",
                "provider",
                "modelSource",
                "reasoningEffort",
                "reasoningSource",
                "toolsSummary",
                "maxToolCalls",
                "fallbackReason",
                "resumed",
                "status",
                "currentAction",
                "steps",
                "output",
                "error",
            ),
            snapshot.keys().asSequence().toSet(),
        )
        assertEquals("subagent-42", snapshot.getString("subagentId"))
        assertEquals("research", snapshot.getString("subagentType"))
        assertEquals("核对本地资料", snapshot.getString("description"))
        assertEquals("只检查本地资料", snapshot.getString("prompt"))
        assertEquals(SubagentActivitySnapshot.STATUS_RUNNING, snapshot.getString("status"))
        assertTrue(snapshot.getBoolean("resumed"))
        assertEquals("", snapshot.getString("model"))
        assertEquals(JSONObject.NULL, snapshot.get("maxToolCalls"))
        assertEquals(0, snapshot.getJSONArray("steps").length())
        assertEquals("正在启动…", snapshot.getString("currentAction"))
        assertFalse(serialized.contains("private-token-marker"))
    }

    @Test
    fun phoneAndPersonalSearchCatalogTitlesReachSafeUserVisibleSummaries() {
        val formatter = AgentTraceFormatter()
        val privateMarkers = listOf("private-password-marker", "private-token-marker", "private-phone-marker")

        val phoneSummary = formatter.summarizeArguments(
            AgentToolProtocol.ToolCall(
                id = "phone-call",
                name = "set_flashlight",
                argumentsJson = JSONObject()
                    .put("enabled", true)
                    .put("password", privateMarkers[0])
                    .put("access_token", privateMarkers[1])
                    .put("phone_number", privateMarkers[2])
                    .toString(),
            ),
        )
        assertEquals("设置手电筒", phoneSummary)

        val personalSearchSummary = formatter.summarizeArguments(
            AgentToolProtocol.ToolCall(
                id = "personal-search-call",
                name = "search_bills",
                argumentsJson = JSONObject()
                    .put("query", "超市")
                    .put("merchant", privateMarkers[0])
                    .put("access_token", privateMarkers[1])
                    .put("phone_number", privateMarkers[2])
                    .toString(),
            ),
        )
        assertEquals("查询账单 · 超市", personalSearchSummary)

        privateMarkers.forEach { marker ->
            assertFalse("phone summary leaked $marker", phoneSummary.contains(marker))
            assertFalse("personal search summary leaked $marker", personalSearchSummary.contains(marker))
        }
    }
}



