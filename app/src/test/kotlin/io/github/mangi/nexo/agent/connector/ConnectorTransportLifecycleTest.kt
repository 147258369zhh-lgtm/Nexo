package io.github.mangi.nexo.agent.connector

import android.app.Application
import android.net.LocalSocketAddress
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.capability.ApiConnectorAction
import io.github.mangi.nexo.agent.capability.ApiConnectorDefinition
import io.github.mangi.nexo.agent.capability.ApiConnectorStore
import io.github.mangi.nexo.agent.capability.ApiHttpMethod
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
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
class ConnectorTransportLifecycleTest {
    @Test fun cancellingBlockedJsonBodyClosesOnlyThatCall() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = server().apply {
            createContext("/rpc") { exchange ->
                exchange.sendResponseHeaders(200, 0)
                try {
                    exchange.responseBody.write('{'.code); exchange.responseBody.flush()
                    entered.countDown(); release.await(5, TimeUnit.SECONDS)
                } finally { exchange.close() }
            }
            start()
        }
        val transport = JsonRpcConnectorTransport(server.url("/rpc"), null, ConnectorSecurityManager())
        val controller = AgentRunController()
        val task = async(Dispatchers.IO) {
            RuntimeInvocationScope.withController(controller) {
                runBlocking(RuntimeInvocationScope.coroutineContext()) {
                    runCatching { transport.invoke(ConnectorInvocation("call", JSONObject().put("method", "read").put("confirmed", true))) }
                }
            }
        }
        try {
            assertTrue(entered.await(3000, TimeUnit.MILLISECONDS))
            controller.cancel()
            assertTrue(withTimeout(2000) { task.await() }.isFailure)
        } finally { controller.cancel(); transport.close(); release.countDown(); task.cancel(); server.shutdown() }
    }

    @Test fun sseStopsAtRequestedCountAndRejectsOversizedLine() = runBlocking {
        val server = server().apply {
            createContext("/events") { exchange ->
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                val body = (1..4).joinToString("") { "data: {\"value\":$it}\n\n" }.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
            }
            createContext("/large") { exchange ->
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                val body = ("data: " + "x".repeat(70_000) + "\n\n").toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            SseConnectorTransport(server.url("/events"), null, ConnectorSecurityManager()).use { transport ->
                val result = transport.invoke(ConnectorInvocation("listen", JSONObject().put("max_events", 2)))
                assertEquals(listOf(1, 2), result.events.map { it.getInt("value") })
            }
            SseConnectorTransport(server.url("/large"), null, ConnectorSecurityManager()).use { transport ->
                val result = runCatching { transport.invoke(ConnectorInvocation("listen")) }
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("单行过大"))
            }
        } finally { server.shutdown() }
    }

    @Test fun sqliteConnectorOpensNexoCoreDatabaseAndQueriesReadOnly() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(app)
        try {
            NexoCoreDatabase.get(app).conversationDao().insertConversations(
                listOf(ConversationEntity("sqlite-core-1", "Core DB Row", false, createdAt = 1L, updatedAt = 2L)),
            )
            DatabaseRegistry.closeAllForTests(app)

            assertFalse("Legacy retired nexo.db must not exist", app.getDatabasePath("nexo.db").exists())
            assertTrue("nexo_core.db must exist", app.getDatabasePath(DatabaseRegistry.CORE_DB_NAME).isFile)

            val transport = SqliteConnectorTransport(app.applicationContext.getDatabasePath(DatabaseRegistry.CORE_DB_NAME), ConnectorSecurityManager())
            assertTrue(transport.probe().available)
            val result = transport.invoke(
                ConnectorInvocation(
                    "query",
                    JSONObject().put("sql", "SELECT id, title FROM conversations WHERE id = 'sqlite-core-1'"),
                ),
            )
            val rows = result.json.getJSONArray("rows")
            assertEquals(1, rows.length())
            assertEquals("sqlite-core-1", rows.getJSONObject(0).getString("id"))
            assertEquals("Core DB Row", rows.getJSONObject(0).getString("title"))
        } finally {
            DatabaseRegistry.deleteAllForTests(app)
        }
    }

    @Test fun openApiConnectorTransportStripsConfirmedBeforeForwardingToApiToolExecutor() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        java.io.File(app.filesDir, "capability-center/api-connectors.json").delete()
        val capturedBody = java.util.concurrent.atomic.AtomicReference<String>()
        val http = server().apply {
            createContext("/items") { exchange ->
                capturedBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
                val reply = """{"created":true}""".toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(201, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            }
            start()
        }
        try {
            val action = ApiConnectorAction(
                name = "create_item",
                description = "Create item",
                method = ApiHttpMethod.POST,
                path = "/items",
                inputSchemaJson = """{"type":"object","properties":{"title":{"type":"string"}},"required":["title"],"additionalProperties":false}""",
                bodyParameters = listOf("title"),
                requestBodyRequired = true,
                enabled = true,
                destructive = true,
            )
            val connector = ApiConnectorDefinition(
                id = "openapi-confirmed-strip",
                name = "Items API",
                baseUrl = http.url(""),
                actions = listOf(action),
            )
            ApiConnectorStore(app).upsert(connector)
            val transport = OpenApiConnectorTransport(
                context = app,
                connectorId = connector.id,
                security = ConnectorSecurityManager(),
                allowPrivateEndpoints = true,
            )

            // Destructive call without confirmed is rejected by security gate.
            val denied = runCatching {
                transport.invoke(ConnectorInvocation("create_item", JSONObject().put("title", "hello")))
            }.exceptionOrNull()
            assertTrue(denied is SecurityException)

            // Destructive call WITH confirmed=true succeeds without INVALID_ARGUMENT and strips confirmed.
            val args = JSONObject().put("title", "hello").put("confirmed", true)
            val result = transport.invoke(ConnectorInvocation("create_item", args))
            assertTrue(result.text.orEmpty(), result.success)
            assertTrue("Caller arguments must not be mutated", args.getBoolean("confirmed"))
            val bodyJson = JSONObject(requireNotNull(capturedBody.get()))
            assertEquals("hello", bodyJson.getString("title"))
            assertFalse("confirmed must not be forwarded to remote API", bodyJson.has("confirmed"))
        } finally {
            java.io.File(app.filesDir, "capability-center/api-connectors.json").delete()
            http.shutdown()
        }
    }

    @Test fun unixSocketUsesFilesystemNamespaceForSlashPathsAndAbstractOtherwise() {
        val fsAddr = UnixSocketConnectorTransport.resolveSocketAddress("/data/local/tmp/nexo.sock")
        assertEquals(LocalSocketAddress.Namespace.FILESYSTEM, fsAddr.namespace)
        assertEquals("/data/local/tmp/nexo.sock", fsAddr.name)

        val absAddr = UnixSocketConnectorTransport.resolveSocketAddress("nexo_abstract_sock")
        assertEquals(LocalSocketAddress.Namespace.ABSTRACT, absAddr.namespace)
        assertEquals("nexo_abstract_sock", absAddr.name)
    }

    @Test fun restConnectorInjectsHostBoundVaultHeadersAndBlocksRawUserCookie() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(app)
        val capturedCookie = java.util.concurrent.atomic.AtomicReference<String>()
        val http = server().apply {
            createContext("/vault-rest") { exchange ->
                capturedCookie.set(exchange.requestHeaders.getFirst("Cookie").orEmpty())
                val reply = """{"ok":true}""".toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            }
            start()
        }
        try {
            val key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it + 5).toByte() }, "AES")
            val vault = CredentialVaultRepository(app) { key }
            val entry = vault.upsert(
                CredentialVaultDraft(
                    label = "Local REST Session",
                    kind = CredentialVaultKind.WEB_SESSION,
                    hostOrUrl = http.url("/vault-rest"),
                    payload = CredentialVaultPayload(cookies = "sid=rest-ok"),
                ),
            )
            val transport = RestConnectorTransport(
                endpoint = http.url("/vault-rest"),
                bearerToken = null,
                security = ConnectorSecurityManager(),
                extraHeadersProvider = { vault.resolveRequestHeadersForUrl(http.url("/vault-rest"), entry.id) },
            )
            transport.use { active ->
                val ok = active.invoke(ConnectorInvocation("request", JSONObject().put("confirmed", true)))
                assertTrue(ok.success)
                assertEquals("sid=rest-ok", capturedCookie.get())

                // Raw user/LLM Cookie header must be rejected
                val rejected = runCatching {
                    active.invoke(
                        ConnectorInvocation(
                            "request",
                            JSONObject().put("confirmed", true).put("headers", JSONObject().put("Cookie", "evil=1")),
                        ),
                    )
                }.exceptionOrNull()
                assertTrue(rejected is IllegalArgumentException)
            }
        } finally {
            DatabaseRegistry.deleteAllForTests(app)
            http.shutdown()
        }
    }

    private fun server() = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    }
    private fun HttpServer.url(path: String) = "http://127.0.0.1:${address.port}$path"
    private fun HttpServer.shutdown() { stop(0); (executor as ExecutorService).shutdownNow() }
}
