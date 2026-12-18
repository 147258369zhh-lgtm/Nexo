package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelFileProgressEvidenceTest {
    @Test fun onlySuccessfulStatFileResultsBecomeProgressEvidence() {
        val call = AgentToolProtocol.ToolCall("id", "stat_file", """{"path":"/workspace/a","revision":"r1"}""")
        val result = AgentToolProtocol.ToolResult("""{"ok":true,"file":{"path":"/workspace/a","revision":"r1"}}""")
        val evidence = ModelFileProgressEvidence.fromToolResult(call, result)
        assertEquals("/workspace/a", evidence?.path)
        assertEquals("r1", evidence?.revision)
        assertNull(ModelFileProgressEvidence.fromToolResult(call, AgentToolProtocol.ToolResult("""{"ok":false}""")))
        assertNull(ModelFileProgressEvidence.fromToolResult(call.copy(name = "read_file"), result))
    }
}
