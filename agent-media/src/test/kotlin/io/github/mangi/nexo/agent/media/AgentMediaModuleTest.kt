package io.github.mangi.nexo.agent.media

import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMediaModuleTest {
    @Test
    fun imageCodecLimitIsPositive() {
        assertTrue(configuredAgentImageByteLimit() > 0)
    }
}
