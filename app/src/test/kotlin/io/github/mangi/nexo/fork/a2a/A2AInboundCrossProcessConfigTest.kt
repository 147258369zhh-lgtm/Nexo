package io.github.mangi.nexo.fork.a2a

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class A2AInboundCrossProcessConfigTest {
    private lateinit var context: Application
    private lateinit var key: SecretKeySpec

    @Before
    fun resetStores() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("nexo_a2a_inbound", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("nexo_a2a_secrets", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("nexo_a2a_access_policy", Context.MODE_PRIVATE)
            .edit().clear().commit()
        java.io.File(context.noBackupFilesDir ?: context.filesDir, "nexo_a2a_state").deleteRecursively()
        key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    }

    @Test
    fun settingsAndRotatedCredentialAreVisibleBeforeTheServiceProcessReads() {
        val settingsProcess = configStore()
        val serviceProcess = configStore()
        val initialToken = serviceProcess.snapshot().token

        settingsProcess.setEnabled(true)
        settingsProcess.setTransportMode(A2ATransportMode.TAILSCALE)
        val rotated = settingsProcess.rotateToken()

        val observed = serviceProcess.snapshot()
        assertTrue(observed.enabled)
        assertEquals(A2ATransportMode.TAILSCALE, observed.transportMode)
        assertEquals(rotated, observed.token)
        assertFalse(rotated == initialToken)
    }

    @Test
    fun authorizationTierIsCommittedBeforeTheNextInboundRequestReadsIt() {
        val settingsProcess = A2AAccessPolicyStore(context)
        val serviceProcess = A2AAccessPolicyStore(context)

        settingsProcess.setTier("peer-a", A2AToolTier.RESTRICTED)

        assertEquals(A2AToolTier.RESTRICTED, serviceProcess.tier("peer-a"))
        assertTrue(serviceProcess.accessFor("peer-a").allowedTools.contains("write_file"))
    }

    @Test
    fun currentCredentialCanBeConfiguredWithoutInheritingNamedOrRotatedGrants() {
        val settingsProcess = A2AAccessPolicyStore(context)
        val serviceProcess = A2AAccessPolicyStore(context)
        val currentCredentialId = A2AAccessPolicyStore.tokenPeerId("fixture-current-credential")
        val rotatedCredentialId = A2AAccessPolicyStore.tokenPeerId("fixture-rotated-credential")
        settingsProcess.setTier("old-self-reported-peer", A2AToolTier.RESTRICTED)
        settingsProcess.observePeer(currentCredentialId)
        assertEquals(A2AToolTier.READ_ONLY, serviceProcess.tier(currentCredentialId))

        // These are the exact IDs used by both the settings controls and the inbound engine.
        settingsProcess.setTier(currentCredentialId, A2AToolTier.RESTRICTED)
        assertTrue(serviceProcess.accessFor(currentCredentialId).allowedTools.contains("write_file"))
        settingsProcess.observePeer(rotatedCredentialId)
        assertEquals(A2AToolTier.READ_ONLY, serviceProcess.tier(rotatedCredentialId))
        assertEquals(A2AToolTier.RESTRICTED, serviceProcess.tier("old-self-reported-peer"))
        assertFalse(currentCredentialId.contains("fixture-current-credential"))
    }

    @Test
    fun runningSecondaryProcessHotReloadsTokenRotationRevocationAndPeerPolicyDespiteStaleSharedPreferences() {
        val mainProcessContext = IsolatedProcessContext(context)
        val a2aProcessContext = IsolatedProcessContext(context)

        val mainSecrets = A2ASecretStore(mainProcessContext) { key }
        val a2aSecrets = A2ASecretStore(a2aProcessContext) { key }
        val mainConfig = A2AInboundConfigStore(mainProcessContext, mainSecrets)
        val a2aConfig = A2AInboundConfigStore(a2aProcessContext, a2aSecrets)
        val mainPolicy = A2AAccessPolicyStore(mainProcessContext)
        val a2aPolicy = A2AAccessPolicyStore(a2aProcessContext)

        // Seed initial state from main process and read in :a2a process so both hold live instances.
        mainConfig.setEnabled(true)
        val initialToken = mainConfig.rotateToken()
        assertEquals(initialToken, a2aConfig.loadToken())
        assertTrue(a2aConfig.isEnabled())

        val initialPeer = A2AAccessPolicyStore.tokenPeerId(initialToken)
        mainPolicy.setTier(initialPeer, A2AToolTier.RESTRICTED)
        assertEquals(A2AToolTier.RESTRICTED, a2aPolicy.tier(initialPeer))

        // Main process rotates token, tightens peer custom tools, and disables endpoint.
        // a2aProcessContext has completely isolated SharedPreferences that NEVER receive main's commits!
        val rotatedToken = mainConfig.rotateToken()
        assertFalse(rotatedToken == initialToken)
        mainPolicy.setCustomTools(initialPeer, setOf("read_file"))
        mainConfig.setAdvertisedEndpoint("https://peer.tailnet.ts.net/a2a")
        mainConfig.setEnabled(false)

        // Running :a2a instances immediately observe rotated token, updated policy, and config.
        assertEquals(rotatedToken, a2aConfig.loadToken())
        assertEquals(rotatedToken, a2aConfig.snapshot().token)
        assertFalse(a2aConfig.isEnabled())
        assertFalse(a2aConfig.snapshot().enabled)
        assertEquals("https://peer.tailnet.ts.net/a2a", a2aConfig.snapshot().advertisedEndpointUrl)
        assertEquals(A2AToolTier.CUSTOM, a2aPolicy.tier(initialPeer))
        assertEquals(setOf("read_file"), a2aPolicy.accessFor(initialPeer).allowedTools)

        // Token revocation in main process takes effect immediately in :a2a (never resurrected from stale prefs).
        mainSecrets.delete("a2a-inbound-v1")
        assertNull(a2aSecrets.load("a2a-inbound-v1"))
        assertNull(a2aConfig.loadToken())
    }

    @Test
    fun perPeerTokensHotReloadRotateAndRevokeIndependentlyAcrossProcesses() {
        val mainProcessContext = IsolatedProcessContext(context)
        val a2aProcessContext = IsolatedProcessContext(context)

        val mainConfig = A2AInboundConfigStore(mainProcessContext, A2ASecretStore(mainProcessContext) { key })
        val a2aConfig = A2AInboundConfigStore(a2aProcessContext, A2ASecretStore(a2aProcessContext) { key })

        val defaultToken = mainConfig.rotateToken()
        val (peerA, secretA1) = mainConfig.createPeerToken("MacBook")
        val (peerB, secretB) = mainConfig.createPeerToken("Workstation")

        assertEquals(setOf(secretA1, secretB), a2aConfig.loadPeerTokenSecrets().toSet())
        assertEquals(defaultToken, a2aConfig.loadToken())

        // Rotate peerA only -> peerB and default remain untouched.
        val (peerARotated, secretA2) = mainConfig.rotatePeerToken(peerA.tokenId)
        assertFalse(secretA1 == secretA2)
        assertFalse(peerA.peerId == peerARotated.peerId)
        assertEquals(setOf(secretA2, secretB), a2aConfig.loadPeerTokenSecrets().toSet())
        assertEquals(defaultToken, a2aConfig.loadToken())

        // Revoke peerA only -> peerB still active across processes.
        mainConfig.revokePeerToken(peerA.tokenId)
        assertEquals(listOf(secretB), a2aConfig.loadPeerTokenSecrets())
        assertEquals(listOf(peerB.tokenId), a2aConfig.snapshot().peerTokens.map { it.tokenId })
        assertEquals(defaultToken, a2aConfig.loadToken())
    }

    @Test fun configurationIsCommittedBeforeEachServiceCommand() {
        val store = configStore()
        val calls = mutableListOf<String>()
        val host = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: android.content.Intent): android.content.ComponentName? {
                assertTrue(configStore().isEnabled())
                calls += service.action ?: "enable"
                return service.component
            }
            override fun startService(service: android.content.Intent): android.content.ComponentName? {
                assertFalse(configStore().isEnabled())
                calls += requireNotNull(service.action)
                return service.component
            }
        }
        A2AInboundService.enable(host, store)
        A2AInboundService.setTransport(host, store, A2ATransportMode.TAILSCALE) {
            assertEquals(A2ATransportMode.TAILSCALE, configStore().snapshot().transportMode)
            true
        }
        A2AInboundService.disable(host, store)
        A2AInboundService.setEndpoint(host, store, "https://example.org/a2a") {
            assertEquals("https://example.org/a2a", configStore().snapshot().advertisedEndpointUrl)
            false
        }
        assertEquals(listOf("enable", "io.github.mangi.nexo.action.RESTART_A2A_INBOUND", A2AInboundCommands.ACTION_STOP), calls)
    }

    @Test fun newAndRotatedTokensRegisterIndependentlyWithoutInheritingGrants() {
        val policy = A2AAccessPolicyStore(context)
        val store = configStore()
        val (first, _) = policy.createPeerToken(store, "peer")
        assertEquals(A2AToolTier.READ_ONLY, policy.peerTiers()[first.peerId])
        policy.setTier(first.peerId, A2AToolTier.RESTRICTED)
        val (rotated, _) = policy.rotatePeerToken(store, first.tokenId)
        assertFalse(first.peerId == rotated.peerId)
        val observed = A2AAccessPolicyStore(context)
        assertEquals(A2AToolTier.READ_ONLY, observed.peerTiers()[rotated.peerId])
        assertFalse("write_file" in observed.editableTools(rotated.peerId))
        assertEquals(1, store.snapshot().credentialGrants(observed.peerTiers()).inactiveAuthorizationCount)
    }

    private fun configStore() = A2AInboundConfigStore(
        context,
        A2ASecretStore(context) { key },
    )

    /** Simulates a separate OS process sharing app filesystem dirs with isolated in-memory SharedPreferences. */
    private class IsolatedProcessContext(base: Context) : ContextWrapper(base) {
        private val prefs = ConcurrentHashMap<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefs.computeIfAbsent(name) { IsolatedSharedPreferences() }
    }

    private class IsolatedSharedPreferences : SharedPreferences {
        private val data = ConcurrentHashMap<String, Any>()
        private val listeners = java.util.concurrent.CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = key?.let { data[it] as? String } ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            key?.let { (data[it] as? Set<String>)?.toMutableSet() } ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = key?.let { (data[it] as? Number)?.toInt() } ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = key?.let { (data[it] as? Number)?.toLong() } ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = key?.let { (data[it] as? Number)?.toFloat() } ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = key?.let { data[it] as? Boolean } ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { if (key != null) updates[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) updates[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true; updates.clear() }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                updates.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                updates.keys.forEach { k -> listeners.forEach { it.onSharedPreferenceChanged(this@IsolatedSharedPreferences, k) } }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
