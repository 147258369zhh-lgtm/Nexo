package io.github.mangi.nexo.fork.a2a

import java.net.ServerSocket
import java.net.Socket
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class A2AInboundEngineTest {
    @Test fun lastSocketMayFinishBetweenSizeObservationAndShutdownIteration() {
        val live = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
        Socket().use { last ->
            live.add(last)
            val draining = object : MutableSet<Socket> by live {
                override fun iterator(): MutableIterator<Socket> {
                    // Model the completion callback winning as shutdown starts to iterate.
                    live.remove(last)
                    last.close()
                    return live.iterator()
                }
            }
            closeActiveSockets(draining)
            assertTrue(last.isClosed)
            assertTrue(live.isEmpty())
        }
    }

    @Test fun shutdownClosesAllConnectionsStillOwnedByTheListener() {
        Socket().use { first ->
            Socket().use { second ->
                val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
                sockets.addAll(listOf(first, second))
                closeActiveSockets(sockets)
                assertTrue(first.isClosed && second.isClosed)
                assertTrue(sockets.isEmpty())
            }
        }
    }

    @Test fun busyResponseClosesTheRejectedConnection() {
        val port = ServerSocket(0).use { it.localPort }
        val engine = A2AInboundEngine(port, { "test-token" }) { _, _ -> "unused" }
        val clients = mutableListOf<Socket>()
        engine.start()
        try {
            repeat(20) { clients.add(Socket("127.0.0.1", port)) }
            Socket("127.0.0.1", port).use { busy ->
                busy.soTimeout = 3_000
                val response = busy.getInputStream().readBytes().decodeToString()
                assertTrue(response.startsWith("HTTP/1.1 429"))
            }
        } finally {
            clients.forEach { it.close() }
            engine.stop()
        }
    }


    @Test fun failedBindClosesRecoveredTasksExactlyOnce() {
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val handler = object : A2AInboundTaskHandler by LegacyA2AInboundMessageHandler({ _, _ -> "unused" }) {
            override fun close() { closed.incrementAndGet() }
        }
        ServerSocket(0).use { occupied ->
            val engine = A2AInboundEngine(occupied.localPort, { "test-token" }, handler)
            val failure = runCatching { runBlocking { engine.startSuspend() } }.exceptionOrNull()
            assertTrue(failure is java.net.BindException)
            engine.stop()
            assertEquals(1, closed.get())
        }
    }

    @Test fun stopDuringRecoveryDoesNotReopenAListener() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val handler = object : A2AInboundTaskHandler by LegacyA2AInboundMessageHandler({ _, _ -> "unused" }) {
            override suspend fun recoverPendingTasks(): Int {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val port = ServerSocket(0).use { it.localPort }
        val engine = A2AInboundEngine(port, { "test-token" }, handler)
        val opening = async { runCatching { engine.startSuspend() } }
        try {
            kotlinx.coroutines.withTimeout(5_000) {
                started.await()
                engine.stop()
                assertTrue(opening.await().exceptionOrNull() is kotlinx.coroutines.CancellationException)
                ServerSocket(port).use { assertTrue(it.isBound) }
            }
        } finally {
            engine.stop()
            opening.cancel()
        }
    }

    @Test fun unexpectedHostFailureIsNotCopiedIntoTheRemoteError() {
        val port = ServerSocket(0).use { it.localPort }
        val engine = A2AInboundEngine(port, { "fixture-token" }) { _, _ -> error("PRIVATE_DIAGNOSTIC") }
        engine.start()
        try {
            val connection = URI("http://127.0.0.1:$port/a2a").toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("Authorization", "Bearer fixture-token")
                val request = """{"jsonrpc":"2.0","id":"1","method":"SendMessage","params":{"message":{"messageId":"test","role":"ROLE_USER","parts":[{"text":"hello"}]}}}"""
                connection.outputStream.use { it.write(request.toByteArray()) }
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                assertTrue(response.contains("-32603"))
                assertTrue(!response.contains("PRIVATE_DIAGNOSTIC"))
            } finally {
                connection.disconnect()
            }
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `self reported peer headers cannot borrow another nodes authority`() {
        val port = ServerSocket(0).use { it.localPort }
        val token = "identity-fixture"
        val observed = mutableListOf<String>()
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { token },
            tasks = LegacyA2AInboundMessageHandler { _, _ -> "done" },
            bindAddress = "127.0.0.1",
            accessProvider = { peer -> observed += peer; A2AToolAccess.readOnly(peer) },
        )
        engine.start()
        try {
            val connection = URI("http://127.0.0.1:$port/a2a").toURL().openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("X-A2A-Peer-Id", "privileged-node")
            connection.setRequestProperty("X-A2A-Client-Id", "another-privileged-node")
            connection.outputStream.use { it.write("""{"jsonrpc":"2.0","id":"identity","method":"SendMessage","params":{"message":{"messageId":"identity-message","role":"ROLE_USER","parts":[{"text":"hello"}]}}}""".toByteArray()) }
            assertEquals(200, connection.responseCode)
            connection.inputStream.use { it.readBytes() }
            connection.disconnect()
            assertEquals(listOf(A2AAccessPolicyStore.tokenPeerId(token)), observed)
        } finally { engine.stop() }
    }

    @Test
    fun `agent card can advertise the transport endpoint while binding locally`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val advertisedEndpoint = "https://paired.example.test:43121/a2a"
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { "test-token" },
            tasks = LegacyA2AInboundMessageHandler { prompt, _ -> "reply: $prompt" },
            bindAddress = "127.0.0.1",
            advertisedEndpointProvider = { advertisedEndpoint },
        )
        engine.start()
        try {
            val client = A2AHttpClient(a2aPeerPolicyForManualEndpoint("http://127.0.0.1:$port/a2a"))
            val card = client.discoverAgentCard("http://127.0.0.1:$port/.well-known/agent-card.json")
            assertEquals(advertisedEndpoint, card.supportedInterfaces.single().url)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `agent card discovery and authenticated send message work end to end`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val token = "test-token"
        val receivedHistory = mutableListOf<Int>()
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { token },
            complete = { prompt, history ->
                receivedHistory += history.size
                "reply: $prompt"
            },
        )
        engine.start()
        try {
            val policy = a2aPeerPolicyForManualEndpoint("http://127.0.0.1:$port/a2a")
            val client = A2AHttpClient(policy)
            val card = client.discoverAgentCard("http://127.0.0.1:$port/.well-known/agent-card.json")
            assertEquals("Nexo on this device", card.name)
            assertTrue(card.supportedInterfaces.any { it.protocolVersion == A2A_PROTOCOL_VERSION })

            val first = client.sendMessage(
                endpointUrl = "http://127.0.0.1:$port/a2a",
                request = A2ASendMessageRequest(
                    message = A2AMessage(
                        messageId = "message-1",
                        role = A2ARole.USER,
                        contextId = "context-1",
                        parts = listOf(A2APart(text = "hello")),
                    ),
                ),
                bearerToken = token,
            )
            assertEquals("reply: hello", first.message?.parts?.single()?.text)

            val second = client.sendMessage(
                endpointUrl = "http://127.0.0.1:$port/a2a",
                request = A2ASendMessageRequest(
                    message = A2AMessage(
                        messageId = "message-2",
                        role = A2ARole.USER,
                        contextId = "context-1",
                        parts = listOf(A2APart(text = "continue")),
                    ),
                ),
                bearerToken = token,
            )
            assertEquals("reply: continue", second.message?.parts?.single()?.text)
            assertEquals(listOf(0, 2), receivedHistory)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `declared unsupported protocol version is rejected before execution`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val token = "version-test-token"
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { token },
            complete = { _, _ -> error("must not execute") },
        )
        engine.start()
        try {
            val connection = URI("http://127.0.0.1:$port/a2a").toURL().openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", A2A_JSONRPC_CONTENT_TYPE)
            connection.setRequestProperty("A2A-Version", "0.3.0")
            connection.outputStream.use { output ->
                output.write(
                    """{"jsonrpc":"2.0","id":"version-test","method":"SendMessage","params":{}}"""
                        .toByteArray(),
                )
            }
            assertEquals(400, connection.responseCode)
            val body = connection.errorStream.bufferedReader().use { it.readText() }
            assertTrue(body.contains("Unsupported A2A version"))
            connection.disconnect()
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `streaming message uses server sent events`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val token = "stream-token"
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { token },
            complete = { prompt, _ -> "stream: $prompt" },
        )
        engine.start()
        try {
            val client = A2AHttpClient(a2aPeerPolicyForManualEndpoint("http://127.0.0.1:$port/a2a"))
            val event = client.sendStreamingMessage(
                endpointUrl = "http://127.0.0.1:$port/a2a",
                request = A2ASendMessageRequest(
                    message = A2AMessage(
                        messageId = "stream-message",
                        role = A2ARole.USER,
                        parts = listOf(A2APart(text = "hello")),
                    ),
                ),
                bearerToken = token,
            ).first()
            assertEquals("stream: hello", event.message?.parts?.single()?.text)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `client disconnect does not stop following requests`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val token = "disconnect-token"
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { token },
            complete = { prompt, _ -> "reply: $prompt" },
        )
        engine.start()
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.getOutputStream().write("POST /a2a HTTP/1.1\r\nHost: localhost\r\n".toByteArray())
            }
            val client = A2AHttpClient(a2aPeerPolicyForManualEndpoint("http://127.0.0.1:$port/a2a"))
            val response = client.sendMessage(
                endpointUrl = "http://127.0.0.1:$port/a2a",
                request = A2ASendMessageRequest(
                    message = A2AMessage(
                        messageId = "after-disconnect",
                        role = A2ARole.USER,
                        parts = listOf(A2APart(text = "still alive")),
                    ),
                ),
                bearerToken = token,
            )
            assertEquals("reply: still alive", response.message?.parts?.single()?.text)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `standard message send alias remains compatible`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val token = "alias-token"
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { token },
            complete = { prompt, _ -> "alias: $prompt" },
        )
        engine.start()
        try {
            val connection = URI("http://127.0.0.1:$port/a2a").toURL().openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", A2A_JSONRPC_CONTENT_TYPE)
            val body = """{"jsonrpc":"2.0","id":"alias-1","method":"message/send","params":{"message":{"messageId":"alias-message","role":"ROLE_USER","parts":[{"text":"hello"}]}}}"""
            connection.outputStream.use { it.write(body.toByteArray()) }
            assertEquals(200, connection.responseCode)
            val response = connection.inputStream.bufferedReader().readText()
            assertTrue(response.contains("alias: hello"))
            connection.disconnect()
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `agent card uses sanitized private or tailscale request host and rejects untrusted host headers`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { "host-token" },
            tasks = LegacyA2AInboundMessageHandler { _, _ -> "unused" },
            fallbackHostProvider = { "192.168.1.88" },
        )
        engine.start()
        try {
            Socket("127.0.0.1", port).use { socket ->
                val request = "GET /.well-known/agent-card.json HTTP/1.1\r\n" +
                    "Host: 100.104.248.80:43121\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray())
                socket.getOutputStream().flush()
                val response = socket.getInputStream().bufferedReader().readText()
                assertTrue(response.contains("http://100.104.248.80:43121/a2a"))
            }
            Socket("127.0.0.1", port).use { socket ->
                val request = "GET /.well-known/agent-card.json HTTP/1.1\r\n" +
                    "Host: evil.example.com:80\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray())
                socket.getOutputStream().flush()
                val response = socket.getInputStream().bufferedReader().readText()
                assertTrue(response.contains("http://192.168.1.88:$port/a2a"))
                assertTrue(!response.contains("evil.example.com"))
            }
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `client address filter allows private LAN and Tailscale only when LAN clients are enabled`() {
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val lan192 = java.net.InetAddress.getByName("192.168.1.20")
        val lan10 = java.net.InetAddress.getByName("10.0.0.5")
        val lan172 = java.net.InetAddress.getByName("172.16.0.5")
        val linkLocal = java.net.InetAddress.getByName("169.254.1.2")
        val tailscale = java.net.InetAddress.getByName("100.88.20.10")
        val publicIp = java.net.InetAddress.getByName("8.8.8.8")

        assertTrue(isAllowedClientAddress(loopback, allowLanClients = false))
        assertTrue(!isAllowedClientAddress(lan192, allowLanClients = false))
        assertTrue(!isAllowedClientAddress(tailscale, allowLanClients = false))

        assertTrue(isAllowedClientAddress(loopback, allowLanClients = true))
        assertTrue(isAllowedClientAddress(lan192, allowLanClients = true))
        assertTrue(isAllowedClientAddress(lan10, allowLanClients = true))
        assertTrue(isAllowedClientAddress(lan172, allowLanClients = true))
        assertTrue(isAllowedClientAddress(linkLocal, allowLanClients = true))
        assertTrue(isAllowedClientAddress(tailscale, allowLanClients = true))
        assertTrue(!isAllowedClientAddress(publicIp, allowLanClients = true))
    }

    @Test
    fun `per peer tokens authenticate independently so revoking one peer never orphans others`() {
        val port = ServerSocket(0).use { it.localPort }
        val defaultToken = "default-local-token"
        val peerTokens = java.util.concurrent.atomic.AtomicReference(listOf("peer-a-token", "peer-b-token"))
        val observedPeers = mutableListOf<String>()
        val engine = A2AInboundEngine(
            port = port,
            bearerTokenProvider = { defaultToken },
            tasks = LegacyA2AInboundMessageHandler { _, _ -> "ok" },
            accessProvider = { peerId -> observedPeers += peerId; A2AToolAccess.readOnly(peerId) },
            additionalTokensProvider = peerTokens::get,
        )
        fun send(credential: String): Int {
            val connection = URI("http://127.0.0.1:$port/a2a").toURL().openConnection() as HttpURLConnection
            return try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Authorization", "Bearer $credential")
                connection.outputStream.use {
                    it.write("""{"jsonrpc":"2.0","id":"1","method":"SendMessage","params":{"message":{"messageId":"m","role":"ROLE_USER","parts":[{"text":"hi"}]}}}""".toByteArray())
                }
                connection.responseCode
            } finally { connection.disconnect() }
        }
        engine.start()
        try {
            assertEquals(200, send(defaultToken))
            assertEquals(200, send("peer-a-token"))
            assertEquals(200, send("peer-b-token"))
            assertEquals(3, observedPeers.toSet().size)

            // Revoke peer-a only -> peer-a gets 401 while peer-b and default stay authorized.
            peerTokens.set(listOf("peer-b-token"))
            assertEquals(401, send("peer-a-token"))
            assertEquals(200, send("peer-b-token"))
            assertEquals(200, send(defaultToken))
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `rotated token no longer authenticates and a new token can connect`() {
        val port = ServerSocket(0).use { it.localPort }
        val token = java.util.concurrent.atomic.AtomicReference("old-fixture-token")
        val engine = A2AInboundEngine(port = port, bearerTokenProvider = token::get, complete = { _, _ -> "unused" })
        fun status(credential: String?): Int {
            val connection = URI("http://127.0.0.1:$port/a2a").toURL().openConnection() as HttpURLConnection
            return try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                credential?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                connection.outputStream.use { it.write("{}".toByteArray()) }
                connection.responseCode
            } finally { connection.disconnect() }
        }
        engine.start()
        try {
            assertEquals(401, status(null))
            assertEquals(200, status("old-fixture-token"))
            token.set("new-fixture-token")
            assertEquals(401, status("old-fixture-token"))
            assertEquals(200, status("new-fixture-token"))
        } finally { engine.stop() }
    }

    @Test
    fun `rotating the token stops an open task stream before its next task read`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val endpoint = "http://127.0.0.1:$port/a2a"
        val token = java.util.concurrent.atomic.AtomicReference("stream-fixture-token")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val task = A2ATask("working-fixture", A2ATaskStatus(A2ATaskState.WORKING))
        val handler = object : A2AInboundTaskHandler {
            override val persistentTasks = true
            override suspend fun sendMessage(request: A2ASendMessageRequest, access: A2AToolAccess) = error("unexpected send")
            override suspend fun cancelTask(taskId: String) = error("unexpected cancellation")
            override suspend fun getTask(taskId: String, historyLength: Int?): A2ATask {
                reads.incrementAndGet()
                return task
            }
        }
        val engine = A2AInboundEngine(port, token::get, handler)
        engine.start()
        try {
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(endpoint)).use { client ->
                val received = mutableListOf<A2AStreamResponse>()
                val outcome = runCatching {
                    kotlinx.coroutines.withTimeout(5_000) {
                        client.subscribeToTask(endpoint, A2AGetTaskRequest(task.id), token.get()).collect { event ->
                            token.set("new-stream-fixture-token")
                            received += event
                        }
                    }
                }
                assertTrue(outcome.exceptionOrNull()?.message.orEmpty().contains("A2A credential revoked"))
                assertEquals(listOf(task.id), received.map { it.task?.id })
                assertEquals(1, reads.get())
            }
        } finally { engine.stop() }
    }

    @Test
    fun `startSuspend recovers pending tasks and serves concurrent suspending rpc calls without runBlocking`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val endpoint = "http://127.0.0.1:$port/a2a"
        val token = "suspend-path-token"
        val recovered = java.util.concurrent.atomic.AtomicInteger()
        val tasksById = java.util.concurrent.ConcurrentHashMap<String, A2ATask>()
        val handler = object : A2AInboundTaskHandler {
            override val persistentTasks = true
            override suspend fun recoverPendingTasks(): Int {
                delay(20)
                return recovered.incrementAndGet()
            }
            override suspend fun sendMessage(request: A2ASendMessageRequest, access: A2AToolAccess): A2ASendMessageResponse {
                delay(15)
                val id = "task-${request.message.messageId}"
                val task = A2ATask(
                    id = id,
                    status = A2ATaskStatus(
                        state = A2ATaskState.COMPLETED,
                        message = A2AMessage(
                            messageId = "reply-$id",
                            role = A2ARole.AGENT,
                            parts = listOf(A2APart(text = "ok:${request.message.parts.firstOrNull()?.text.orEmpty()}")),
                        ),
                    ),
                )
                tasksById[id] = task
                return A2ASendMessageResponse(task = task)
            }
            override suspend fun getTask(taskId: String, historyLength: Int?): A2ATask {
                delay(10)
                return requireNotNull(tasksById[taskId])
            }
            override suspend fun cancelTask(taskId: String): A2ATask {
                delay(10)
                val canceled = A2ATask(taskId, A2ATaskStatus(A2ATaskState.CANCELED))
                tasksById[taskId] = canceled
                return canceled
            }
        }
        val engine = A2AInboundEngine(port, { token }, handler)
        engine.startSuspend()
        assertEquals(1, recovered.get())
        try {
            A2AHttpClient(a2aPeerPolicyForManualEndpoint(endpoint)).use { client ->
                val sent = (1..3).map { index ->
                    async(Dispatchers.IO) {
                        client.sendMessage(
                            endpointUrl = endpoint,
                            request = A2ASendMessageRequest(
                                message = A2AMessage(
                                    messageId = "m-$index",
                                    role = A2ARole.USER,
                                    parts = listOf(A2APart(text = "item-$index")),
                                ),
                            ),
                            bearerToken = token,
                        )
                    }
                }.awaitAll()
                assertEquals(setOf("task-m-1", "task-m-2", "task-m-3"), sent.mapNotNull { it.task?.id }.toSet())
                val fetched = client.getTask(endpoint, A2AGetTaskRequest("task-m-2"), token)
                assertEquals("task-m-2", fetched.id)
                assertEquals(A2ATaskState.COMPLETED, fetched.status.state)
                val canceled = client.cancelTask(endpoint, A2ACancelTaskRequest("task-m-3"), token)
                assertEquals(A2ATaskState.CANCELED, canceled.status.state)
            }
        } finally {
            engine.stop()
        }
    }
}
