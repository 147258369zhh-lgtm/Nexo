package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.core.AgentLogger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DetachedTaskStartupTest {
    @get:Rule val directory = TemporaryFolder()

    private object Logger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private class Launcher : Process() {
        val stdin = ByteArrayOutputStream()
        var stopped = false
        override fun getOutputStream() = stdin
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun isAlive() = !stopped
        override fun waitFor() = exitValue()
        override fun waitFor(timeout: Long, unit: TimeUnit) = stopped
        override fun exitValue() = if (stopped) 1 else throw IllegalThreadStateException()
        override fun destroy() { stopped = true }
    }

    private val records get() = File(directory.root, "records.json")
    private var leases = 0
    private var releases = 0
    private fun supervisor() = DetachedTaskSupervisor(
        Logger, records,
        daemonDir = File(directory.root, "daemon").path,
        acquireUserLease = { _, _ -> leases++; true },
        releaseUserLease = { releases++ },
    )

    @Test
    fun unreadableRecordsDenyAdmissionAndPreserveOriginalBytes() {
        records.writeText("[{\"id\":\"unfinished\"")
        val before = records.readText()
        val result = supervisor().start("true", "/", "user", TerminalEnvironment.ANDROID)
        assertEquals("RECORDS_READ_FAILED", (result as DaemonStartResult.Failed).code)
        assertEquals(before, records.readText())
        assertEquals(0, leases)
    }

    @Test
    fun interruptedPidWaitReapsLauncherAndPreservesInterrupt() {
        try {
            verifyLaunchFailure("TASK_CANCELLED") { throw InterruptedException() }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun unreadablePidReapsLauncherWithoutDispatch() {
        verifyLaunchFailure("PROCESS_START_FAILED") { throw IOException("cannot read pid") }
        assertFalse(records.exists())
    }

    @Test
    fun recordCorruptionAfterAdmissionPreventsDispatchAndOverwrite() {
        verifyLaunchFailure("RECORDS_WRITE_FAILED") {
            records.writeText("[invalid")
            123L
        }
        assertEquals("[invalid", records.readText())
    }

    private fun verifyLaunchFailure(code: String, read: () -> Long?) {
        val launcher = Launcher()
        val result = supervisor().startUserDaemon(
            "dm_test", "token", "true", "/", TerminalEnvironment.ANDROID,
            startProcess = { builder ->
                assertEquals(ProcessBuilder.Redirect.PIPE, builder.redirectInput())
                assertTrue(builder.command().last().contains("read -r nexo_go"))
                launcher
            },
            readPid = { _, _ -> read() },
        )
        assertEquals(code, (result as DaemonStartResult.Failed).code)
        assertEquals(0, launcher.stdin.size())
        assertTrue(launcher.stopped)
        assertEquals(1, leases)
        assertEquals(1, releases)
    }
}
