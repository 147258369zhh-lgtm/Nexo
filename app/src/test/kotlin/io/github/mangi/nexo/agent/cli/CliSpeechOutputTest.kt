package io.github.mangi.nexo.agent.cli

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CliSpeechOutputTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun parallelWritersPublishWholeOutputsAndLeaveNoSharedTempFile() {
        val target = temp.newFile("shared.wav")
        val other = temp.newFile(".shared.wav.tmp").apply { writeText("unrelated") }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val start = CountDownLatch(1)
            val output = List(4) { id -> ByteArray(131072 + id) { id.toByte() } }
            val jobs = output.map { bytes ->
                pool.submit {
                    start.await()
                    writeCliSpeechOutput(target, bytes)
                }
            }
            start.countDown()
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
            val actual = target.readBytes()
            assertTrue(output.any { it.contentEquals(actual) })
            assertEquals("unrelated", other.readText())
            assertEquals(setOf(target, other), temp.root.listFiles()!!.toSet())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun failedPublicationCleansTempAndLeavesDestinationIntact() {
        val target = temp.newFolder("taken")
        val child = Files.createFile(target.toPath().resolve("keep"))
        assertThrows(IOException::class.java) { writeCliSpeechOutput(target, byteArrayOf(1, 2)) }
        assertTrue(Files.isRegularFile(child))
        assertEquals(setOf(target), temp.root.listFiles()!!.toSet())
    }
}
