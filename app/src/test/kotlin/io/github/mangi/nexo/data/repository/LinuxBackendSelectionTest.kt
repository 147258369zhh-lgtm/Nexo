package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Test

class LinuxBackendSelectionTest {
    @Test fun rootRevocationSelectsProotRegardlessOfOldEnvironments() {
        assertEquals(LinuxExecutionBackend.PROOT, LinuxEnvironmentSettingsRepository.resolveBackend(false))
        assertEquals(LinuxExecutionBackend.PROOT, LinuxEnvironmentSettingsRepository.resolveBackend(false, requireRootless = true))
    }

    @Test fun rootGrantSelectsChrootRegardlessOfOldEnvironments() {
        assertEquals(LinuxExecutionBackend.CHROOT, LinuxEnvironmentSettingsRepository.resolveBackend(true))
    }

    @Test fun explicitOrdinaryModeNeverEscalatesOnRootDevices() {
        assertEquals(LinuxExecutionBackend.PROOT, LinuxEnvironmentSettingsRepository.resolveBackend(true, requireRootless = true))
        assertEquals(LinuxExecutionBackend.CHROOT, LinuxEnvironmentSettingsRepository.resolveBackend(true, requireRootless = false))
    }
}
