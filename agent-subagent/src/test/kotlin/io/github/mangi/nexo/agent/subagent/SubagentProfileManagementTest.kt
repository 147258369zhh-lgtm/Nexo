package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SubagentProfileManagementTest {
    @Test
    fun invalidInputAndBuiltinDeletionReturnExistingErrors() {
        fun execute(arguments: String) = JSONObject(executeSubagentProfileManagement(
            AgentToolProtocol.ToolCall("call", "subagent_profile", arguments),
        ).content)
        assertEquals("INVALID_ARGUMENTS", execute("invalid").getString("code"))
        assertEquals("INVALID_ARGUMENTS", execute("""{"action":"get"}""").getString("code"))
        assertEquals("BUILTIN_SUBAGENT_IMMUTABLE", execute("""{"action":"delete","name":"explore"}""").getString("code"))
    }
}
