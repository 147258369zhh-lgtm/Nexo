package io.github.mangi.nexo.agent.device

import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.agent.terminal.RootShellTerminalController
import io.github.mangi.nexo.agent.terminal.runOneShotShell
import io.github.mangi.nexo.core.AgentLogger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootExecutionLifetimeTest {
    @Test fun confirmedDenialStopsOnlyRegisteredRootOperations() {
        val lifetime = RootAccess.executionLifetime
        val active = FixtureProcess()
        val completed = FixtureProcess()
        val ordinary = FixtureProcess()
        assertTrue(lifetime.register(active))
        assertTrue(lifetime.register(completed))
        lifetime.unregister(completed)

        RootAccess.markDenied(lifetime)
        assertTrue(lifetime.isRevoked)
        assertFalse(active.isAlive)
        assertTrue(completed.isAlive)
        assertTrue(ordinary.isAlive)
        assertFalse(lifetime.register(FixtureProcess()))
    }

    @Test fun staleDenialDoesNotStopOperationsFromNewLifetime() {
        val old = RootAccess.executionLifetime
        RootAccess.markDenied(old)
        val current = RootAccess.executionLifetime
        val process = FixtureProcess()
        assertTrue(current.register(process))
        try {
            RootAccess.markDenied(old)
            assertTrue(process.isAlive)
            assertFalse(current.isRevoked)
        } finally {
            current.unregister(process)
        }
    }

    @Test fun alreadyRevokedShellNeverLaunchesAndLateStartupIsCleanedUp() {
        val revoked = RootExecutionLifetime().apply { revoke() }
        val racing = RootExecutionLifetime()
        val started = FixtureProcess()
        var starts = 0
        val supervisor = ShellProcessSupervisor(rootAvailable = { true }, processStarter = {
            starts++
            racing.revoke()
            started
        })
        assertNull(supervisor.startShellProcess("root", "fixture", false, rootLifetime = revoked))
        assertEquals(0, starts)
        assertNull(supervisor.startShellProcess("root", "fixture", false, rootLifetime = racing))
        assertEquals(1, starts)
        assertFalse(started.isAlive)
        assertEquals(0, supervisor.activeProcessCount())
    }

    @Test fun oneShotShellKeepsStructuredRevocationBeforeAndAfterStartup() {
        val before = RootExecutionLifetime().apply { revoke() }
        val during = RootExecutionLifetime()
        val process = FixtureProcess()
        var launches = 0
        val supervisor = ShellProcessSupervisor(rootAvailable = { true }, processStarter = {
            launches++
            during.revoke()
            process
        })
        val rejected = runOneShotShell(supervisor, "root", "fixture", 1, rootLifetime = before)
        assertEquals(RootCommandRevocation.BEFORE_DISPATCH, rejected.rootRevocation)
        assertEquals(0, launches)
        val unconfirmed = runOneShotShell(supervisor, "root", "fixture", 1, rootLifetime = during)
        assertEquals(RootCommandRevocation.AFTER_DISPATCH, unconfirmed.rootRevocation)
        assertEquals(1, launches)
        assertFalse(process.isAlive)
    }

    @Test fun rootSessionDistinguishesRevocationBeforeWriteFromLostReceipt() {
        for (revokeDuringWrite in listOf(false, true)) {
            val lifetime = RootAccess.executionLifetime
            val process = SessionFixtureProcess { RootAccess.markDenied(lifetime) }
            val supervisor = ShellProcessSupervisor(
                rootAvailable = { true },
                allowTreeFallback = true,
                processStarter = { builder ->
                    val path = Regex("> '([^'\\r\\n]*nexo-terminal-[^'\\r\\n]+\\.owner)'")
                        .findAll(builder.command().last()).last().groupValues[1]
                    File(path).writeText("123 group")
                    process
                },
            )
            RootShellTerminalController(NoOpLogger, processSupervisor = supervisor, rootAvailable = { true }).use { terminal ->
                val opened = JSONObject(terminal.executeTool("terminal", JSONObject()
                    .put("action", "open").put("identity", "root").put("cwd", "/fixture")))
                assertTrue(opened.toString(), opened.getBoolean("ok"))
                val exec = JSONObject().put("action", "exec").put("session_id", opened.getString("session_id"))
                    .put("command", "fixture").put("timeout_ms", 1_000)
                if (!revokeDuringWrite) RootAccess.markDenied(lifetime)
                val result = JSONObject(terminal.executeTool("terminal", exec))
                val expected = if (revokeDuringWrite) RootCommandRevocation.AFTER_DISPATCH
                    else RootCommandRevocation.BEFORE_DISPATCH
                assertEquals(expected.code, result.getString("code"))
                assertEquals(expected.outcomeUnknown, result.optBoolean("outcome_unknown"))
                assertEquals(if (revokeDuringWrite) 2 else 1, process.writes)
                assertFalse(process.isAlive)
                assertEquals("SESSION_NOT_FOUND", JSONObject(terminal.executeTool("terminal", exec)).getString("code"))
            }
        }
    }

    private class SessionFixtureProcess(private val revoke: () -> Unit) : Process() {
        private val stopped = CountDownLatch(1)
        private val stdout = PipedInputStream()
        private val replies = PipedOutputStream(stdout)
        private val stderr = PipedInputStream()
        private val errorReplies = PipedOutputStream(stderr)
        var writes = 0
            private set
        private val input = object : OutputStream() {
            override fun write(value: Int) = error("Expected a single command frame")

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(isAlive)
                if (++writes == 1) {
                    val frame = bytes.decodeToString(offset, offset + length)
                    val marker = Regex("__NEXO_STATUS_[a-f0-9]{32}").find(frame)!!.value
                    // The non-interactive shell signals completion on both status pipes.
                    check(frame.contains(" >&8; ") && frame.contains(" >&9\n"))
                    replies.write("\n$marker:0:/fixture\n".toByteArray())
                    replies.flush()
                    errorReplies.write("\n$marker:0:\n".toByteArray())
                    errorReplies.flush()
                } else revoke()
            }
        }

        override fun isAlive() = stopped.count != 0L
        override fun destroy() {
            replies.close()
            errorReplies.close()
            stopped.countDown()
        }
        override fun destroyForcibly(): Process = apply { destroy() }
        override fun waitFor(): Int { stopped.await(); return 1 }
        override fun waitFor(timeout: Long, unit: TimeUnit) = stopped.await(timeout, unit)
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 1
        override fun getInputStream() = stdout
        override fun getErrorStream() = stderr
        override fun getOutputStream() = input
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private class FixtureProcess : Process() {
        private var alive = true
        override fun isAlive() = alive
        override fun destroy() { alive = false }
        override fun destroyForcibly(): Process = apply { destroy() }
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 1
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
    }
}
