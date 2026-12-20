package io.github.mangi.nexo.agent.runtime

import org.junit.Assert.assertThrows
import org.junit.Test

class StagingCapacityTest {
    @Test fun largeAvailableCapacityNeverWrapsAt32Bits() {
        val gib = 1024L * 1024 * 1024
        AgentRuntimeImageTransfer.checkStagingCapacity(255 * gib, 3 * gib)
        assertThrows(AgentRuntimeImageTransfer.ImageTransferException::class.java) {
            AgentRuntimeImageTransfer.checkStagingCapacity(4 * gib, 4 * gib - 1)
        }
        assertThrows(AgentRuntimeImageTransfer.ImageTransferException::class.java) {
            AgentRuntimeImageTransfer.checkStagingCapacity(Long.MAX_VALUE, Long.MAX_VALUE)
        }
    }
}
