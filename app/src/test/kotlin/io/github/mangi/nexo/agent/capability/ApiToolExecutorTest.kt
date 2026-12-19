package io.github.mangi.nexo.agent.capability

import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import javax.crypto.spec.SecretKeySpec
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ApiToolExecutorTest {
    private lateinit var server: HttpServer
    private val request = AtomicReference<CapturedRequest>()

    @Before
    fun setUp() {
        java.io.File(RuntimeEnvironment.getApplication().filesDir, "capability-center/api-connectors.json").delete()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { instance ->
            instance.createContext("/api/projects/") { exchange ->
                val body = exchange.requestBody.bufferedReader().use { it.readText() }
                request.set(
                    CapturedRequest(
                        method = exchange.requestMethod,
                        path = exchange.requestURI.rawPath,
                        query = exchange.requestURI.rawQuery,
                        trace = exchange.requestHeaders.getFirst("X-Trace"),
                        body = body,
                    ),
                )
                val response = "{\"ok\":true,\"id\":\"p1\"}".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.sendResponseHeaders(201, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            instance.start()
        }
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun executesBoundedRestCallAndRejectsUndeclaredArguments() = runBlocking {
        val connector = ApiConnectorDefinition(
            id = "api-test",
            name = "Projects",
            baseUrl = "http://127.0.0.1:${server.address.port}/api",
        )
        val action = ApiConnectorAction(
            name = "create_project",
            description = "Create",
            method = ApiHttpMethod.POST,
            path = "/projects/{projectId}",
            inputSchemaJson = """{"type":"object","properties":{"projectId":{"type":"string"},"expand":{"type":"string"},"X-Trace":{"type":"string"},"name":{"type":"string"}},"required":["projectId","name"],"additionalProperties":false}""",
            pathParameters = listOf("projectId"),
            queryParameters = listOf("expand"),
            headerParameters = listOf("X-Trace"),
            bodyParameters = listOf("name"),
            requestBodyRequired = true,
            enabled = true,
            destructive = true,
        )
        val snapshot = ApiConnectorSnapshot(
            listOf(ApiConnectorRunTool("api_test_tool", connector, action)),
        )
        ApiConnectorStore(RuntimeEnvironment.getApplication()).upsert(connector.copy(actions = listOf(action)))
        val executor = ApiToolExecutor(RuntimeEnvironment.getApplication(), snapshot, allowPrivateEndpoints = true)

        val result = executor.execute(
            AgentToolProtocol.ToolCall(
                id = "call",
                name = "api_test_tool",
                argumentsJson = """{"projectId":"a b","expand":"members","X-Trace":"trace-1","name":"Demo"}""",
            ),
        )

        val response = JSONObject(result.content)
        assertTrue(response.getBoolean("ok"))
        assertEquals(201, response.getInt("http_status"))
        assertEquals("POST", request.get().method)
        assertEquals("/api/projects/a%20b", request.get().path)
        assertEquals("expand=members", request.get().query)
        assertEquals("trace-1", request.get().trace)
        assertEquals("Demo", JSONObject(request.get().body).getString("name"))
        assertTrue(result.sensitive)

        val rejected = executor.execute(
            AgentToolProtocol.ToolCall(
                id = "call-2",
                name = "api_test_tool",
                argumentsJson = """{"projectId":"p1","name":"Demo","unknown":true}""",
            ),
        )
        val failure = JSONObject(rejected.content)
        assertFalse(failure.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", failure.getString("code"))
    }

    @Test
    fun oauth401RefreshesExactlyOnceAndRetriesTheSameRequest() = runBlocking {
        val authorizations = CopyOnWriteArrayList<String>()
        val refreshRequests = mutableListOf<Boolean>()
        server.createContext("/oauth") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val status = if (authorizations.size == 1) 401 else 200
            val response = "{\"ok\":true}".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        val connector = ApiConnectorDefinition(
            id = "api-oauth-executor",
            name = "OAuth API",
            baseUrl = "http://127.0.0.1:${server.address.port}/oauth",
            authType = ApiConnectorAuthType.OAUTH2,
            oauth = ApiOAuth2Configuration(
                authorizationEndpoint = "https://auth.example.com/authorize",
                tokenEndpoint = "https://auth.example.com/token",
                clientId = "client",
            ),
        )
        val action = ApiConnectorAction(
            name = "read",
            description = "Read",
            method = ApiHttpMethod.GET,
            path = "/read",
            inputSchemaJson = "{\"type\":\"object\"}",
            enabled = true,
            destructive = false,
        )
        val executor = ApiToolExecutor(
            context = RuntimeEnvironment.getApplication(),
            snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool("oauth_read", connector, action))),
            oauthAccessTokenProvider = { _, forceRefresh ->
                refreshRequests += forceRefresh
                if (forceRefresh) "fresh" else "stale"
            },
            allowPrivateEndpoints = true,
        )

        ApiConnectorStore(RuntimeEnvironment.getApplication()).upsert(connector.copy(actions = listOf(action)))

        val result = executor.execute(
            AgentToolProtocol.ToolCall("retry", "oauth_read", "{}"),
        )

        val payload = JSONObject(result.content)
        assertTrue(payload.getBoolean("ok"))
        assertEquals(200, payload.getInt("http_status"))
        assertEquals(listOf("Bearer stale", "Bearer fresh"), authorizations)
        assertEquals(listOf(false, true), refreshRequests)
    }

    @Test fun writeWithOAuth401IsSentOnceAndReturnsUnknownOutcome() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val refreshes = mutableListOf<Boolean>()
        server.createContext("/write401") { exchange ->
            val number = calls.incrementAndGet()
            exchange.requestBody.use { it.readBytes() }
            exchange.sendResponseHeaders(if (number == 1) 401 else 200, -1)
            exchange.close()
        }
        val action = ApiConnectorAction("create", "Create", ApiHttpMethod.POST, "/write401",
            """{"type":"object"}""", enabled = true)
        val connector = ApiConnectorDefinition("write-401", "Write fixture",
            baseUrl = "http://127.0.0.1:${server.address.port}", authType = ApiConnectorAuthType.OAUTH2,
            oauth = ApiOAuth2Configuration("https://auth.example.com/authorize", "https://auth.example.com/token", "fixture"),
            actions = listOf(action))
        val context = RuntimeEnvironment.getApplication()
        ApiConnectorStore(context).upsert(connector)
        val snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool("fixture_write", connector, action)))
        ApiToolExecutor(context, snapshot, oauthAccessTokenProvider = { _, force ->
            refreshes += force
            "fixture-token"
        }, allowPrivateEndpoints = true).use { executor ->
            val receipt = JSONObject(executor.execute(AgentToolProtocol.ToolCall("write", "fixture_write", "{}")).content)
            assertEquals("ACTION_OUTCOME_UNKNOWN", receipt.getString("code"))
            assertTrue(receipt.getBoolean("outcome_unknown"))
            assertEquals(401, receipt.getInt("http_status"))
        }
        assertEquals(1, calls.get())
        assertEquals(listOf(false), refreshes)
    }

    @Test fun uncertainWritesAreNotResentAfterRetryHintOrBrokenResponse() = runBlocking {
        for ((method, breakResponse) in listOf(ApiHttpMethod.POST to false, ApiHttpMethod.DELETE to false,
            ApiHttpMethod.POST to true)) {
            val name = "${method.lowercase()}-$breakResponse"
            val calls = java.util.concurrent.atomic.AtomicInteger()
            server.createContext("/$name") { exchange ->
                val number = calls.incrementAndGet()
                exchange.requestBody.use { it.readBytes() }
                if (breakResponse) {
                    exchange.sendResponseHeaders(200, 100)
                    exchange.responseBody.write(byteArrayOf('{'.code.toByte()))
                } else {
                    exchange.responseHeaders.set("Retry-After", "0")
                    exchange.sendResponseHeaders(if (number == 1) 503 else 200, -1)
                }
                runCatching { exchange.close() }
            }
            val action = ApiConnectorAction("write", "Fixture", method, "/$name",
                """{"type":"object"}""", enabled = true, destructive = true)
            val context = RuntimeEnvironment.getApplication()
            val connector = ApiConnectorDefinition("fixture-$name", "Write fixture",
                baseUrl = "http://127.0.0.1:${server.address.port}", actions = listOf(action))
            ApiConnectorStore(context).upsert(connector)
            val snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool("fixture_write", connector, action)))
            ApiToolExecutor(context, snapshot, baseClient = okhttp3.OkHttpClient.Builder()
                .readTimeout(2, java.util.concurrent.TimeUnit.SECONDS).build(), allowPrivateEndpoints = true).use { executor ->
                val receipt = JSONObject(executor.execute(AgentToolProtocol.ToolCall("write", "fixture_write", "{}")).content)
                assertEquals(name, "ACTION_OUTCOME_UNKNOWN", receipt.getString("code"))
                assertTrue(receipt.getBoolean("outcome_unknown"))
            }
            assertEquals(name, 1, calls.get())
        }
    }

    @Test fun cancellingTheRunClosesAnInFlightBodyAndRejectsAnyLaterExternalCall() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val finishServer = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        server.createContext("/blocking") { exchange ->
            calls.incrementAndGet()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0)
            try {
                exchange.responseBody.write('{'.code); exchange.responseBody.flush(); entered.countDown()
                finishServer.await(5, java.util.concurrent.TimeUnit.SECONDS)
            } finally { exchange.close() }
        }
        val connector = ApiConnectorDefinition("cancel-test", "Blocking API", baseUrl = "http://127.0.0.1:${server.address.port}/blocking")
        val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/read", "{\"type\":\"object\"}", enabled = true, destructive = false)
        ApiConnectorStore(RuntimeEnvironment.getApplication()).upsert(connector.copy(actions = listOf(action)))
        val executor = ApiToolExecutor(RuntimeEnvironment.getApplication(), ApiConnectorSnapshot(listOf(ApiConnectorRunTool("api_blocking", connector, action))), allowPrivateEndpoints = true)
        val router = io.github.mangi.nexo.agent.mcp.RoutingToolExecutor(AgentToolProtocol.ToolExecutor { error("Unexpected local call") }, listOf(executor))
        val controller = io.github.mangi.nexo.agent.runtime.AgentRunController()
        val binding = controller.register(router::close)
        val call = AgentToolProtocol.ToolCall("call", "api_blocking", "{}")
        val result = java.util.concurrent.FutureTask { runBlocking { router.execute(call) } }
        val worker = Thread(result, "api-cancel-test").apply { start() }
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            controller.cancel()
            val response = JSONObject(result.get(3, java.util.concurrent.TimeUnit.SECONDS).content)
            assertFalse(response.getBoolean("ok"))
            assertEquals("API_EXECUTOR_CLOSED", response.getString("code"))
            assertEquals("API_EXECUTOR_CLOSED", JSONObject(router.execute(call.copy(id = "later")).content).getString("code"))
            assertEquals(1, calls.get())
        } finally { binding.close(); router.close(); finishServer.countDown(); worker.join(3000) }
    }

    @Test fun disconnectRevokesCredentialFromAnAlreadyCreatedRunSnapshot() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val secrets = McpSecretStore(context) { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
        val connector = ApiConnectorDefinition(
            id = "api-revoked-snapshot",
            name = "Revoked API",
            baseUrl = "http://127.0.0.1:${server.address.port}/api",
            authType = ApiConnectorAuthType.BEARER,
        )
        ApiConnectorStore(context).upsert(connector)
        secrets.setBearerToken(apiConnectorSecretKey(connector.id), "private-token")
        val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/projects/item",
            "{\"type\":\"object\"}", enabled = true, destructive = false)
        val executor = ApiToolExecutor(context, ApiConnectorSnapshot(listOf(ApiConnectorRunTool("revoked_read", connector, action))), secretStore = secrets, allowPrivateEndpoints = true)

        ApiConnectorService(context, connectorStore = ApiConnectorStore(context), secretStore = secrets).disconnect(connector.id)
        val result = JSONObject(executor.execute(AgentToolProtocol.ToolCall("after-disconnect", "revoked_read", "{}")).content)

        assertFalse(result.getBoolean("ok"))
        assertEquals("API_CREDENTIAL_REVOKED", result.getString("code"))
        assertEquals(null, request.get())
        executor.close()
    }

    @Test fun deletingAnonymousConnectorRevokesAnExistingSnapshot() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/projects/item",
            "{\"type\":\"object\"}", enabled = true, destructive = false)
        val connector = ApiConnectorDefinition("anonymous-snapshot", "Anonymous API",
            baseUrl = "http://127.0.0.1:${server.address.port}/api", actions = listOf(action))
        val store = ApiConnectorStore(context)
        store.upsert(connector)
        ApiToolExecutor(context, ApiConnectorSnapshot(listOf(ApiConnectorRunTool("anonymous_read", connector, action))), allowPrivateEndpoints = true).use { executor ->
            store.delete(connector.id)
            val result = JSONObject(executor.execute(AgentToolProtocol.ToolCall("deleted", "anonymous_read", "{}")).content)
            assertEquals("API_CREDENTIAL_REVOKED", result.getString("code"))
            assertEquals(null, request.get())
        }
    }

    @Test fun accountReplacementDuring401NeverRefreshesOrRetriesWithTheNewGrant() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/read", "{}", enabled = true, destructive = false)
        val connector = ApiConnectorDefinition("oauth-switch", "OAuth", baseUrl = "https://example.org",
            authType = ApiConnectorAuthType.OAUTH2, actions = listOf(action),
            oauth = ApiOAuth2Configuration("https://auth.example.org/start", "https://auth.example.org/token", "client"))
        val frozen = ApiConnectorStore(context).upsert(connector).single()
        val key = apiConnectorSecretKey(frozen.id)
        val secrets = McpSecretStore(context) { SecretKeySpec(ByteArray(32) { 8 }, "AES") }
        secrets.setBearerToken(key, JSONObject().put("accessToken", "first").put("refreshToken", "a").toString())
        val requests = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request().url.host
            secrets.setBearerToken(key, JSONObject().put("accessToken", "second").put("refreshToken", "b").toString())
            okhttp3.Response.Builder().protocol(okhttp3.Protocol.HTTP_1_1).request(chain.request())
                .message("Unauthorized").code(401).body("{}".toResponseBody()).build()
        }.build()
        val tool = ApiConnectorRunTool("oauth_switch", frozen, frozen.actions.single())
        ApiToolExecutor(context, ApiConnectorSnapshot(listOf(tool)), baseClient = client, secretStore = secrets).use { executor ->
            val receipt = JSONObject(executor.execute(AgentToolProtocol.ToolCall("switch", tool.modelName, "{}")).content)
            assertEquals("API_CREDENTIAL_REVOKED", receipt.getString("code"))
            assertEquals(listOf("example.org"), requests)
            assertEquals("second", JSONObject(requireNotNull(secrets.bearerToken(key))).getString("accessToken"))
        }
    }

    @Test fun removingConnectorDuring401ResponsePreventsRefreshAndRetry() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = ApiConnectorStore(context)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val refreshes = java.util.concurrent.atomic.AtomicInteger()
        val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/read", "{\"type\":\"object\"}", enabled = true, destructive = false)
        val connector = ApiConnectorDefinition("oauth-remove-on-401", "OAuth API", baseUrl = "http://127.0.0.1:${server.address.port}/revoke",
            authType = ApiConnectorAuthType.OAUTH2, oauth = ApiOAuth2Configuration("https://auth.example.com/authorize", "https://auth.example.com/token", "client"), actions = listOf(action))
        store.upsert(connector)
        server.createContext("/revoke") { exchange ->
            calls.incrementAndGet()
            store.delete(connector.id)
            exchange.sendResponseHeaders(401, -1)
            exchange.close()
        }
        ApiToolExecutor(context, ApiConnectorSnapshot(listOf(ApiConnectorRunTool("oauth_revoke", connector, action))),
            oauthAccessTokenProvider = { _, force -> if (force) refreshes.incrementAndGet(); "old-token" }, allowPrivateEndpoints = true).use { executor ->
            val result = JSONObject(executor.execute(AgentToolProtocol.ToolCall("revoked", "oauth_revoke", "{}")).content)
            assertEquals("API_CREDENTIAL_REVOKED", result.getString("code"))
            assertEquals(1, calls.get())
            assertEquals(0, refreshes.get())
        }
    }

    @Test
    fun coroutineCancellationAbortsInFlightOkHttpCallAndRethrowsCancellationException() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.createContext("/slow-cancel") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0)
            try {
                exchange.responseBody.write('{'.code)
                exchange.responseBody.flush()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            } finally {
                runCatching { exchange.close() }
            }
        }
        val context = RuntimeEnvironment.getApplication()
        val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/read", "{\"type\":\"object\"}", enabled = true, destructive = false)
        val connector = ApiConnectorDefinition("cancel-coro", "Slow API", baseUrl = "http://127.0.0.1:${server.address.port}/slow-cancel", actions = listOf(action))
        ApiConnectorStore(context).upsert(connector)
        val snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool("api_slow_cancel", connector, action)))
        ApiToolExecutor(context, snapshot, allowPrivateEndpoints = true).use { executor ->
            var caught: Throwable? = null
            val job = async(Dispatchers.IO) {
                try {
                    executor.execute(AgentToolProtocol.ToolCall("c-1", "api_slow_cancel", "{}"))
                } catch (e: Throwable) {
                    caught = e
                    throw e
                }
            }
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                job.cancelAndJoin()
                assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun failClosedSsrfGuardBlocksPrivateLoopbackMetadataSchemesDnsAndRedirects() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val service = ApiConnectorService(context)
        val blockedSpecUrls = listOf(
            "file:///etc/passwd",
            "gopher://127.0.0.1:70/",
            "https://localhost/openapi.json",
            "https://127.0.0.1/openapi.json",
            "https://[::1]/openapi.json",
            "https://10.0.0.1/openapi.json",
            "https://172.16.5.4/openapi.json",
            "https://192.168.1.20/openapi.json",
            "https://169.254.169.254/latest/meta-data/",
            "https://[fe80::1]/openapi.json",
            "https://0.0.0.0/openapi.json",
            "https://100.64.0.1/openapi.json",
            "https://[fc00::1]/openapi.json",
        )
        for (specUrl in blockedSpecUrls) {
            val error = runCatching {
                service.importOpenApi("Bad", specUrl, ApiConnectorAuthType.NONE, "", "")
            }.exceptionOrNull() as? ApiConnectorException
            assertEquals("Expected SSRF_BLOCKED for $specUrl", ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED, error?.code)
        }

        // ApiToolExecutor blocks localhost/private endpoints by default (allowPrivateEndpoints = false).
        val loopbackHits = AtomicInteger()
        server.createContext("/ssrf-probe") { exchange ->
            loopbackHits.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/ssrf-probe", "{\"type\":\"object\"}", enabled = true, destructive = false)
        val loopbackConnector = ApiConnectorDefinition("ssrf-loopback", "Loopback", baseUrl = "http://127.0.0.1:${server.address.port}", actions = listOf(action))
        ApiConnectorStore(context).upsert(loopbackConnector)
        ApiToolExecutor(context, ApiConnectorSnapshot(listOf(ApiConnectorRunTool("api_ssrf", loopbackConnector, action)))).use { executor ->
            val result = JSONObject(executor.execute(AgentToolProtocol.ToolCall("ssrf-1", "api_ssrf", "{}")).content)
            assertFalse(result.getBoolean("ok"))
            assertEquals(ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED, result.getString("code"))
            assertEquals(0, loopbackHits.get())
        }

        // DNS resolving to private/metadata IP is blocked fail-closed.
        val privateDnsClient = OkHttpClient.Builder()
            .dns(Dns { listOf(InetAddress.getByName("10.0.0.8")) })
            .build()
        val publicConnector = ApiConnectorDefinition("ssrf-dns", "Rebind", baseUrl = "https://api.public.example", actions = listOf(action))
        ApiConnectorStore(context).upsert(publicConnector)
        ApiToolExecutor(
            context = context,
            snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool("api_ssrf_dns", publicConnector, action))),
            baseClient = privateDnsClient,
        ).use { executor ->
            val result = JSONObject(executor.execute(AgentToolProtocol.ToolCall("ssrf-dns", "api_ssrf_dns", "{}")).content)
            assertFalse(result.getBoolean("ok"))
            assertEquals(ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED, result.getString("code"))
        }

        // Redirect target pointing to cloud metadata is rejected and never followed.
        val redirectError = runCatching {
            ApiConnectorSsrfGuard.validateRedirectTarget(
                currentUrl = okhttp3.HttpUrl.Builder().scheme("https").host("api.public.example").build(),
                locationHeader = "http://169.254.169.254/latest/meta-data/",
            )
        }.exceptionOrNull() as? ApiConnectorException
        assertEquals(ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED, redirectError?.code)
    }

    @Test
    fun vaultWebSessionInjectsHostBoundCookieAndFormBodyAndSupportsManualTestAction() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        val capturedCookie = AtomicReference<String>()
        val capturedContentType = AtomicReference<String>()
        val capturedBody = AtomicReference<String>()
        server.createContext("/vault-form") { exchange ->
            capturedCookie.set(exchange.requestHeaders.getFirst("Cookie").orEmpty())
            capturedContentType.set(exchange.requestHeaders.getFirst("Content-Type").orEmpty())
            capturedBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val reply = """{"ok":true}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        try {
            val key = SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")
            val vault = CredentialVaultRepository(context) { key }
            val entry = vault.upsert(
                CredentialVaultDraft(
                    label = "Local Session",
                    kind = CredentialVaultKind.WEB_SESSION,
                    hostOrUrl = "http://127.0.0.1:${server.address.port}",
                    payload = CredentialVaultPayload(cookies = "session=secret-cookie"),
                ),
            )
            val action = ApiConnectorAction(
                name = "post_form",
                description = "Submit form",
                method = ApiHttpMethod.POST,
                path = "/vault-form",
                inputSchemaJson = """{"type":"object","properties":{"field":{"type":"string"}},"required":["field"],"additionalProperties":false}""",
                bodyParameters = listOf("field"),
                requestBodyRequired = true,
                enabled = false,
                destructive = true,
                contentType = "application/x-www-form-urlencoded",
            )
            val connector = ApiConnectorDefinition(
                id = "api-vault-form",
                name = "Vault Form API",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                authType = ApiConnectorAuthType.WEB_SESSION,
                actions = listOf(action),
                vaultEntryId = entry.id,
                allowPrivateEndpoints = true,
            )
            ApiConnectorStore(context).upsert(connector)
            val service = ApiConnectorService(context, vaultRepository = vault)
            assertTrue(service.credentialAvailable(connector))
            val result = JSONObject(service.testAction(connector.id, "post_form", """{"field":"hello world"}""").content)
            assertTrue(result.getBoolean("ok"))
            assertEquals("session=secret-cookie", capturedCookie.get())
            assertTrue(capturedContentType.get().contains("application/x-www-form-urlencoded"))
            assertEquals("field=hello+world", capturedBody.get())
        } finally {
            DatabaseRegistry.deleteAllForTests(context)
        }
    }

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val query: String?,
        val trace: String?,
        val body: String,
    )
}
