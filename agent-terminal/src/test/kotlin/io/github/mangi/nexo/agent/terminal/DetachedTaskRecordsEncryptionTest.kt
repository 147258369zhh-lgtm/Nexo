package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.TinkEnvelope
import java.io.File
import java.util.concurrent.CancellationException
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DetachedTaskRecordsEncryptionTest {
    @get:Rule val directory = TemporaryFolder()

    private val records get() = File(directory.root, "terminal-daemons.json")
    private val key = SecretKeySpec(ByteArray(32) { 8 }, "AES")
    private val task = DetachedTask("dm_1", 123, "secret-token", "echo secret", "/", "user", TerminalEnvironment.ANDROID, "/log", 1)
    private val logger = object : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private fun supervisor(envelope: TinkEnvelope) = DetachedTaskSupervisor(logger, records, recordsEnvelope = envelope)
    private fun envelope() = TinkEnvelope("terminal-daemons") { key }

    @Test fun migratesAllRecordsAndReadsAgainWithoutRewriting() {
        val second = task.copy(id = "dm_2", token = "second-token")
        records.writeText(JSONArray().put(task.toRecordJson()).put(second.toRecordJson()).toString())
        val supervisor = supervisor(envelope())
        assertEquals(task, supervisor.findTask(task.id))
        val encrypted = records.readText()
        assertTrue(encrypted.startsWith(TinkEnvelope.PREFIX))
        assertFalse(encrypted.contains("secret-token"))
        assertFalse(encrypted.contains("echo secret"))
        assertEquals(second, supervisor(envelope()).findTask(second.id))
        assertEquals(encrypted, records.readText())
    }

    @Test fun failedMigrationKeepsOriginalAndReturnsRecord() {
        val original = JSONArray().put(task.toRecordJson()).toString()
        records.writeText(original)
        val failing = TinkEnvelope("terminal-daemons") { throw IllegalStateException("key unavailable") }
        assertEquals(task, supervisor(failing).findTask(task.id))
        assertEquals(original, records.readText())
        assertEquals(task, supervisor(envelope()).findTask(task.id))
        assertTrue(records.readText().startsWith(TinkEnvelope.PREFIX))
    }

    @Test fun corruptCiphertextIsPreserved() {
        val corrupt = TinkEnvelope.PREFIX + "invalid"
        records.writeText(corrupt)
        assertEquals(null, supervisor(envelope()).findTask(task.id))
        assertEquals(corrupt, records.readText())
    }

    @Test fun stagingFailurePreservesOriginalAndRetries() {
        val original = JSONArray().put(task.toRecordJson()).toString()
        records.writeText(original)
        val blocked = File(directory.root, "terminal-daemons.json.tmp")
        assertTrue(blocked.mkdir())
        assertEquals(task, supervisor(envelope()).findTask(task.id))
        assertEquals(original, records.readText())
        assertTrue(blocked.delete())
        assertEquals(task, supervisor(envelope()).findTask(task.id))
        assertTrue(records.readText().startsWith(TinkEnvelope.PREFIX))
    }

    @Test(expected = CancellationException::class)
    fun cancellationPropagatesDuringMigration() {
        records.writeText(JSONArray().put(task.toRecordJson()).toString())
        supervisor(TinkEnvelope("terminal-daemons") { throw CancellationException() }).findTask(task.id)
    }
}
