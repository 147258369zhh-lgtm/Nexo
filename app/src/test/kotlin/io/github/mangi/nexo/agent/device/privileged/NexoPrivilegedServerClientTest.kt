package io.github.mangi.nexo.agent.device.privileged

import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedCapability
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcOp
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcRequest
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcResponse
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcTransport
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoPrivilegedServerClientTest {

    @Test
    fun selectsRootOverWirelessAdbAndRevokesInstantly() {
        var rootLaunches = 0
        var adbLaunches = 0
        val fakeOps = PrivilegedRpcFramingAndDispatchTest.FakeSystemOps(0, PrivilegedTier.TIER_1_ROOT)
        var session: PrivilegedRpcServerSession? = null
        val client = NexoPrivilegedServerClient(
            rootAvailable = { true },
            wirelessAdbAvailable = { true },
            rootLauncher = PrivilegedDaemonLauncher { _, cfg ->
                rootLaunches++
                val s = PrivilegedRpcServerSession(cfg, fakeOps, pid = 5001)
                session = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            wirelessAdbLauncher = PrivilegedDaemonLauncher { _, _ ->
                adbLaunches++
                PrivilegedDaemonLaunchResult(ok = false, errorCode = "SHOULD_NOT_BE_CALLED")
            },
            retryCooldownMs = 0L,
        )
        try {
            val health = client.ensureConnected(null)
            assertEquals(PrivilegedServerState.CONNECTED, health.state)
            assertEquals(PrivilegedTier.TIER_1_ROOT, health.tier)
            assertEquals(0, health.uid)
            assertEquals(1, rootLaunches)
            assertEquals(0, adbLaunches)
            assertTrue(PrivilegedCapability.CHROOT_LINUX in health.capabilities)
            assertTrue(client.hasActiveTokenForTesting)

            val trace = DeviceExecutionTrace()
            val vdOps = NexoPrivilegedVirtualDisplayOps(null, client)
            RuntimeInvocationScope.withDeviceExecutionTrace(trace) {
                assertTrue(vdOps.injectTap(0, 50, 60).ok)
                assertArrayEquals(fakeOps.fakePng, vdOps.captureDisplayPng(0))
                assertEquals("com.example.top", vdOps.queryTopPackageOnDisplay(0))
                assertEquals(1, vdOps.queryTasks(0).size)
                assertTrue(vdOps.moveRootTaskToDisplay(11, 0).ok)
            }
            assertTrue(trace.snapshot().any { it.channel == DeviceExecutionChannel.PRIVILEGED_SERVER && it.stage == DeviceExecutionStage.REPLY_RECEIVED })

            client.revoke("root_revoked")
            assertFalse(client.hasActiveTokenForTesting)
            assertEquals(PrivilegedServerState.REVOKED, client.currentHealth().state)
            assertEquals(PrivilegedTier.TIER_3_ACCESSIBILITY, client.currentHealth().tier)
            assertTrue(client.currentHealth().capabilities.isEmpty())

            val blocked = client.execute(null, PrivilegedRpcOp.INPUT_TAP, mapOf("x" to "1", "y" to "2"))
            assertFalse(blocked.ok)
            assertEquals("SERVER_REVOKED", blocked.code)
            assertEquals(1, rootLaunches)
        } finally {
            client.close()
            session?.close()
        }
    }

    @Test
    fun selectsWirelessAdbTier2WhenRootUnavailable() {
        val fakeOps = PrivilegedRpcFramingAndDispatchTest.FakeSystemOps(2000, PrivilegedTier.TIER_2_WIRELESS_ADB)
        var session: PrivilegedRpcServerSession? = null
        val client = NexoPrivilegedServerClient(
            rootAvailable = { false },
            wirelessAdbAvailable = { true },
            wirelessAdbLauncher = PrivilegedDaemonLauncher { _, cfg ->
                val s = PrivilegedRpcServerSession(cfg, fakeOps, pid = 6002)
                session = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            retryCooldownMs = 0L,
        )
        try {
            val health = client.ensureConnected(null)
            assertEquals(PrivilegedServerState.CONNECTED, health.state)
            assertEquals(PrivilegedTier.TIER_2_WIRELESS_ADB, health.tier)
            assertEquals(2000, health.uid)
            assertTrue(PrivilegedCapability.FAST_SCREENSHOT_MEMORY in health.capabilities)
            assertFalse(PrivilegedCapability.CHROOT_LINUX in health.capabilities)
            assertFalse(PrivilegedCapability.VIRTUAL_DISPLAY_HOST in health.capabilities)
        } finally {
            client.close()
            session?.close()
        }
    }

    @Test
    fun connectionDropDegradesCleanlyToShellFallback() {
        val failNext = AtomicBoolean(false)
        val fakeTransport = object : PrivilegedRpcTransport {
            override val transportName = "test_fake"
            override var isOpen = true
            override fun send(request: PrivilegedRpcRequest): PrivilegedRpcResponse {
                if (request.op == PrivilegedRpcOp.PING) {
                    return PrivilegedRpcResponse(request.requestId, ok = true, code = "PONG", uid = 0)
                }
                if (failNext.get()) throw IOException("socket reset")
                return PrivilegedRpcResponse(request.requestId, ok = true, code = "OK", uid = 0)
            }
            override fun close() {
                isOpen = false
            }
        }
        val client = NexoPrivilegedServerClient(
            rootAvailable = { true },
            wirelessAdbAvailable = { false },
            rootLauncher = PrivilegedDaemonLauncher { _, _ ->
                PrivilegedDaemonLaunchResult(
                    ok = true,
                    readyInfo = PrivilegedReadyInfo(0, 7001, PrivilegedTier.TIER_1_ROOT, "test_fake", tcpPort = 12345),
                )
            },
            transportFactory = { fakeTransport },
            retryCooldownMs = 60_000L,
        )
        client.use {
            assertEquals(PrivilegedServerState.CONNECTED, it.ensureConnected(null).state)
            assertTrue(it.execute(null, PrivilegedRpcOp.INPUT_TAP).ok)
            failNext.set(true)
            val dropped = it.execute(null, PrivilegedRpcOp.INPUT_TAP)
            assertFalse(dropped.ok)
            assertTrue(dropped.outcomeUnknown)
            assertEquals("SERVER_DISCONNECTED", dropped.code)
            assertEquals(PrivilegedServerState.DEGRADED_SHELL_FALLBACK, it.currentHealth().state)
            assertFalse(it.hasActiveTokenForTesting)
        }
    }

    @Test
    fun revokingRootTierLeavesWirelessAdbTierFullyUsable() {
        val fakeAdbOps = PrivilegedRpcFramingAndDispatchTest.FakeSystemOps(2000, PrivilegedTier.TIER_2_WIRELESS_ADB)
        var adbSession: PrivilegedRpcServerSession? = null
        var adbLaunches = 0
        val client = NexoPrivilegedServerClient(
            rootAvailable = { false },
            wirelessAdbAvailable = { true },
            wirelessAdbLauncher = PrivilegedDaemonLauncher { _, cfg ->
                adbLaunches++
                val s = PrivilegedRpcServerSession(cfg, fakeAdbOps, pid = 6101)
                adbSession = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            retryCooldownMs = 0L,
        )
        try {
            // Simulates non-Root cold start calling revokeTier(TIER_1_ROOT).
            client.revokeTier(PrivilegedTier.TIER_1_ROOT, "root_revoked")
            assertTrue(client.isTierRevoked(PrivilegedTier.TIER_1_ROOT))
            assertFalse(client.isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB))

            val health = client.ensureConnected(null)
            assertEquals(PrivilegedServerState.CONNECTED, health.state)
            assertEquals(PrivilegedTier.TIER_2_WIRELESS_ADB, health.tier)
            assertEquals(1, adbLaunches)
            assertTrue(client.execute(null, PrivilegedRpcOp.INPUT_TAP).ok)

            // Subsequent Root revocation while Tier 2 is connected MUST NOT drop Tier 2.
            client.revokeTier(PrivilegedTier.TIER_1_ROOT, "root_revoked_again")
            assertEquals(PrivilegedServerState.CONNECTED, client.currentHealth().state)
            assertEquals(PrivilegedTier.TIER_2_WIRELESS_ADB, client.currentHealth().tier)
            assertTrue(client.execute(null, PrivilegedRpcOp.INPUT_TAP).ok)
        } finally {
            client.close()
            adbSession?.close()
        }
    }

    @Test
    fun revokingWirelessAdbTierLeavesRootTierConnectedAndOnTierGrantedRestoresAdb() {
        val fakeRootOps = PrivilegedRpcFramingAndDispatchTest.FakeSystemOps(0, PrivilegedTier.TIER_1_ROOT)
        val fakeAdbOps = PrivilegedRpcFramingAndDispatchTest.FakeSystemOps(2000, PrivilegedTier.TIER_2_WIRELESS_ADB)
        var rootSession: PrivilegedRpcServerSession? = null
        var adbSession: PrivilegedRpcServerSession? = null
        var rootAvailable = true
        val client = NexoPrivilegedServerClient(
            rootAvailable = { rootAvailable },
            wirelessAdbAvailable = { true },
            rootLauncher = PrivilegedDaemonLauncher { _, cfg ->
                val s = PrivilegedRpcServerSession(cfg, fakeRootOps, pid = 6102)
                rootSession = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            wirelessAdbLauncher = PrivilegedDaemonLauncher { _, cfg ->
                val s = PrivilegedRpcServerSession(cfg, fakeAdbOps, pid = 6103)
                adbSession = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            retryCooldownMs = 0L,
        )
        try {
            assertEquals(PrivilegedTier.TIER_1_ROOT, client.ensureConnected(null).tier)
            // Disabling/forgetting Wireless ADB must NOT revoke an active Root server.
            client.revokeTier(PrivilegedTier.TIER_2_WIRELESS_ADB, "wireless_adb_revoked")
            assertEquals(PrivilegedServerState.CONNECTED, client.currentHealth().state)
            assertEquals(PrivilegedTier.TIER_1_ROOT, client.currentHealth().tier)
            assertTrue(client.execute(null, PrivilegedRpcOp.INPUT_TAP).ok)

            // Revoke Root while Wireless ADB is revoked -> both tiers blocked until ADB re-granted.
            rootAvailable = false
            client.revokeTier(PrivilegedTier.TIER_1_ROOT, "root_revoked")
            assertEquals(PrivilegedServerState.REVOKED, client.currentHealth().state)
            assertEquals("SERVER_REVOKED", client.execute(null, PrivilegedRpcOp.INPUT_TAP).code)

            // Pairing/re-enabling Wireless ADB calls onTierGranted(TIER_2_WIRELESS_ADB) -> immediately works!
            client.onTierGranted(PrivilegedTier.TIER_2_WIRELESS_ADB)
            assertFalse(client.isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB))
            assertTrue(client.isTierRevoked(PrivilegedTier.TIER_1_ROOT))
            val adbHealth = client.ensureConnected(null)
            assertEquals(PrivilegedServerState.CONNECTED, adbHealth.state)
            assertEquals(PrivilegedTier.TIER_2_WIRELESS_ADB, adbHealth.tier)
        } finally {
            client.close()
            rootSession?.close()
            adbSession?.close()
        }
    }
}
