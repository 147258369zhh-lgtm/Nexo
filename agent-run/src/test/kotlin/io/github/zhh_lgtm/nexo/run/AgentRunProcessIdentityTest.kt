package io.github.zhh_lgtm.nexo.run

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRunProcessIdentityTest {
    @Test
    fun processIdentityIsAStableUuidWithinTheProcess() {
        val id = AgentRunProcessIdentity.id

        assertEquals(id, AgentRunProcessIdentity.id)
        assertEquals(id, UUID.fromString(id).toString())
    }
}
