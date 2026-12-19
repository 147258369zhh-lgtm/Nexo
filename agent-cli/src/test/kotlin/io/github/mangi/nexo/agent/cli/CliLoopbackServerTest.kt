package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CliLoopbackServerTest {
    private fun send(socket: Socket, wire: String = "GET /v1/commands HTTP/1.1\r\n\r\n") {
        socket.soTimeout = 3_000
        socket.getOutputStream().write(wire.toByteArray())
        socket.getOutputStream().flush()
    }

    private fun assertClosed(socket: Socket) {
        val read = try {
            socket.getInputStream().read()
        } catch (_: SocketException) {
            -1 // The peer can reset an incomplete request instead of sending FIN.
        }
        assertEquals(-1, read)
    }

    @Test fun closeReleasesIncompleteAndRunningRequestsBeforeRestart() {
        val entered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val server = CliLoopbackServer { request ->
            if (request.path == "/slow") {
                try {
                    entered.countDown()
                    awaitCancellation()
                } finally {
                    stopped.countDown()
                }
            }
            OpenAiProxyReply(200, body = "ok")
        }
        server.use {
            assertEquals(server.start(), server.start())
            Socket("127.0.0.1", server.port).use { partial ->
                Socket("127.0.0.1", server.port).use { pending ->
                    send(partial, "POST /v1/invoke HTTP/1.1\r\nContent-Length: 123\r\n\r\n{")
                    send(pending, "GET /slow HTTP/1.1\r\n\r\n")
                    assertTrue(entered.await(3, TimeUnit.SECONDS))
                    runBlocking { withTimeout(3_000) { while (server.activeClientCount != 2) delay(5) } }
                    server.close()
                    assertClosed(partial)
                    assertClosed(pending)
                    assertTrue(stopped.await(3, TimeUnit.SECONDS))
                }
            }
            assertFalse(server.isRunning)
            assertEquals(-1, server.port)
            server.start()
            Socket("127.0.0.1", server.port).use { next ->
                send(next)
                assertTrue(next.getInputStream().bufferedReader().readText().endsWith("\r\n\r\nok"))
            }
        }
    }

    @Test fun dispatchFailureReturnsOneSanitizedErrorAndNextClientWorks() {
        val server = CliLoopbackServer { request ->
            if (request.path == "/bad") error("private diagnostic")
            if (request.path == "/timeout") withTimeout(10L) { awaitCancellation() }
            OpenAiProxyReply(200, body = "早")
        }
        server.use {
            server.start()
            fun get(path: String) = Socket("127.0.0.1", server.port).use { socket ->
                send(socket, "GET $path HTTP/1.1\r\n\r\n")
                socket.getInputStream().bufferedReader().readText()
            }
            val failed = get("/bad")
            assertTrue(failed.startsWith("HTTP/1.1 500 "))
            assertTrue(failed.contains("BRIDGE_FAILED"))
            assertFalse(failed.contains("private diagnostic"))
            val timeout = get("/timeout")
            assertTrue(timeout.startsWith("HTTP/1.1 504 "))
            assertTrue(timeout.contains("COMMAND_TIMEOUT"))
            val ok = get("/good")
            assertTrue(ok.contains("Content-Length: 3\r\n"))
            assertTrue(ok.endsWith("\r\n\r\n早"))
        }
    }

    @Test fun malformedPayloadNeverDispatchesAndIdentityOnlyComesFromHost() = runBlocking {
        val body = """{"namespace":"NOTE","action":"Search","origin":"LOCAL_USER","runId":"fake",
            "args":{"timeout":"200","query":"x"},"timeout_sec":4,"positional":["one"]}"""
        var calls = 0
        suspend fun invoke(raw: String) = CliProtocol.invoke(
            raw, mapOf("x-nexo-timeout-sec" to "300"), PolicyOrigin.AUTOMATION_TASK, "real", "trusted",
        ) { request, timeout ->
            calls++
            assertEquals("note.search", request.fullCommandName)
            assertEquals("trusted", request.sessionKey)
            assertEquals("real", request.runId)
            assertEquals(PolicyOrigin.AUTOMATION_TASK, request.origin)
            assertEquals("x", request.args["query"])
            assertEquals(listOf("one"), request.positional)
            assertEquals(4_000, timeout)
            CliProtocol.result(CliBridgeResponse.ok())
        }
        for (invalid in listOf(body + "{}", body + "\u0000", "[]", "{}", "{")) {
            assertEquals(400, invoke(invalid).statusCode)
        }
        assertEquals(0, calls)
        assertEquals(200, invoke(body).statusCode)
        assertEquals(1, calls)
    }

    private class Stop : RuntimeException(), RunStopSignal

    @Test fun cancelledOrPausedCommandsCannotBeReportedAsOrdinaryFailures() {
        val paused = RunSuspendedForApprovalException(
            PendingApprovalRequest(
                approvalId = "approval", runId = RunId("run-1"), toolName = "calendar",
                origin = "local_user", riskClass = "read_only", summaryJson = "{}",
                createdAtMs = 1, expiresAtMs = 2,
            ),
        )
        for (signal in listOf(CancellationException("cancel"), InterruptedException("stop"), Stop(), paused)) {
            val command = CalendarCliBridgeHandler(runner = { _, _ -> throw signal })
            val failure = assertThrows(Exception::class.java) {
                runBlocking { CliProtocol.execute(command, CliBridgeRequest("calendar", "list"), 2_000) }
            }
            // Coroutine stack-trace recovery may copy a standard exception across withTimeout.
            // Verify both the exact outward signal and the original instance in its cause chain.
            assertEquals(signal.javaClass, failure.javaClass)
            assertEquals(signal.message, failure.message)
            assertSame(signal, generateSequence<Throwable>(failure) { it.cause }.firstOrNull { it === signal })
        }
    }

    @Test fun handlerTimeoutReturns504AndOrdinaryFailureHidesRawText() = runBlocking {
        val request = CliBridgeRequest("note", "search", runId = "bound")
        val slow = NoteCliBridgeHandler(execute = { _, _, _ -> awaitCancellation() })
        val timedOut = CliProtocol.result(CliProtocol.execute(slow, request, 100))
        assertEquals(504, timedOut.statusCode)
        assertEquals("COMMAND_TIMEOUT", JSONObject(timedOut.body).getString("error_code"))
        val broken = NoteCliBridgeHandler(execute = { tool, _, runId ->
            assertEquals("bound", runId)
            assertEquals("search_notes", tool)
            error("private diagnostic")
        })
        val failed = CliProtocol.result(CliProtocol.execute(broken, request, 2_000))
        assertEquals("NOTE_SEARCH_FAILED", JSONObject(failed.body).getString("error_code"))
        assertFalse(failed.body.contains("private diagnostic"))
    }

    @Test fun browserArgumentsAndMcpCancellationKeepTheOriginalContract() {
        val args = CliBrowserCommands.arguments(CliBridgeRequest("browser", "open", positional = listOf("./page")))
        assertEquals("preview_file", requireNotNull(args).getString("action"))
        val cancelled = CancellationException("stop")
        val handler = McpWithCallCliBridgeHandler(PluginFallbackCliBridgeHandler()) { _, _, _ -> throw cancelled }
        val failure = assertThrows(CancellationException::class.java) {
            runBlocking { handler.handle(CliBridgeRequest("mcp", "call", positional = listOf("mcp:a", "tool"))) }
        }
        assertSame(cancelled, failure)
    }
}
