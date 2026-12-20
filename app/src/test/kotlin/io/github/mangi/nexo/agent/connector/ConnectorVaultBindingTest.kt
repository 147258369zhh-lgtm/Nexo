package io.github.mangi.nexo.agent.connector

import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.storage.DatabaseRegistry
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ConnectorVaultBindingTest {
    private val security = ConnectorSecurityManager()
    private val request = ConnectorInvocation("request", JSONObject().put("confirmed", true))
    private val key = SecretKeySpec(ByteArray(32) { (it + 5).toByte() }, "AES")

    @Test fun switchedOrRemovedLoginCannotUseAnotherSessionOnTheSameHost() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(app)
        val vault = CredentialVaultRepository(app) { key }
        val received = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received.add(exchange.requestHeaders.getFirst("Cookie").orEmpty())
            exchange.sendResponseHeaders(200, 2L)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:" + server.address.port + "/"
            fun login(id: String, cookie: String) = vault.upsert(CredentialVaultDraft(
                id = id, label = id, hostOrUrl = url, kind = CredentialVaultKind.WEB_SESSION,
                payload = CredentialVaultPayload(cookies = cookie),
            ))
            login("one", "sid=one")
            login("two", "sid=two")
            connectorNetwork(vault).open("rest", url, null, security, "one").use {
                assertTrue(it.invoke(request).success)
                login("one", "sid=replaced")
                assertEquals("VAULT_CREDENTIAL_MISSING", runCatching { it.invoke(request) }.exceptionOrNull()?.message)
            }
            connectorNetwork(vault).open("rest", url, "other", security, "one").use {
                assertTrue(vault.delete("one"))
                assertEquals("VAULT_CREDENTIAL_MISSING", runCatching { it.invoke(request) }.exceptionOrNull()?.message)
            }
            assertEquals(listOf("sid=one"), received)
            connectorNetwork(vault).open("rest", url, null, security, null).use {
                assertTrue(it.invoke(request).success)
            }
            assertEquals(listOf("sid=one", "sid=two"), received)
        } finally {
            server.stop(0)
            DatabaseRegistry.deleteAllForTests(app)
        }
    }

    @Test fun invalidBindingMissingHeadersOrKeyFailureAreNeverAnonymous() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(app)
        val url = "https://example.invalid"
        val vault = CredentialVaultRepository(app) { key }
        try {
            val draft = CredentialVaultDraft(label = "fixture", hostOrUrl = url,
                kind = CredentialVaultKind.PASSWORD, payload = CredentialVaultPayload(password = "never-send"))
            val id = vault.upsert(draft).id
            val wrongKey = CredentialVaultRepository(app) { SecretKeySpec(ByteArray(32), "AES") }
            for ((host, entry, repo) in listOf(
                Triple("https://another.invalid", id, vault), Triple(url, "missing", vault),
                Triple(url, id, vault), Triple(url, id, wrongKey),
            )) {
                val failure = runCatching {
                    connectorNetwork(repo).open("rest", host, null, security, entry).use { it.invoke(request) }
                }.exceptionOrNull()
                assertEquals("VAULT_CREDENTIAL_MISSING", failure?.message)
            }
            val saved = connectorConfigStore(app).save(SavedConnectorConfig(
                id = "saved", name = "Saved", protocol = "rest", endpoint = url, vaultEntryId = "missing",
            ))
            assertEquals("VAULT_CREDENTIAL_MISSING", runCatching {
                connectorTransports(app).saved(saved, null, security).use { it.probe() }
            }.exceptionOrNull()?.message)
            assertEquals("VAULT_CREDENTIAL_MISSING", runCatching {
                connectorTool(app).execute(JSONObject().put("action", "probe").put("protocol", "rest")
                    .put("endpoint", url).put("vault_entry_id", "missing"))
            }.exceptionOrNull()?.message)
        } finally {
            DatabaseRegistry.deleteAllForTests(app)
        }
    }
}
