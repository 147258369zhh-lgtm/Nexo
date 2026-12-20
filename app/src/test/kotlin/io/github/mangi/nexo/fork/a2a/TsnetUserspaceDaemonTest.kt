package io.github.mangi.nexo.fork.a2a

import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelConfig
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelKind
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelState
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TsnetUserspaceDaemonTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test fun systemSpawnerAppliesLimitsToActualChild() {
        org.junit.Assume.assumeTrue(File("/bin/sh").canExecute())
        val process = SystemTsnetProcessSpawner.spawn(
            listOf("/bin/sh", "-c", "printf '%s %s %s' \"\$GOMEMLIMIT\" \"\$GOGC\" \"\$NEXO_TEST\""),
            null,
            mapOf("GOMEMLIMIT" to "1GiB", "GOGC" to "off", "NEXO_TEST" to "preserved"),
        )
        assertEquals("64MiB 50 preserved", process.outputStream().bufferedReader().readText())
        assertTrue(process.waitFor(5000))
        assertEquals(0, process.exitCodeOrNull())
    }

    private class FakeTsnetProcess(
        outputLines: List<String>,
        private val stayAlive: Boolean = true,
        private val exitCode: Int = 0,
    ) : TsnetProcessHandle {
        private val alive = AtomicBoolean(stayAlive)
        val destroyed = AtomicBoolean(false)
        private val stream: InputStream = ByteArrayInputStream(
            (outputLines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8),
        )

        override val isAlive: Boolean get() = alive.get()
        override fun outputStream(): InputStream = stream
        override fun destroy() {
            destroyed.set(true)
            alive.set(false)
        }
        override fun destroyForcibly() = destroy()
        override fun waitFor(timeoutMs: Long): Boolean = !alive.get()
        override fun exitCodeOrNull(): Int? = if (alive.get()) null else exitCode
    }

    @Test
    fun missingBinaryNeverOccupiesVpnSlotAndProvidesInstallGuidance() {
        val defaultTransport = TsnetUserspaceTunnelTransport(
            binaryLocator = TsnetBinaryLocator { null },
            startupWaitMs = 150L,
        )
        val defaultStatus = defaultTransport.start(A2ATunnelConfig(kind = A2ATunnelKind.TSNET_USERSPACE, hostname = "nexo"))
        assertEquals(A2ATunnelState.STOPPED, defaultStatus.state)
        assertFalse(defaultStatus.occupiesAndroidVpnSlot)
        assertFalse(defaultStatus.isExternalExposureActive)
        assertTrue(defaultStatus.detail.contains("nexo-tsnet"))

        val unavailableTransport = TsnetUserspaceTunnelTransport(
            binaryLocator = TsnetBinaryLocator { null },
            missingBinaryState = A2ATunnelState.UNAVAILABLE,
            startupWaitMs = 150L,
        )
        val unavailableStatus = unavailableTransport.start(A2ATunnelConfig(kind = A2ATunnelKind.TSNET_USERSPACE))
        assertEquals(A2ATunnelState.UNAVAILABLE, unavailableStatus.state)
        assertFalse(unavailableStatus.occupiesAndroidVpnSlot)
        assertNull(unavailableStatus.advertisedEndpoint)
    }

    @Test
    fun connectedMagicDnsLifecycleSpawnsUserspaceNetworkingAndStopsCleanly() {
        val fakeBin = File(tempFolder.root, "nexo-tsnet").apply { writeText("#!/bin/sh\n") }
        val capturedCommands = mutableListOf<List<String>>()
        val fakeProc = FakeTsnetProcess(
            outputLines = listOf(
                "starting userspace networking",
                "MagicDNS ready: https://nexo-phone.tailnet.ts.net",
            ),
            stayAlive = true,
        )

        val transport = A2ATunnelAdapterFactory.create(
            kind = A2ATunnelKind.TSNET_USERSPACE,
            tsnetBinaryLocator = TsnetBinaryLocator { TsnetBinarySpec(fakeBin, TsnetBinaryKind.NEXO_TSNET) },
            tsnetProcessSpawner = TsnetProcessSpawner { cmd, _, _ ->
                capturedCommands += cmd
                fakeProc
            },
            tsnetSocks5Port = 1099,
        )

        val started = transport.start(
            A2ATunnelConfig(
                kind = A2ATunnelKind.TSNET_USERSPACE,
                localTargetPort = 43121,
                hostname = "nexo-phone",
                stateDirectory = File(tempFolder.root, "state").absolutePath,
            ),
        )

        assertEquals(A2ATunnelState.CONNECTED, started.state)
        assertFalse("Userspace tsnet MUST NOT occupy Android VPN slot", started.occupiesAndroidVpnSlot)
        assertEquals("https://nexo-phone.tailnet.ts.net/a2a", started.advertisedEndpoint)
        assertTrue(started.isExternalExposureActive)

        val cmd = capturedCommands.single()
        assertTrue(cmd.contains("--tun=userspace-networking"))
        assertTrue(cmd.contains("--socks5-server=127.0.0.1:1099"))
        assertTrue(cmd.contains("--listen-target=127.0.0.1:43121"))
        assertTrue(cmd.contains("--hostname=nexo-phone"))

        val stopped = transport.stop()
        assertEquals(A2ATunnelState.STOPPED, stopped.state)
        assertFalse(stopped.occupiesAndroidVpnSlot)
        assertNull(stopped.advertisedEndpoint)
        assertTrue("Process must be destroyed on stop()", fakeProc.destroyed.get())
    }

    @Test
    fun tailscaledIpDiscoveryCrashHandlingAndLegacyPlaceholderRemainIntact() {
        val fakeBin = File(tempFolder.root, "tailscaled").apply { writeText("#!/bin/sh\n") }
        val ipProc = FakeTsnetProcess(
            outputLines = listOf("BackendState: Running ip=100.88.12.34"),
            stayAlive = true,
        )
        val transport = TsnetUserspaceTunnelTransport(
            binaryLocator = TsnetBinaryLocator { TsnetBinarySpec(fakeBin, TsnetBinaryKind.TAILSCALED_USERSPACE) },
            processSpawner = TsnetProcessSpawner { _, _, _ -> ipProc },
            startupWaitMs = 400L,
        )
        val connected = transport.start(A2ATunnelConfig(kind = A2ATunnelKind.TSNET_USERSPACE))
        assertEquals(A2ATunnelState.CONNECTED, connected.state)
        assertEquals("https://100.88.12.34/a2a", connected.advertisedEndpoint)
        assertFalse(connected.occupiesAndroidVpnSlot)
        transport.stop()

        // Immediate process crash transitions to ERROR without occupying VPN slot.
        val crashedProc = FakeTsnetProcess(
            outputLines = listOf("fatal: bind failed"),
            stayAlive = false,
            exitCode = 1,
        )
        val failingTransport = TsnetUserspaceTunnelTransport(
            binaryLocator = TsnetBinaryLocator { TsnetBinarySpec(fakeBin, TsnetBinaryKind.TAILSCALED_USERSPACE) },
            processSpawner = TsnetProcessSpawner { _, _, _ -> crashedProc },
            startupWaitMs = 400L,
        )
        val errored = failingTransport.start(A2ATunnelConfig(kind = A2ATunnelKind.TSNET_USERSPACE))
        assertEquals(A2ATunnelState.ERROR, errored.state)
        assertFalse(errored.occupiesAndroidVpnSlot)
        assertTrue(errored.detail.contains("code=1"))

        // Legacy placeholder remains intact.
        val placeholder = TsnetUserspaceTunnelPlaceholder()
        val phStatus = placeholder.start(A2ATunnelConfig(kind = A2ATunnelKind.TSNET_USERSPACE))
        assertEquals(A2ATunnelState.STOPPED, phStatus.state)
        assertFalse(phStatus.occupiesAndroidVpnSlot)
    }
}
