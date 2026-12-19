package io.github.mangi.nexo.agent.terminal

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class TerminalSessionExchangeTest {
    private fun session(process: Process) = TerminalSession(
        "test", "user", TerminalEnvironment.ANDROID, null, "/", 0, process, null,
        TerminalSessionOutput(), TerminalSessionOutput(),
    ).apply {
        stdoutThread = thread(isDaemon = true) { stdout.readFrom(process.inputStream) }
        stderrThread = thread(isDaemon = true) { stderr.readFrom(process.errorStream) }
    }

    private class BlockedProcess : Process() {
        val writing = CountDownLatch(1)
        val terminated = CountDownLatch(1)
        private val input = object : OutputStream() {
            override fun write(value: Int) {
                writing.countDown()
                terminated.await(8, TimeUnit.SECONDS)
                throw IOException("closed")
            }
        }
        override fun getOutputStream(): OutputStream = input
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun isAlive() = terminated.count != 0L
        override fun waitFor(): Int { terminated.await(); return 1 }
        override fun waitFor(timeout: Long, unit: TimeUnit) = terminated.await(timeout, unit)
        override fun exitValue() = if (isAlive) throw IllegalThreadStateException() else 1
        override fun destroy() = terminated.countDown()
    }

    @Test(timeout = 5_000) fun timeoutIncludesBlockedInputAndTerminatesTheReader() {
        val process = BlockedProcess()
        val target = session(process)
        try {
            val reply = ShellProcessSupervisor().runSessionCommandLocked(target, "echo hello", 1_000)
            assertEquals(0L, process.writing.count)
            assertTrue(reply.timedOut)
            assertTrue(target.closed)
            assertFalse(process.isAlive)
        } finally {
            process.destroy()
        }
    }

    @Test fun interruptedOwnershipHandshakeCannotLoseTheAdmittedProcess() {
        val process = BlockedProcess()
        val supervisor = ShellProcessSupervisor(processStarter = {
            Thread.currentThread().interrupt()
            process
        })
        try {
            assertThrows(InterruptedException::class.java) {
                supervisor.startShellProcess("user", "sleep 100", mergeStderr = false)
            }
            assertFalse(process.isAlive)
            assertEquals(0, supervisor.activeProcessCount())
        } finally {
            Thread.interrupted()
            process.destroy()
        }
    }

    @Test fun persistentShellKeepsMultilineInputStateAndReportsItsNaturalExit() {
        val process = try { ProcessBuilder("sh").start() } catch (_: IOException) {
            assumeTrue("requires a POSIX shell", false)
            return
        }
        val supervisor = ShellProcessSupervisor()
        val target = session(process)
        fun run(command: String) = supervisor.runSessionCommandLocked(target, command, 4_000)
        try {
            val read = run("read value")
            assertFalse(read.timedOut)
            assertTrue(read.exitCode > 0)
            val script = run("export example=kept\ncat <<'TEXT'\nquoted 'sample'\nTEXT\nprintf error >&2\nfalse")
            assertEquals(1, script.exitCode)
            assertEquals("quoted 'sample'", script.stdout)
            assertEquals("error", script.stderr)
            val next = run("cat </dev/null; printf '%s' \"\$example\"")
            assertEquals(0, next.exitCode)
            assertEquals("kept", next.stdout)
            assertEquals("", next.stderr)
            val last = run("printf done; printf final >&2; exit 7")
            assertEquals(7, last.exitCode)
            assertEquals("done", last.stdout)
            assertEquals("final", last.stderr)
            assertTrue(target.closed)
        } finally {
            supervisor.terminateAndReap(process)
        }
    }
}
