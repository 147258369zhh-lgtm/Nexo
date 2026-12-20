package io.github.mangi.nexo.agent.terminal

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmReadShellTest {
    private fun deadline() = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)

    @Test fun successiveQueriesPreserveBinaryBoundariesAndDrainTruncation() {
        val shell = Guest()
        val bytes = byteArrayOf(0, 0, 0xff.toByte(), 10, 13, 0)
        shell.stdout = bytes
        shell.stderr = ByteArray(100) { 65 }
        shell.status = "042"
        val first = WarmReadProtocol.exchange(shell, "exit 42", bytes.size, deadline())
        assertEquals(42, first.exitCode)
        assertArrayEquals(bytes, first.output)
        assertFalse(first.outputTruncated)
        assertTrue(first.stderrTruncated)
        assertEquals(bytes.size, first.stderr.size)

        shell.stdout = "abcdef".toByteArray()
        shell.stderr = byteArrayOf()
        shell.status = "000"
        val second = WarmReadProtocol.exchange(shell, "printf 'abcdef'", 3, deadline())
        assertEquals(0, second.exitCode)
        assertArrayEquals("abc".toByteArray(), second.output)
        assertTrue(second.outputTruncated)
        assertFalse(second.stderrTruncated)
        assertEquals(2, shell.nonces.distinct().size)
        assertTrue(shell.script.contains(shellQuote("printf 'abcdef'") + " </dev/null"))
    }

    @Test fun inconsistentOrMissingFramesAreRejected() {
        val shell = Guest()
        shell.stderrStatus = "001"
        assertThrows(ExecutionException::class.java) {
            WarmReadProtocol.exchange(shell, "true", 1, deadline())
        }
        shell.stderrStatus = ""
        shell.closeAfterResponse = true
        assertThrows(ExecutionException::class.java) {
            WarmReadProtocol.exchange(shell, "true", 1, deadline())
        }
    }

    @Test fun hungQueryHasAnAbsoluteDeadline() {
        val shell = Guest()
        shell.stderrStatus = ""
        try {
            assertThrows(TimeoutException::class.java) {
                WarmReadProtocol.exchange(shell, "true", 1, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150))
            }
        } finally {
            shell.destroy()
        }
    }

    @Test fun chrootReaderHasNoLoginProfileAndLimitsEachChild() {
        val supervisor = ShellProcessSupervisor(linuxLimits = LinuxExecutionLimits(cpuSeconds = 11))
        val payload = supervisor.buildLinuxPayload(
            rootfsPath = "/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/ubuntu/rootfs",
            command = null, linuxBackend = LinuxExecutionBackend.CHROOT, readOnlyFileQuery = true,
        )
        assertFalse(payload.contains("/bin/sh -lc"))
        assertFalse(payload.contains("ulimit -t"))
        assertTrue(payload.contains("NO_COLOR=1"))
        assertTrue(supervisor.boundedFileQuery("true").startsWith("ulimit -t 11 "))
    }

    // Feed one byte per read so every possible marker boundary is exercised on the JVM, including Windows.
    private class Guest : Process() {
        var stdout = byteArrayOf()
        var stderr = byteArrayOf()
        var status = "000"
        var stderrStatus: String? = null
        var closeAfterResponse = false
        val nonces = mutableListOf<String>()
        var script = ""
        private val out = Pipe()
        private val err = Pipe()
        private val input = object : ByteArrayOutputStream() {
            override fun flush() {
                script = toByteArray().decodeToString()
                reset()
                val nonce = script.substringAfter("\\000").substringBefore(":")
                nonces += nonce
                val marker = "\u0000$nonce:"
                out.send(stdout + (marker + status).toByteArray())
                err.send(stderr + (marker + (stderrStatus ?: status)).toByteArray())
                if (closeAfterResponse) destroy()
            }
        }
        override fun getInputStream(): InputStream = out
        override fun getErrorStream(): InputStream = err
        override fun getOutputStream(): ByteArrayOutputStream = input
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() {
            out.finish()
            err.finish()
        }
    }

    private class Pipe : InputStream() {
        private val queue = java.util.concurrent.LinkedBlockingQueue<Int>()
        fun send(bytes: ByteArray) = bytes.forEach { queue.add(it.toInt() and 255) }
        fun finish() { queue.add(-1) }
        override fun read(): Int = queue.take()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val next = read()
            if (next == -1) return -1
            bytes[offset] = next.toByte()
            return 1
        }
    }
}
