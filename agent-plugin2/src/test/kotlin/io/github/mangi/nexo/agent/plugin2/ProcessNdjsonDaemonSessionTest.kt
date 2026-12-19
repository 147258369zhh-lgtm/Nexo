package io.github.mangi.nexo.agent.plugin2

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProcessNdjsonDaemonSessionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun launcherAndTerminationUseTheOwnedProcessGroup() {
        val ownerFile = File(temp.root, "daemon.owner")
        val launcher = ProcessNdjsonDaemonSession.buildProcessGroupLauncher("echo hi", ownerFile, "tok123")
        assertTrue(launcher.contains("setsid -w") && launcher.contains("exec sh -c"))
        val killer = ProcessNdjsonDaemonSession.buildTerminationScript(4321L, true, setOf(4321L), "tok123")
        assertTrue(killer.contains("kill -TERM -4321") && killer.contains("kill -KILL -4321") && killer.contains("kill_tree"))
    }
}
