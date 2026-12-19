package io.github.zhh_lgtm.nexo.toolpermissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolBoundaryCodecTest {
    @Test fun malformedRulesCanNeverBecomeUnrestricted() {
        for (raw in listOf(
            """{"version":1,"allowed":"*","denied":[]}""",
            """{"version":1,"allowed":false,"denied":[]}""",
            """{"version":1,"allowed":{},"denied":[]}""",
            """{"version":1,"allowed":["*",42],"denied":[]}""",
            """{"version":1,"allowed":null,"denied":[null]}""",
            """{"version":1,"allowed":null}""",
            """{"version":1,"allowed":null,"denied":false}""",
            """{"version":1.5,"denied":[]}""",
        )) {
            val policy = ToolBoundaryCodec.decode(raw)
            assertEquals(emptyList<String>(), policy.allowedTools)
            assertFalse(policy.isAllowed("read_file"))
        }
    }

    @Test fun missingAndNullListsKeepTheLegacyMeaningAndExplicitListsRoundTrip() {
        for (raw in listOf(
            """{"version":1,"denied":["terminal*"]}""",
            """{"version":1,"allowed":null,"denied":["terminal*"]}""",
        )) {
            val policy = ToolBoundaryCodec.decode(raw)
            assertTrue(policy.isAllowed("read_file"))
            assertFalse(policy.isAllowed("terminal"))
        }
        for (policy in listOf(
            AgentToolPolicy(), AgentToolPolicy(emptyList()), AgentToolPolicy(listOf("mcp_*"), listOf("mcp_admin*")),
        )) assertEquals(policy, ToolBoundaryCodec.decode(ToolBoundaryCodec.encode(policy)))
    }
}
