package io.github.mangi.nexo.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class LinuxBackendSwitchMessageTest {
    @Test fun sharedRootSwitchUsesDisplayNames() {
        assertEquals("已切换至 PRoot", backendSwitchMessage(LinuxExecutionBackend.PROOT))
        assertEquals("已切换至 Root Chroot", backendSwitchMessage(LinuxExecutionBackend.CHROOT))
    }
}
