package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.application.api.ReplayDecision
import io.github.zhh_lgtm.nexo.application.api.ReplayVerdict
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentToolBatchRecoveryTest {
    @Test fun onlyUnansweredCallsGetRecoveryReceiptsBeforeTheNextMessage() {
        val names = listOf("done", "read", "check", "unknown", "destructive")
        val calls = JSONArray(names.map { name ->
            JSONObject().put("id", name).put("function", JSONObject().put("name", name))
        })
        val assistant = ConversationMessage("assistant", toolCallsJson = calls.toString())
        val done = ConversationMessage("tool", "original", toolCallId = "done")
        val user = ConversationMessage("user", "next")
        val seen = mutableListOf<String>()
        val result = AgentToolBatchRecovery.completeInterrupted(listOf(assistant, done, user)) { name ->
            seen += name
            when (name) {
                "read" -> ReplayVerdict(ReplayDecision.RESUME_AUTOMATIC, "ok", "")
                "check" -> ReplayVerdict(ReplayDecision.VERIFY_THEN_RESUME, "verify", "", "stat_file")
                "unknown" -> ReplayVerdict(ReplayDecision.REQUIRE_USER, "REPLAY_UNKNOWN_TOOL", "")
                "destructive" -> ReplayVerdict(ReplayDecision.NEVER, "blocked", "")
                else -> error("already completed")
            }
        }
        assertEquals(names.drop(1), seen)
        assertEquals(listOf(assistant, done), result.take(2))
        assertEquals(user, result.last())
        assertEquals(names, result.filter { it.role == "tool" }.map { it.toolCallId })
        assertEquals(listOf("REPLAY_SAFE", "VERIFY_FIRST", "UNKNOWN_TOOL", "NEVER_REPLAY"),
            result.subList(2, 6).map { JSONObject(it.content).getString("code").removePrefix("TOOL_INTERRUPTED_") })
        assertEquals("stat_file", JSONObject(result[3].content).getString("verifier"))
        assertEquals(result, AgentToolBatchRecovery.completeInterrupted(result) { error("already closed") })
    }
}
