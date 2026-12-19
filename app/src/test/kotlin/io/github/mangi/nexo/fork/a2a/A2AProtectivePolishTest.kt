package io.github.mangi.nexo.fork.a2a

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelConfig
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelKind
import io.github.zhh_lgtm.nexo.kernel.api.A2ATunnelState
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class A2AProtectivePolishTest {
    private lateinit var context: Application
    private lateinit var secretKey: SecretKeySpec

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        context.getSharedPreferences("nexo_a2a_inbound", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("nexo_a2a_secrets", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("nexo_a2a_access_policy", Context.MODE_PRIVATE).edit().clear().commit()
        secretKey = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun loopbackDefaultBindExternalReplayEnforcementAndClientRoundTripWork() = runBlocking {
        assertEquals("127.0.0.1", A2ABindAddress)
        val port = ServerSocket(0).use { it.localPort }
        val token = "external-replay-token"
        val replayGuard = A2AReplayGuard()
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { token },
            tasks = LegacyA2AInboundMessageHandler { prompt, _ -> "echo:$prompt" },
            bindAddress = A2ABindAddress,
            advertisedEndpointProvider = { "https://peer.tailnet.ts.net/a2a" },
            replayGuard = replayGuard,
        )
        engine.start()
        try {
            val payload = """{"jsonrpc":"2.0","id":"req-1","method":"SendMessage","params":{"message":{"messageId":"m-1","role":"ROLE_USER","parts":[{"text":"hi"}]}}}"""

            // 1. Missing replay headers on externally exposed endpoint -> HTTP 401 + JSON-RPC -32002.
            val missingResp = postRaw(port, token, payload)
            assertEquals(401, missingResp.first)
            assertTrue("Expected -32002 error, got ${missingResp.second}", missingResp.second.contains("-32002"))
            assertTrue(missingResp.second.contains(A2AReplayGuard.CODE_HEADERS_REQUIRED))

            // 2. A2AHttpClient automatically attaches X-A2A-Timestamp & X-A2A-Nonce and succeeds!
            val client = A2AHttpClient(a2aPeerPolicyForManualEndpoint("http://127.0.0.1:$port/a2a"))
            try {
                val reply = client.sendMessage(
                    endpointUrl = "http://127.0.0.1:$port/a2a",
                    request = A2ASendMessageRequest(
                        message = A2AMessage(
                            messageId = "m-client-1",
                            role = A2ARole.USER,
                            parts = listOf(A2APart(text = "hello")),
                        ),
                    ),
                    bearerToken = token,
                )
                assertEquals("echo:hello", reply.message?.parts?.firstOrNull()?.text)
            } finally {
                client.close()
            }

            // 3. Replaying the same timestamp + nonce is immediately rejected with 401 / -32002.
            val nowSec = (System.currentTimeMillis() / 1_000L).toString()
            val nonce = "fixed-replay-nonce-1234"
            val first = postRaw(port, token, payload, nowSec, nonce)
            assertEquals(200, first.first)
            val replayed = postRaw(port, token, payload, nowSec, nonce)
            assertEquals(401, replayed.first)
            assertTrue(replayed.second.contains(A2AReplayGuard.CODE_NONCE_REUSED))
        } finally {
            engine.stop()
        }
    }

    @Test
    fun tokenRotationTracksMetadataAndRevokesOldTokenImmediately() = runBlocking {
        var nowMs = 1_700_000_000_000L
        val store = A2AInboundConfigStore(
            context = context,
            secrets = A2ASecretStore(context) { secretKey },
            clock = { nowMs },
        )
        store.setTokenRotationIntervalDays(7)
        val oldToken = store.rotateToken()
        val snap1 = store.snapshot()
        assertEquals("0.0.0.0", snap1.bindAddress)
        assertEquals("127.0.0.1", snap1.copy(transportMode = A2ATransportMode.TAILSCALE).bindAddress)
        assertEquals(nowMs, snap1.tokenRotatedAt)
        assertEquals(7, snap1.tokenRotationIntervalDays)
        assertFalse(snap1.isTokenRotationDue(nowMs + 6L * 86_400_000L))
        assertTrue(snap1.isTokenRotationDue(nowMs + 7L * 86_400_000L))

        val port = ServerSocket(0).use { it.localPort }
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { store.loadToken().orEmpty() },
            tasks = LegacyA2AInboundMessageHandler { prompt, _ -> "ok:$prompt" },
        )
        engine.start()
        try {
            val payload = """{"jsonrpc":"2.0","id":"rot-1","method":"SendMessage","params":{"message":{"messageId":"m-rot-1","role":"ROLE_USER","parts":[{"text":"ping"}]}}}"""
            assertEquals(200, postRaw(port, oldToken, payload).first)

            // Rotate token -> old token is instantly revoked while new token succeeds immediately.
            nowMs += 8L * 86_400_000L
            val newToken = store.rotateToken()
            assertNotEquals(oldToken, newToken)
            assertEquals(nowMs, store.snapshot().tokenRotatedAt)
            assertFalse(store.snapshot().isTokenRotationDue(nowMs))

            assertEquals(401, postRaw(port, oldToken, payload).first)
            assertEquals(200, postRaw(port, newToken, payload).first)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun runtimeGuardResolvesPeerGrantAndPolicyEngineClampsA2AAwayFromFullAccess() = runBlocking(Dispatchers.IO) {
        val peerId = A2AAccessPolicyStore.tokenPeerId("peer-grant-secret")
        val policyStore = A2AAccessPolicyStore(context)
        policyStore.setTier(peerId, A2AToolTier.RESTRICTED)
        val access = policyStore.accessFor(peerId)

        val dao = A2ADatabase.get(context).dao()
        dao.upsertInboundTask(
            A2AInboundTaskEntity(
                taskId = "inbound-task-1",
                requestMessageId = "req-1",
                contextId = "ctx-1",
                prompt = "check status",
                state = A2ATaskState.WORKING.name,
                statusMessage = null,
                answer = null,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                accessJson = A2A_JSON.encodeToString(access),
            ),
        )

        val allowedGrant = A2AAccessRuntimeGuard.resolveGrant(context, A2ADatabase.get(context).dao(), "inbound-task-1", "device_status")
        assertTrue(allowedGrant.allowed)
        assertEquals(peerId, allowedGrant.peerId)
        assertEquals(A2AToolTier.RESTRICTED, allowedGrant.tier)

        val deniedGrant = A2AAccessRuntimeGuard.resolveGrant(context, A2ADatabase.get(context).dao(), "inbound-task-1", "terminal_exec")
        assertFalse(deniedGrant.allowed)
        assertEquals(peerId, deniedGrant.peerId)

        // Even when host permission mode is FULL_ACCESS, PolicyEngine clamps A2A_REMOTE away from FULL_ACCESS!
        val highRiskDecision = PolicyEngine.evaluate(
            PolicyRequest(
                origin = PolicyOrigin.A2A_REMOTE,
                actionName = "write_external",
                risk = PolicyRisk.EXTERNAL_EGRESS,
                effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
                a2aPeerId = allowedGrant.peerId,
                a2aPeerAllowed = allowedGrant.allowed,
            ),
            mode = AgentPermissionMode.FULL_ACCESS,
        )
        assertTrue("A2A_REMOTE must never inherit FULL_ACCESS", highRiskDecision is PolicyDecision.AskUser)
        assertTrue((highRiskDecision as PolicyDecision.AskUser).who.contains(peerId))

        // Unallowed peer tool is strictly Denied by PolicyEngine.
        val unallowedDecision = PolicyEngine.evaluate(
            PolicyRequest(
                origin = PolicyOrigin.A2A_REMOTE,
                actionName = "terminal_exec",
                risk = PolicyRisk.STANDARD_WRITE,
                effectClass = EffectClass.NON_IDEMPOTENT_WRITE,
                a2aPeerId = deniedGrant.peerId,
                a2aPeerAllowed = deniedGrant.allowed,
            ),
            mode = AgentPermissionMode.FULL_ACCESS,
        )
        assertTrue(unallowedDecision is PolicyDecision.Deny)
        assertEquals("A2A_PEER_TOOL_NOT_ALLOWED", (unallowedDecision as PolicyDecision.Deny).reasonCode)
    }

    @Test
    fun tunnelAdaptersCoverDirectSystemTailscaleAndTsnetPlaceholderWithoutVpnSlot() {
        val direct = A2ATunnelAdapterFactory.create(A2ATunnelKind.NONE)
        val directStarted = direct.start(A2ATunnelConfig(kind = A2ATunnelKind.NONE))
        assertEquals(A2ATunnelState.CONNECTED, directStarted.state)
        assertFalse(directStarted.occupiesAndroidVpnSlot)
        assertEquals(A2ATunnelState.STOPPED, direct.stop().state)

        val tailscaleUp = SystemTailscaleTunnelTransport(
            tailscaleAddressProvider = { "100.88.12.34" },
            advertisedEndpointProvider = { "https://phone.tailnet.ts.net/a2a" },
        )
        val tsStarted = tailscaleUp.start(A2ATunnelConfig(kind = A2ATunnelKind.SYSTEM_TAILSCALE))
        assertEquals(A2ATunnelState.CONNECTED, tsStarted.state)
        assertTrue(tsStarted.occupiesAndroidVpnSlot)
        assertTrue(tsStarted.isExternalExposureActive)

        val tsnet = A2ATunnelAdapterFactory.create(A2ATunnelKind.TSNET_USERSPACE)
        val tsnetStatus = tsnet.start(A2ATunnelConfig(kind = A2ATunnelKind.TSNET_USERSPACE, hostname = "nexo"))
        assertEquals(A2ATunnelState.STOPPED, tsnetStatus.state)
        assertFalse(tsnetStatus.occupiesAndroidVpnSlot)
        assertFalse(tsnetStatus.isExternalExposureActive)
    }

    private fun postRaw(
        port: Int,
        token: String,
        body: String,
        timestamp: String? = null,
        nonce: String? = null,
    ): Pair<Int, String> {
        val connection = URI("http://127.0.0.1:$port/a2a").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $token")
        if (timestamp != null) connection.setRequestProperty(A2AReplayGuard.HEADER_TIMESTAMP, timestamp)
        if (nonce != null) connection.setRequestProperty(A2AReplayGuard.HEADER_NONCE, nonce)
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        connection.disconnect()
        return code to text
    }
}
