package io.github.mangi.nexo.agent.terminal

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellLauncherExitCodeTest {
    @Test
    fun managedCommandSavesAndReturnsTheSameStatus() {
        val launcher = ShellProcessSupervisor().buildTrackedShellLauncher(
            ownershipFile = File("nexo-test.owner"),
            ownershipToken = "test-token",
            command = "readlink -f -- /missing/parent/file",
            identity = "user",
            environment = TerminalEnvironment.ANDROID,
            linuxRootfsPath = null,
        )
        assertTrue(launcher.contains("\nnexo_status=\$?\nwait\nexit \"\$nexo_status\""))
    }
}
