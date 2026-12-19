package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DefaultUbuntuSubprocessRunnerTest {
    @Test
    fun ubuntuSubprocessCliEnvInjectionIsRestrictedToPersonalTrustedPluginsOnly() {
        val personalDispatch = DefaultUbuntuSubprocessRunner.SubprocessDispatch(
            identity = "user",
            backend = LinuxExecutionBackend.PROOT,
            rootfsPath = "/tmp/rootfs",
            shellCommand = "python3 main.py",
            timeoutSeconds = 10,
            maxOutputBytes = 4096,
            env = mapOf("NEXO_PLUGIN_TRUST_TIER" to PluginTrustTier.PERSONAL_TRUSTED.wireValue, "NEXO_PLUGIN_ID" to "dev.ok"),
            readOnlyMounts = emptyMap(),
            isolateFromHostStorage = false,
            restrictDirectNetwork = false,
        )
        val thirdPartyDispatch = personalDispatch.copy(
            env = mapOf("NEXO_PLUGIN_TRUST_TIER" to PluginTrustTier.THIRD_PARTY_IMPORTED.wireValue, "NEXO_PLUGIN_ID" to "third.x"),
            isolateFromHostStorage = true,
            restrictDirectNetwork = true,
        )
        val isolatedExportDispatch = personalDispatch.copy(
            env = personalDispatch.env + ("NEXO_PLUGIN_ISOLATED_EXPORT" to "true"),
        )
        assertTrue(DefaultUbuntuSubprocessRunner.shouldInjectCliEnv(personalDispatch))
        assertFalse(DefaultUbuntuSubprocessRunner.shouldInjectCliEnv(personalDispatch.copy(
            env = personalDispatch.env - "NEXO_PLUGIN_ID",
        )))
        assertFalse(DefaultUbuntuSubprocessRunner.shouldInjectCliEnv(thirdPartyDispatch))
        assertFalse(DefaultUbuntuSubprocessRunner.shouldInjectCliEnv(isolatedExportDispatch))
    }

    @Test fun bridgeAuthorityCannotBeSuppliedByTheGuest() {
        val injected = setOf("NEXO_CLI_URL", "NEXO_CLI_TOKEN", "NEXO_OPENAI_BASE_URL", "NEXO_OPENAI_API_KEY",
            "NEXO_RUN_ID", "NEXO_DEV_HOST", "NEXO_DEV_PORT_RANGE")
        val env = DefaultUbuntuSubprocessRunner.filterEnv(
            injected.associateWith { "untrusted" } + ("NEXO_PLUGIN_BRIDGE_TOKEN" to "reverse-bridge"),
        )
        assertTrue(injected.intersect(env.keys).isEmpty())
        assertEquals("reverse-bridge", env["NEXO_PLUGIN_BRIDGE_TOKEN"])
    }

    @Test fun coroutineCancellationInterruptsBlockingExecutionWithoutAnAgentRun() = runBlocking {
        val rootfs = temporary.newFolder("ubuntu-interrupt")
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("version=24.04.5")
        val started = CompletableDeferred<Unit>()
        val stopped = CountDownLatch(1)
        val runner = DefaultUbuntuSubprocessRunner(
            rootfsProvider = { rootfs.absolutePath }, prootAvailable = { true },
            shellExecutor = {
                started.complete(Unit)
                try {
                    Thread.sleep(10_000)
                    error("blocking dispatch was not interrupted")
                } finally {
                    stopped.countDown()
                }
            },
        )
        val child = launch { runner.run(UbuntuSubprocessRequest(command = listOf("sleep", "10"))) }
        withTimeout(4_000L) { started.await(); child.cancelAndJoin() }
        assertTrue(stopped.await(1, TimeUnit.SECONDS))
    }

    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun enforcesRequireRootlessProotAndWhitelistsEnvAndBuildsSafeCommand() = runBlocking {
        val rootfs = temporary.newFolder("ubuntu-rootfs")
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("version=24.04.5\n")
        var captured: DefaultUbuntuSubprocessRunner.SubprocessDispatch? = null
        val runner = DefaultUbuntuSubprocessRunner(
            rootfsProvider = { rootfs.absolutePath },
            preferredBackendProvider = { LinuxExecutionBackend.CHROOT },
            rootAvailable = { true },
            prootAvailable = { true },
            shellExecutor = { dispatch ->
                captured = dispatch
                OneShotShellResult(
                    exitCode = 0,
                    output = """{"ok":true}""".toByteArray(),
                    stderr = ByteArray(0),
                )
            },
        )

        assertTrue(runner.isAvailable(requireRootless = true))
        val result = runner.run(
            UbuntuSubprocessRequest(
                command = listOf("python3", "-c", "print('hi')"),
                workDir = "/workspace/plugin-a",
                env = mapOf(
                    "PLUGIN_ID" to "demo",
                    "LD_PRELOAD" to "/evil.so",
                    "PROOT_LOADER" to "/evil-loader",
                    "BASH_ENV" to "/evil.sh",
                ),
                timeoutMs = 5_500L,
                maxOutputBytes = 8192,
                requireRootless = true,
                extraReadOnlyMounts = mapOf("/host/plugin" to "/mnt/plugin"),
            ),
        )

        assertTrue(result.ok)
        assertEquals("""{"ok":true}""", result.stdout)
        val dispatch = requireNotNull(captured)
        assertEquals(LinuxExecutionBackend.PROOT, dispatch.backend)
        assertEquals("user", dispatch.identity)
        assertEquals(6L, dispatch.timeoutSeconds)
        assertEquals(8192, dispatch.maxOutputBytes)
        assertEquals("C.UTF-8", dispatch.env["LANG"])
        assertEquals("C.UTF-8", dispatch.env["LC_ALL"])
        assertEquals("demo", dispatch.env["PLUGIN_ID"])
        assertFalse("LD_PRELOAD" in dispatch.env)
        assertFalse("PROOT_LOADER" in dispatch.env)
        assertFalse("BASH_ENV" in dispatch.env)
        assertEquals("/mnt/plugin", dispatch.readOnlyMounts["/host/plugin"])
        assertTrue(dispatch.shellCommand.startsWith("cd '/workspace/plugin-a' || exit 72\nexec 'python3' '-c' "))
    }

    @Test
    fun reportsTimeoutAndMissingRuntimeCleanly() = runBlocking {
        val rootfs = temporary.newFolder("ubuntu-timeout")
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("version=24.04.5\n")
        val timeoutRunner = DefaultUbuntuSubprocessRunner(
            rootfsProvider = { rootfs.absolutePath },
            preferredBackendProvider = { LinuxExecutionBackend.PROOT },
            rootAvailable = { false },
            prootAvailable = { true },
            shellExecutor = {
                OneShotShellResult(
                    exitCode = -2,
                    output = "partial".toByteArray(),
                    stderr = "timeout".toByteArray(),
                    outputTruncated = true,
                )
            },
        )
        val res = timeoutRunner.run(UbuntuSubprocessRequest(command = listOf("sleep", "60"), timeoutMs = 1_000L, requireRootless = true))
        assertFalse(res.ok)
        assertTrue(res.timedOut)
        assertTrue(res.truncated)
        assertEquals("partial", res.stdout)

        val unavailableRunner = DefaultUbuntuSubprocessRunner(
            rootfsProvider = { rootfs.absolutePath },
            preferredBackendProvider = { LinuxExecutionBackend.CHROOT },
            rootAvailable = { true },
            prootAvailable = { false },
        )
        assertFalse(unavailableRunner.isAvailable(requireRootless = true))
        assertTrue(unavailableRunner.isAvailable(requireRootless = false))
        val blocked = unavailableRunner.run(UbuntuSubprocessRequest(command = listOf("node", "-v"), requireRootless = true))
        assertFalse(blocked.ok)
        assertEquals("PROOT_UNAVAILABLE", blocked.stderr)
    }
}
