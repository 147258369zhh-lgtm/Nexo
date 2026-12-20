package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.core.AgentLogger
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DetachedTaskSupervisorDaemonEnvAndLimitsTest {

    @Test
    fun concurrentStartsReserveCapacityUntilPublicationAndReleaseOnFailure() {
        val gate = DetachedTaskAdmission()
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val failure = DaemonStartResult.Failed("START_FAILED", "failed")
        try {
            val first = pool.submit<DaemonStartResult> {
                gate.start(1, { 0 }) {
                    entered.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    failure
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val rejected = gate.start(1, { 0 }) { error("over quota") }
            assertEquals("MAX_TASKS_REACHED", (rejected as DaemonStartResult.Failed).code)
            finish.countDown()
            assertEquals(failure, first.get(5, TimeUnit.SECONDS))
            assertEquals(failure, gate.start(1, { 0 }) { failure })
            assertTrue(gate.start(1, { 1 }) { error("already running") } is DaemonStartResult.Failed)
        } finally {
            finish.countDown()
            pool.shutdownNow()
        }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    @Test
    fun linuxExecutionLimitsOmitsCpuUlimitForDaemonsWhileProtectingOneShotCommands() {
        val limits = LinuxExecutionLimits(cpuSeconds = 300, memoryMb = 4096, maxShells = 4)

        val oneShot = limits.command("python3 server.py", forDaemon = false)
        assertTrue("One-shot commands must remain protected by ulimit -t", oneShot.contains("ulimit -t 300"))
        assertTrue(oneShot.contains("python3 server.py"))

        val daemon = limits.command("python3 server.py", forDaemon = true)
        assertFalse("Daemons must NOT be wrapped in ulimit -t", daemon.contains("ulimit -t"))
        assertEqualsTrim("python3 server.py", daemon)
    }

    @Test
    fun shellProcessSupervisorHonorsForDaemonFlagAndInjectsCliEnv() {
        val rootfs = tempFolder.newFolder("ubuntu-rootfs")
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("version=24.04.5\n")
        val limits = LinuxExecutionLimits(cpuSeconds = 300)
        val supervisor = ShellProcessSupervisor(
            workspacePath = tempFolder.root.absolutePath,
            linuxLimits = limits,
        )
        val cliEnv = mapOf(
            "NEXO_CLI_URL" to "http://127.0.0.1:41234",
            "NEXO_CLI_TOKEN" to "tok-daemon-abc",
            "NEXO_OPENAI_BASE_URL" to "http://127.0.0.1:41234/v1",
            "NEXO_OPENAI_API_KEY" to "tok-daemon-abc",
        )

        val oneShotPayload = supervisor.buildLinuxPayload(
            rootfsPath = rootfs.absolutePath,
            command = "echo hi",
            linuxBackend = LinuxExecutionBackend.CHROOT,
            extraEnv = cliEnv,
            forDaemon = false,
        )
        assertTrue(oneShotPayload.contains("ulimit -t 300"))
        assertTrue(oneShotPayload.contains("NEXO_CLI_URL=http://127.0.0.1:41234"))

        val daemonPayload = supervisor.buildLinuxPayload(
            rootfsPath = rootfs.absolutePath,
            command = "python3 -m http.server 8080",
            linuxBackend = LinuxExecutionBackend.CHROOT,
            extraEnv = cliEnv,
            forDaemon = true,
        )
        assertFalse("Chroot daemon payload must omit ulimit -t", daemonPayload.contains("ulimit -t"))
        assertTrue(daemonPayload.contains("NEXO_CLI_URL=http://127.0.0.1:41234"))
        assertTrue(daemonPayload.contains("read -r NEXO_CLI_TOKEN"))
        assertFalse(daemonPayload.contains("tok-daemon-abc"))
        assertTrue(daemonPayload.contains("NEXO_OPENAI_BASE_URL=http://127.0.0.1:41234/v1"))
        assertTrue(daemonPayload.contains("read -r NEXO_OPENAI_API_KEY"))
        assertFalse(daemonPayload.contains("tok-daemon-abc"))
    }

    @Test
    fun detachedTaskSupervisorInjectsSafeScopedCliEnvIntoUserProotAndRootRawDaemonsWithoutCpuKill() {
        val rootfs = tempFolder.newFolder("ubuntu-rootfs")
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("version=24.04.5\n")
        val fakeNativeDir = tempFolder.newFolder("native")
        File(fakeNativeDir, "libproot_exec.so").writeText("bin")
        File(fakeNativeDir, "libproot_loader.so").writeText("bin")
        val posixWorkspace = "/data/user/0/io.github.zhh_lgtm.nexo/files/workspace"

        val limits = LinuxExecutionLimits(cpuSeconds = 300)
        val injectedIds = mutableListOf<String?>()
        val supervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = File(tempFolder.root, "daemons.json"),
            linuxRootfsPath = rootfs.absolutePath,
            workspacePath = posixWorkspace,
            linuxLimits = limits,
            linuxBackend = LinuxExecutionBackend.PROOT,
            cliEnvProvider = { daemonId ->
                injectedIds += daemonId
                mapOf(
                    "NEXO_CLI_URL" to "http://127.0.0.1:45555",
                    "NEXO_CLI_TOKEN" to "scoped-daemon-token",
                    "NEXO_OPENAI_BASE_URL" to "http://127.0.0.1:45555/v1",
                    "NEXO_OPENAI_API_KEY" to "scoped-daemon-token",
                    "LD_PRELOAD" to "/evil.so",
                    "PROOT_LOADER" to "/evil",
                )
            },
        )

        val safeEnv = supervisor.resolveSafeDaemonCliEnv("dm_abc12345")
        assertTrue("dm_abc12345" in injectedIds)
        assertTrue(safeEnv.containsKey("NEXO_CLI_URL"))
        assertTrue(safeEnv.containsKey("NEXO_CLI_TOKEN"))
        assertTrue(safeEnv.containsKey("NEXO_OPENAI_BASE_URL"))
        assertFalse("Forbidden env key must be filtered", safeEnv.containsKey("LD_PRELOAD"))
        assertFalse("Forbidden env key must be filtered", safeEnv.containsKey("PROOT_LOADER"))

        val prootPayload = supervisor.buildUserDaemonPayload(
            command = "uvicorn app:app --port 8000",
            cwd = "/workspace",
            environment = TerminalEnvironment.UBUNTU,
            workspace = posixWorkspace,
            cliEnv = safeEnv,
            prootAvailableOverride = true,
            prootNativeDirOverride = fakeNativeDir,
            inputsWorkspaceOverride = posixWorkspace,
        )
        assertNotNull(prootPayload)
        assertFalse("PRoot user daemon must NOT include ulimit -t", prootPayload!!.contains("ulimit -t"))
        assertTrue(prootPayload.contains("NEXO_CLI_URL=http://127.0.0.1:45555"))
        assertTrue(prootPayload.contains("read -r NEXO_CLI_TOKEN"))
        assertFalse(prootPayload.contains("scoped-daemon-token"))
        assertTrue(prootPayload.contains("NEXO_OPENAI_BASE_URL=http://127.0.0.1:45555/v1"))
        assertFalse(prootPayload.contains("/evil.so"))

        // Root Chroot raw daemon path
        val chrootSupervisor = DetachedTaskSupervisor(
            logger = NoopLogger,
            recordsFile = File(tempFolder.root, "daemons-chroot.json"),
            linuxRootfsPath = rootfs.absolutePath,
            workspacePath = posixWorkspace,
            linuxLimits = limits,
            linuxBackend = LinuxExecutionBackend.CHROOT,
        )
        val chrootRawPayload = chrootSupervisor.buildRawPayload(
            identity = "root",
            environment = TerminalEnvironment.UBUNTU,
            script = "exec sh -c 'node server.js'",
            safeEnv = safeEnv,
            forDaemon = true,
        )
        assertNotNull(chrootRawPayload)
        assertFalse("Chroot raw daemon must NOT include ulimit -t", chrootRawPayload!!.contains("ulimit -t"))
        assertTrue(chrootRawPayload.contains("NEXO_CLI_URL=http://127.0.0.1:45555"))
        assertTrue(chrootRawPayload.contains("read -r NEXO_CLI_TOKEN"))
        assertFalse(chrootRawPayload.contains("scoped-daemon-token"))

        // Android raw daemon path exports CLI env cleanly
        val androidRawPayload = chrootSupervisor.buildRawPayload(
            identity = "root",
            environment = TerminalEnvironment.ANDROID,
            script = "sleep 60",
            safeEnv = safeEnv,
            forDaemon = true,
        )
        assertNotNull(androidRawPayload)
        assertTrue(androidRawPayload!!.contains("export NEXO_CLI_URL="))
        assertFalse(androidRawPayload.contains("scoped-daemon-token"))
        val builder = ProcessBuilder("sh", "-c", androidRawPayload)
        BridgeEnvironment(safeEnv).inject(builder)
        assertTrue(builder.environment()["NEXO_CLI_TOKEN"] == "scoped-daemon-token")
        assertTrue(builder.environment()["NEXO_OPENAI_API_KEY"] == "scoped-daemon-token")
        assertFalse(builder.command().any { it.contains("scoped-daemon-token") })
    }

    private fun assertEqualsTrim(expected: String, actual: String) {
        assertTrue("Expected <$expected> but was <$actual>", expected.trim() == actual.trim())
    }
}
