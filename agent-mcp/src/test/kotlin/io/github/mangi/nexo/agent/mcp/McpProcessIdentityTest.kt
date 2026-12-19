package io.github.mangi.nexo.agent.mcp

import org.junit.Assert.*
import org.junit.Test

class McpProcessIdentityTest {
    @Test fun distinguishesRecycledPidsFromReparentedChildren() {
        val stat = "824 (a ) b) S 64 " + "0 ".repeat(17) + "1956 0 0"
        val identity = requireNotNull(McpProcessIdentity.parse(stat))
        assertEquals(McpProcessIdentity(824, 64, 1956), identity)
        assertTrue(identity.matches(identity.copy(parent = 1)))
        assertFalse(identity.matches(identity.copy(startTicks = 2000)))
        assertFalse(identity.matches(identity.copy(pid = 825)))
        assertFalse(identity.matches(null))
    }

    @Test fun ignoresLegacyTruncatedAndSystemPidRecords() {
        assertNull(McpProcessIdentity.parse("1234"))
        assertNull(McpProcessIdentity.parse("1234 (shell) S 8 0"))
        assertNull(McpProcessIdentity.parse("1 (init) S 0 " + "0 ".repeat(20)))
    }
}
