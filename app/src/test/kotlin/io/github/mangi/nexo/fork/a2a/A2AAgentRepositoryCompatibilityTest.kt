package io.github.mangi.nexo.fork.a2a

import android.app.Application
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class A2AAgentRepositoryCompatibilityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun isolateDatabase() = A2ADatabase.closeForTests()
    @After fun closeDatabase() = A2ADatabase.closeForTests()

    @Test fun streamingReceiptIsDurableBeforeCompletionAndTheStreamIsKeptOpen() = runBlocking {
        val release = CountDownLatch(1)
        val receipt = CountDownLatch(1)
        val sends = AtomicInteger()
        val reads = AtomicInteger()
        val server = server().apply {
            createContext("/a2a") { exchange ->
                val request = JSONObject(exchange.requestBody.bufferedReader().readText())
                val id = request.getString("id")
                if (request.getString("method") == "GetTask") {
                    reads.incrementAndGet()
                    val body = envelope(id, task("TASK_STATE_COMPLETED", "final answer")).toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                } else {
                    sends.incrementAndGet()
                    assertEquals("SendStreamingMessage", request.getString("method"))
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { output ->
                        output.write("data: ${envelope(id, JSONObject().put("task", task("TASK_STATE_SUBMITTED")))}\n\n".toByteArray())
                        output.flush()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        output.write("data: ${envelope(id, JSONObject().put("statusUpdate", JSONObject()
                            .put("taskId", "remote-task").put("contextId", "remote-context")
                            .put("status", JSONObject().put("state", "TASK_STATE_COMPLETED"))))}\n\n".toByteArray())
                        output.flush()
                    }
                }
            }
            start()
        }
        try {
            val dao = A2ADatabase.get(context).dao()
            val peer = peer(server.address.port)
            dao.upsertAgent(peer)
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(peer.endpointUrl)).use { client ->
                val repository = A2AAgentRepository(context, client, dao)
                val pending = async(Dispatchers.IO) {
                    repository.sendMessage(peer.id, message(), "local-task", returnImmediately = true,
                        preventReplay = true, onTaskReceived = { receipt.countDown() })
                }
                try {
                    assertTrue(receipt.await(3, TimeUnit.SECONDS))
                    assertEquals("remote-task", dao.task("local-task")!!.remoteTaskId)
                    assertFalse("Do not disconnect Hermes after its initial receipt", pending.isCompleted)
                    release.countDown()
                    val result = withTimeout(3000) { pending.await() }
                    assertEquals("final answer", result.task!!.resultText())
                    assertEquals(1, sends.get())
                    assertEquals(1, reads.get())
                } finally { release.countDown(); pending.cancel() }
            }
        } finally { release.countDown(); server.shutdown() }
    }

    @Test fun onlyExplicitUnsupportedMethodAllowsANonStreamingFallback() = runBlocking {
        for (unsupported in listOf(true, false)) {
            val sends = AtomicInteger()
            val server = server().apply {
                createContext("/a2a") { exchange ->
                    sends.incrementAndGet()
                    val request = JSONObject(exchange.requestBody.bufferedReader().readText())
                    val result = if (request.getString("method") == "SendMessage") {
                        envelope(request.getString("id"), JSONObject().put("task", task("TASK_STATE_COMPLETED")))
                    } else if (unsupported) {
                        JSONObject().put("jsonrpc", "2.0").put("id", request.getString("id"))
                            .put("error", JSONObject().put("code", -32601).put("message", "Method not found")).toString()
                    } else "invalid response"
                    val body = result.toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }
            try {
                val dao = A2ADatabase.get(context).dao()
                val peer = peer(server.address.port).copy(id = "peer-$unsupported")
                dao.upsertAgent(peer)
                A2AHttpClient(a2aPeerPolicyForManualEndpoint(peer.endpointUrl)).use { client ->
                    val result = runCatching {
                        A2AAgentRepository(context, client, dao).sendMessage(peer.id, message(), "local-$unsupported", true, true)
                    }
                    assertEquals(unsupported, result.isSuccess)
                    assertEquals(if (unsupported) 2 else 1, sends.get())
                    if (!unsupported) assertEquals("SEND_UNCONFIRMED", dao.task("local-false")!!.errorCode)
                }
            } finally { server.shutdown() }
        }
    }

    @Test fun userNameSurvivesRemoteRenamesAndCanReturnToFollowingTheCard() = runBlocking {
        val remoteName = java.util.concurrent.atomic.AtomicReference("Remote")
        val server = server()
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/card") { exchange ->
            val card = JSONObject(fixtureCard("$base/rpc")).put("name", remoteName.get())
                .put("_nexoLocalDisplayName", true)
            val body = card.toString().toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "$base/card"
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(url)).use { client ->
                val first = A2AAgentRepository(context, client)
                val saved = first.discoverAndAddAgent("Remote", url)
                A2ADatabase.closeForTests()
                val repository = A2AAgentRepository(context, client)
                remoteName.set("Server two")
                assertEquals("Remote", repository.refreshAgentCard(saved.id).displayName)
                repository.updateAgentConnection(saved.id, "Home PC", null)
                remoteName.set("Home PC")
                repository.refreshAgentCard(saved.id)
                remoteName.set("Server three")
                assertEquals("Home PC", repository.refreshAgentCard(saved.id).displayName)
                val automatic = repository.updateAgentConnection(saved.id, "", null)
                assertEquals("Server three", automatic.displayName)
                repository.updateAgentConnection(saved.id, automatic.displayName, automatic.endpointUrl)
                remoteName.set("Server four")
                assertEquals("Server four", repository.refreshAgentCard(saved.id).displayName)
                assertEquals(saved.id, repository.observeAgents().first().single().id)
            }
        } finally { server.shutdown() }
    }

    @Test fun streamUpdatesAreBoundToBothThePeerAndTheRemoteTask() = runBlocking {
        val dao = A2ADatabase.get(context).dao()
        val peer = peer(43897)
        val another = peer.copy(id = "another", cardUrl = "http://127.0.0.1:43898/card",
            endpointUrl = "http://127.0.0.1:43898/a2a")
        dao.upsertAgent(peer)
        dao.upsertAgent(another)
        val original = A2ATaskEntity("local-stream", peer.id, "remote-task", "remote-context", "WORKING",
            null, false, null, null, null, 1, 1)
        dao.upsertTask(original)
        A2AHttpClient(a2aPeerPolicyForManualEndpoint(peer.cardUrl)).use { client ->
            val repo = A2AAgentRepository(context, client, dao)
            fun event(id: String) = A2AStreamResponse(statusUpdate = A2ATaskStatusUpdateEvent(
                id, "remote-context", A2ATaskStatus(A2ATaskState.COMPLETED),
            ))
            for ((source, id) in listOf(another.id to "remote-task", peer.id to "other-task")) {
                val failure = runCatching { repo.applyStreamEvent(source, original.localId, event(id)) }.exceptionOrNull()
                assertTrue(failure is A2AProtocolException)
                assertEquals(original, dao.task(original.localId))
                assertTrue(repo.observeEvents(original.localId).first().isEmpty())
            }
            repo.applyStreamEvent(peer.id, original.localId, event("remote-task"))
            assertEquals("COMPLETED", dao.task(original.localId)?.state)
        }
    }

    @Test fun wrongTaskInStatusOrCancellationCannotReplaceTheOriginalReceipt() = runBlocking {
        val count = AtomicInteger()
        val server = server().apply {
            createContext("/a2a") { exchange ->
                val rpc = JSONObject(exchange.requestBody.bufferedReader().readText())
                val answer = task("TASK_STATE_COMPLETED", "result").put("id", if (count.incrementAndGet() <= 2) "other-task" else "remote-task")
                val bytes = envelope(rpc.getString("id"), answer).toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val dao = A2ADatabase.get(context).dao()
            val peer = peer(server.address.port)
            dao.upsertAgent(peer)
            val original = A2ATaskEntity("local", peer.id, "remote-task", "remote-context", "WORKING", null, false, null, null, null, 1, 1)
            dao.upsertTask(original)
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(peer.cardUrl)).use { client ->
                val repo = A2AAgentRepository(context, client, dao)
                assertTrue(runCatching { repo.getTask(peer.id, original.localId) }.exceptionOrNull() is A2AProtocolException)
                assertEquals(original, dao.task(original.localId))
                assertTrue(runCatching { repo.cancelTask(peer.id, original.localId) }.exceptionOrNull() is A2AProtocolException)
                val uncertain = requireNotNull(dao.task(original.localId))
                assertTrue(uncertain.cancelUnconfirmed)
                assertEquals(original.remoteTaskId, uncertain.remoteTaskId)
                assertEquals(original.state, uncertain.state)
                assertTrue(repo.observeEvents(original.localId).first().isEmpty())
                assertEquals("remote-task", repo.getTask(peer.id, original.localId).id)
                assertEquals("COMPLETED", dao.task(original.localId)?.state)
                assertEquals(3, count.get())
            }
        } finally { server.shutdown() }
    }

    @Test fun streamIgnoresAnotherTasksStatusAndArtifactAfterAValidReceipt() = runBlocking {
        for (isArtifact in listOf(false, true)) {
            val requests = AtomicInteger()
            val server = server().apply {
                createContext("/a2a") { exchange ->
                    requests.incrementAndGet()
                    val rpcId = JSONObject(exchange.requestBody.bufferedReader().readText()).getString("id")
                    val other = JSONObject().put("taskId", "other").put("contextId", "remote-context")
                    val update = if (isArtifact) {
                        other.put("artifact", JSONObject().put("artifactId", "wrong-file").put("parts",
                            org.json.JSONArray().put(JSONObject().put("text", "other user's output"))))
                        JSONObject().put("artifactUpdate", other)
                    } else JSONObject().put("statusUpdate", other.put("status", JSONObject().put("state", "TASK_STATE_COMPLETED")))
                    val events = listOf(JSONObject().put("task", task("TASK_STATE_WORKING")), update)
                    val body = events.joinToString("") { "data: ${envelope(rpcId, it)}\n\n" }.toByteArray()
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }
            try {
                val dao = A2ADatabase.get(context).dao()
                val peer = peer(server.address.port).copy(id = "peer-$isArtifact")
                dao.upsertAgent(peer)
                val local = "local-$isArtifact"
                A2AHttpClient(a2aPeerPolicyForManualEndpoint(peer.cardUrl)).use { client ->
                    val repo = A2AAgentRepository(context, client, dao)
                    val response = repo.sendMessage(peer.id, message(), clientTaskId = local, returnImmediately = true, preventReplay = true)
                    assertEquals(A2ATaskState.WORKING, response.task?.status?.state)
                    assertEquals("remote-task", dao.task(local)?.remoteTaskId)
                    assertEquals("WORKING", dao.task(local)?.state)
                    assertTrue(repo.observeArtifacts(local).first().isEmpty())
                    assertEquals(listOf("task"), repo.observeEvents(local).first().map { it.kind })
                    assertEquals(1, requests.get())
                }
            } finally { server.shutdown() }
        }
    }

    @Test fun explicitEndpointOverrideSurvivesCardRefresh() = runBlocking {
        var declaredEndpoint = "http://100.110.70.49:9900/"
        val server = server().apply {
            createContext("/card") { exchange ->
                val body = """{"name":"Hermes fixture","description":"fixture","version":"1.0","supportedInterfaces":[{"url":"$declaredEndpoint","protocolBinding":"JSONRPC","protocolVersion":"1.0"}],"defaultInputModes":["text/plain"],"defaultOutputModes":["text/plain"],"skills":[]}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            val cardUrl = "http://127.0.0.1:${server.address.port}/card"
            val endpoint = "http://127.0.0.1:${server.address.port}/a2a"
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(cardUrl)).use { client ->
                val repository = A2AAgentRepository(context, client)
                assertTrue(runCatching { repository.discoverAndAddAgent("", cardUrl) }.isFailure)
                val added = repository.discoverAndAddAgent("", cardUrl, endpointOverride = endpoint)
                assertEquals(endpoint, added.endpointUrl)
                declaredEndpoint = "http://100.110.70.50:9900/"
                assertEquals(endpoint, repository.refreshAgentCard(added.id).endpointUrl)
            }
        } finally { server.shutdown() }
    }

    @Test fun editingExistingPairingKeepsItsTaskOwnershipAndCredentialWithoutAllowingANewHost() = runBlocking {
        val dao = A2ADatabase.get(context).dao()
        val secrets = A2ASecretStore(context) { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
        val alias = secrets.save("fixture-existing-credential", "fixture-secret")
        val saved = peer(9900).copy(
            id = "existing-pairing",
            cardUrl = "http://127.0.0.1:9900/card",
            endpointUrl = "http://100.110.70.49:9900/",
            authSecretAlias = alias,
            enabled = false,
            cardJson = """{"name":"Hermes fixture","description":"fixture","version":"1.0","supportedInterfaces":[{"url":"http://100.110.70.49:9900/","protocolBinding":"JSONRPC","protocolVersion":"1.0"}],"defaultInputModes":["text/plain"],"defaultOutputModes":["text/plain"],"skills":[]}""",
        )
        dao.upsertAgent(saved)
        dao.upsertTask(A2ATaskEntity("kept-local-task", saved.id, "kept-remote-task", "kept-context", "COMPLETED",
            null, false, null, null, null, 1, 1))
        A2AHttpClient(a2aPeerPolicyForManualEndpoint(saved.cardUrl)).use { client ->
            val repository = A2AAgentRepository(context, client, dao, secrets)
            val edited = repository.updateAgentConnection(saved.id, "Repaired Hermes", "http://127.0.0.1:9900/", bearerToken = "")
            assertEquals(saved.id, edited.id)
            assertEquals("http://127.0.0.1:9900/", edited.endpointUrl)
            assertEquals(alias, edited.authSecretAlias)
            assertEquals("fixture-secret", secrets.load(edited.authSecretAlias))
            assertFalse(edited.enabled)
            assertEquals(saved.id, dao.task("kept-local-task")!!.agentId)
            assertEquals(saved.id, dao.observeAgents().first().single().id)
            assertTrue(runCatching {
                repository.updateAgentConnection(saved.id, "wrong host", "http://127.0.0.2:9900/", bearerToken = "must-not-save")
            }.isFailure)
            assertEquals("fixture-secret", secrets.load(alias))
            assertEquals("http://127.0.0.1:9900/", dao.agent(saved.id)!!.endpointUrl)
        }
    }

    @Test fun credentialOnlyEditInvalidatesFrozenCallsAndFreshCallsUseReplacementToken() = runBlocking {
        val headers = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = server().apply {
            createContext("/a2a") { exchange ->
                headers.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
                val request = JSONObject(exchange.requestBody.bufferedReader().readText())
                val body = envelope(request.getString("id"), JSONObject().put("task", task("TASK_STATE_COMPLETED"))).toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            val endpoint = "http://127.0.0.1:${server.address.port}/a2a"
            val card = fixtureCard(endpoint)
            val dao = A2ADatabase.get(context).dao()
            val secrets = A2ASecretStore(context) { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
            val alias = secrets.save("fixture-rotate", "old-fixture")
            val original = peer(server.address.port).copy(displayName = "Remote", cardJson = card, authSecretAlias = alias)
            dao.upsertAgent(original)
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(endpoint)).use { client ->
                val repository = A2AAgentRepository(context, client, dao, secrets)
                val baseline = repository.updateAgentConnection(original.id, original.displayName, null)
                val old = A2AAgentRepository(context, client, dao, secrets, boundPeer = baseline)
                old.sendMessage(original.id, message())
                val edited = repository.updateAgentConnection(original.id, original.displayName, null, "new-fixture")
                assertEquals(baseline, edited.copy(authSecretAlias = alias, updatedAt = baseline.updatedAt))
                assertNotEquals(alias, edited.authSecretAlias)
                assertNull(secrets.load(alias))
                assertTrue(runCatching { old.sendMessage(original.id, message(), "blocked", preventReplay = true) }
                    .exceptionOrNull() is A2AProtocolException)
                assertNull(dao.task("blocked"))
                val fresh = A2AAgentRepository(context, client, dao, secrets, boundPeer = edited)
                fresh.sendMessage(edited.id, message())
                assertEquals(listOf("Bearer old-fixture", "Bearer new-fixture"), headers.toList())
            }
        } finally { server.shutdown() }
    }

    @Test fun endpointEditDuringStreamingFailureBlocksOldFallbackAndFreshSendUsesNewEndpoint() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = server()
        val root = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            paths.add(exchange.requestURI.path)
            val req = JSONObject(exchange.requestBody.bufferedReader().readText())
            val id = req.getString("id")
            val response = if (req.getString("method") != "SendMessage") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject()
                    .put("code", -32601).put("message", "Method not found")).toString()
            } else envelope(id, JSONObject().put("task", task("TASK_STATE_COMPLETED")))
            val body = response.toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val original = peer(server.address.port).copy(cardJson = JSONObject(fixtureCard("$root/a2a"))
                .put("capabilities", JSONObject().put("streaming", true)).toString())
            val dao = A2ADatabase.get(context).dao()
            dao.upsertAgent(original)
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(original.endpointUrl)).use { client ->
                val old = A2AAgentRepository(context, client, dao, boundPeer = original)
                val started = async(Dispatchers.IO) {
                    runCatching { old.sendMessage(original.id, message(), returnImmediately = true) }
                }
                val edited = try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    A2AAgentRepository(context, client).updateAgentConnection(original.id, "edited", "$root/new")
                } finally { release.countDown() }
                assertTrue(started.await().exceptionOrNull() is A2AProtocolException)
                assertEquals(listOf("/a2a"), paths.toList())
                A2AAgentRepository(context, client, dao, boundPeer = edited).sendMessage(edited.id, message())
                assertEquals(listOf("/a2a", "/new"), paths.toList())
            }
        } finally { release.countDown(); server.shutdown() }
    }

    @Test fun lateCardRefreshCannotReenableDisabledConnection() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = server()
        val endpoint = "http://127.0.0.1:${server.address.port}/a2a"
        val card = fixtureCard(endpoint)
        server.createContext("/card") { exchange ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            val body = card.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val source = peer(server.address.port).copy(cardJson = card)
            val dao = A2ADatabase.get(context).dao()
            dao.upsertAgent(source)
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(endpoint)).use { client ->
                val repository = A2AAgentRepository(context, client)
                val refresh = async(Dispatchers.IO) { runCatching { repository.refreshAgentCard(source.id) } }
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    repository.setAgentEnabled(source.id, false)
                } finally { release.countDown() }
                assertTrue(refresh.await().exceptionOrNull() is A2AProtocolException)
                assertFalse(dao.agent(source.id)!!.enabled)
                repository.setAgentEnabled(source.id, true)
                assertTrue(repository.refreshAgentCard(source.id).enabled)
            }
        } finally { release.countDown(); server.shutdown() }
    }

    @Test fun settingsSaveAndRefreshRetainPeerIdentityAndBlankCredentialEdits() = runBlocking {
        val server = server()
        val root = "http://127.0.0.1:${server.address.port}"
        val card = "$root/card"
        val endpoint = "$root/a2a"
        val dao = A2ADatabase.get(context).dao()
        val secrets = A2ASecretStore(context) { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
        server.createContext("/card") { exchange ->
            val bytes = fixtureCard(endpoint).toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val peers = A2APeerConnections { client -> A2AAgentRepository(context, client, dao, secrets) }
            val saved = peers.save(null, "Work", card, "", "fixture-token")
            val edited = peers.save(saved, "Office", card, " ", " ")
            val refreshed = peers.refresh(edited)
            assertEquals(saved.id, refreshed.id)
            assertEquals("Office", refreshed.displayName)
            assertEquals(saved.authSecretAlias, refreshed.authSecretAlias)
            assertEquals("fixture-token", secrets.load(refreshed.authSecretAlias))
            assertEquals(endpoint, refreshed.endpointUrl)
        } finally {
            server.shutdown()
        }
    }

    private fun fixtureCard(endpoint: String) =
        """{"name":"Remote","description":"fixture","version":"1.0","supportedInterfaces":[{"url":"$endpoint","protocolBinding":"JSONRPC","protocolVersion":"1.0"}],"defaultInputModes":["text/plain"],"defaultOutputModes":["text/plain"],"skills":[]}"""

    private fun message() = A2AMessage("message", A2ARole.USER, listOf(A2APart(text = "fixture request")))
    private fun task(state: String, text: String? = null) = JSONObject().put("id", "remote-task")
        .put("contextId", "remote-context").put("status", JSONObject().put("state", state).apply {
            if (text != null) put("message", JSONObject().put("messageId", "answer").put("role", "ROLE_AGENT")
                .put("parts", org.json.JSONArray().put(JSONObject().put("text", text))))
        })
    private fun envelope(id: String, result: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString()
    private fun peer(port: Int) = A2AAgentEntity("peer", "Hermes fixture", "http://127.0.0.1:$port/card",
        "http://127.0.0.1:$port/a2a", null, A2A_PROTOCOL_VERSION, null, "MANUAL_ALLOWLIST",
        """{"capabilities":{"streaming":true}}""", true, 1, 1)
    private fun server() = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    }
    private fun HttpServer.shutdown() { stop(0); (executor as ExecutorService).shutdownNow() }
}
