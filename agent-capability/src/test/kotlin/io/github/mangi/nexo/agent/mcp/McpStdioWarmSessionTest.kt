package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.model.McpTransportType
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpStdioWarmSessionTest {
    private val server = McpServerSetting(
        id = "warm-stdio",
        name = "Warm Stdio",
        url = "",
        transportType = McpTransportType.STDIO,
        stdioCommand = "fixture",
        protocolMode = McpProtocolMode.LEGACY,
    )
    private val tool = McpToolDefinition("echo", inputSchemaJson = """{"type":"object"}""")

    @Test
    fun executorReusesWarmStdioProcessRecreatesAfterDeathAndClosesCleanly() = runBlocking {
        val launches = AtomicInteger()
        val initRequests = AtomicInteger()
        val processes = CopyOnWriteArrayList<InteractiveFakeProcess>()
        val runTool = McpRunTool("mcp_warm_echo", server, tool, null)
        val executor = McpToolExecutor(
            snapshot = McpRunDirectory(listOf(runTool)),
            available = { true },
            clientFactory = { activeTool, elicitation, recovery ->
                McpStdioClient(
                    server = activeTool.server,
                    elicitation = elicitation,
                    recovery = recovery,
                    launchProcess = { _, _, _, _ ->
                        val generation = launches.incrementAndGet()
                        val proc = InteractiveFakeProcess { req, sendLine ->
                            val method = req.optString("method")
                            val id = req.optLong("id", -1L)
                            when (method) {
                                "initialize" -> {
                                    initRequests.incrementAndGet()
                                    sendLine(
                                        JSONObject()
                                            .put("jsonrpc", "2.0")
                                            .put("id", id)
                                            .put("result", JSONObject().put("protocolVersion", McpProtocolMode.LEGACY)),
                                    )
                                }
                                "tools/call" -> {
                                    val tag = req.getJSONObject("params").getJSONObject("arguments").optString("tag")
                                    sendLine(
                                        JSONObject()
                                            .put("jsonrpc", "2.0")
                                            .put("id", id)
                                            .put(
                                                "result",
                                                JSONObject().put(
                                                    "content",
                                                    JSONArray().put(
                                                        JSONObject().put("type", "text").put("text", "gen=$generation:$tag"),
                                                    ),
                                                ),
                                            ),
                                    )
                                }
                            }
                        }
                        processes += proc
                        McpExecutionProcess.unsupervised(proc)
                    },
                )
            },
            refreshGrant = { _, _ -> error("unexpected OAuth") },
            ensureReady = { _, _ -> error("unexpected launch") },
            awaitIfPaused = {},
            recipientCurrent = { true },
            elicitation = { null },
            recovery = { _, _ -> null },
        )

        try {
            val first = JSONObject(executor.execute(AgentToolProtocol.ToolCall("c1", runTool.modelName, """{"tag":"one"}""")).content)
            val second = JSONObject(executor.execute(AgentToolProtocol.ToolCall("c2", runTool.modelName, """{"tag":"two"}""")).content)

            assertTrue(first.getBoolean("ok"))
            assertTrue(second.getBoolean("ok"))
            assertEquals("gen=1:one", first.getJSONArray("content").getString(0))
            assertEquals("gen=1:two", second.getJSONArray("content").getString(0))
            assertEquals(1, launches.get())
            assertEquals(1, initRequests.get())
            assertTrue(processes.first().isAlive)

            // Simulate process death: next call recreates a warm process automatically.
            processes.first().killExternally()
            val third = JSONObject(executor.execute(AgentToolProtocol.ToolCall("c3", runTool.modelName, """{"tag":"three"}""")).content)
            assertTrue(third.getBoolean("ok"))
            assertEquals("gen=2:three", third.getJSONArray("content").getString(0))
            assertEquals(2, launches.get())
            assertEquals(2, initRequests.get())
        } finally {
            executor.close()
        }
        assertTrue(processes.all { !it.isAlive })
    }

    @Test
    fun cancellingInFlightStdioCallSendsCancelledNotificationBeforeRethrowing() = runBlocking {
        val toolCallReceived = CountDownLatch(1)
        val cancelledNotificationReceived = CountDownLatch(1)
        val observedCancelled = CopyOnWriteArrayList<JSONObject>()
        var sentToolRequestId = -1L

        val proc = InteractiveFakeProcess { req, sendLine ->
            when (req.optString("method")) {
                "initialize" -> sendLine(
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", req.getLong("id"))
                        .put("result", JSONObject().put("protocolVersion", McpProtocolMode.LEGACY)),
                )
                "tools/call" -> {
                    sentToolRequestId = req.getLong("id")
                    toolCallReceived.countDown()
                    // Hold response indefinitely until cancelled.
                }
                "notifications/cancelled" -> {
                    observedCancelled += req
                    cancelledNotificationReceived.countDown()
                }
            }
        }
        McpStdioClient(server, launchProcess = { _, _, _, _ -> McpExecutionProcess.unsupervised(proc) }).use { client ->
            var caught: Throwable? = null
            val job = async(Dispatchers.IO) {
                try {
                    client.callToolSuspend(tool, JSONObject().put("task", "slow"))
                } catch (e: Throwable) {
                    caught = e
                    throw e
                }
            }
            assertTrue(toolCallReceived.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
            assertTrue("Expected notifications/cancelled on stdin", cancelledNotificationReceived.await(3, TimeUnit.SECONDS))
            val notification = observedCancelled.single()
            assertEquals("2.0", notification.getString("jsonrpc"))
            assertEquals("notifications/cancelled", notification.getString("method"))
            val params = notification.getJSONObject("params")
            assertEquals(sentToolRequestId, params.getLong("requestId"))
            assertEquals("cancelled", params.getString("reason"))
        }
    }

    @Test
    fun demultiplexesInterleavedNotificationsAndOutOfOrderResponsesById() = runBlocking {
        val bothArrived = CountDownLatch(2)
        val pendingCalls = CopyOnWriteArrayList<Pair<Long, String>>()
        val latestServer = server.copy(protocolMode = McpProtocolMode.LATEST)

        val proc = InteractiveFakeProcess { req, sendLine ->
            if (req.optString("method") == "tools/call") {
                val id = req.getLong("id")
                val tag = req.getJSONObject("params").getJSONObject("arguments").getString("tag")
                pendingCalls += id to tag
                bothArrived.countDown()
                if (pendingCalls.size == 2) {
                    val first = pendingCalls[0]
                    val second = pendingCalls[1]
                    // Interleave progress notifications and reply out of order (second before first).
                    sendLine(
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("method", "notifications/progress")
                            .put("params", JSONObject().put("progress", 50)),
                    )
                    sendLine(
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", second.first)
                            .put("result", JSONObject().put("resultType", "complete").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "reply:${second.second}")))),
                    )
                    sendLine(
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("method", "notifications/message")
                            .put("params", JSONObject().put("level", "info")),
                    )
                    sendLine(
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", first.first)
                            .put("result", JSONObject().put("resultType", "complete").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "reply:${first.second}")))),
                    )
                }
            }
        }
        McpStdioClient(latestServer, launchProcess = { _, _, _, _ -> McpExecutionProcess.unsupervised(proc) }).use { client ->
            val callA = async(Dispatchers.IO) { client.callToolSuspend(tool, JSONObject().put("tag", "alpha")) }
            val callB = async(Dispatchers.IO) { client.callToolSuspend(tool, JSONObject().put("tag", "beta")) }
            assertTrue(bothArrived.await(3, TimeUnit.SECONDS))
            val resA = callA.await()
            val resB = callB.await()
            assertEquals("reply:alpha", resA.getJSONArray("content").getJSONObject(0).getString("text"))
            assertEquals("reply:beta", resB.getJSONArray("content").getJSONObject(0).getString("text"))
        }
    }

    private class InteractiveFakeProcess(
        private val onRequest: (JSONObject, (JSONObject) -> Unit) -> Unit,
    ) : Process() {
        private val alive = AtomicBoolean(true)
        private val clientToServerIn = PipedInputStream(64 * 1024)
        private val clientToServerOut = PipedOutputStream(clientToServerIn)
        private val serverToClientIn = PipedInputStream(64 * 1024)
        private val serverToClientOut = PipedOutputStream(serverToClientIn)
        private val sendLock = Any()

        init {
            Thread({
                runCatching {
                    BufferedReader(InputStreamReader(clientToServerIn, Charsets.UTF_8)).use { reader ->
                        while (alive.get()) {
                            val line = reader.readLine() ?: break
                            if (line.isBlank()) continue
                            val json = runCatching { JSONObject(line) }.getOrNull() ?: continue
                            onRequest(json) { reply ->
                                synchronized(sendLock) {
                                    if (!alive.get()) return@synchronized
                                    serverToClientOut.write((reply.toString() + "\n").toByteArray(Charsets.UTF_8))
                                    serverToClientOut.flush()
                                }
                            }
                        }
                    }
                }
            }, "test-fake-mcp-stdio").apply {
                isDaemon = true
                start()
            }
        }

        fun killExternally() {
            if (!alive.compareAndSet(true, false)) return
            runCatching { serverToClientOut.close() }
            runCatching { clientToServerIn.close() }
            runCatching { clientToServerOut.close() }
        }

        override fun getOutputStream(): OutputStream = clientToServerOut
        override fun getInputStream(): InputStream = serverToClientIn
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException("still running") else 0
        override fun destroy() = killExternally()
        override fun isAlive(): Boolean = alive.get()
    }
}
