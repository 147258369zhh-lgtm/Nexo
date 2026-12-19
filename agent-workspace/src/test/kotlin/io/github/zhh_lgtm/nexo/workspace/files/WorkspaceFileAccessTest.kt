package io.github.zhh_lgtm.nexo.workspace.files

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class WorkspaceFileAccessTest {
    @get:org.junit.Rule val directory = org.junit.rules.TemporaryFolder()

    private fun backend(bytes: ByteArray, read: ((Int, Int) -> ByteArray)? = null, changed: Boolean = false): FileToolBackend {
        val root = directory.newFolder()
        val file = File(root, "test").apply { writeBytes(bytes) }
        val local = LocalFileToolBackend(testTransferLimits, root)
        val initial = local.stat(file.path)
        var reads = 0
        return object : FileToolBackend by local {
            override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
                reads++
                return read?.invoke(offset.toInt(), limit) ?: bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + limit))
            }
            override fun stat(path: String): FileToolStat = initial.copy(revision = if (changed && reads > 0) "changed" else initial.revision)
        }
    }

    @Test fun truncatedUtf8KeepsCompleteCharacters() {
        val bytes = "abc报告".toByteArray()
        val backend = backend(bytes)
        val stat = backend.stat("unused")
        val result = WorkspaceFileAccess.preview(backend, stat.path, stat, 5) {}
        assertEquals("abc", result.text)
        assertTrue(result.truncated)
        assertFalse(result.binary)
    }

    @Test fun rejectsOversizedChunkAndChangedRevision() {
        val bytes = "hello".toByteArray()
        for (backend in listOf(backend(bytes, read = { _, limit -> ByteArray(limit + 1) }), backend(bytes, changed = true))) {
            val stat = backend.stat("unused")
            assertTrue(runCatching { WorkspaceFileAccess.copy(backend, stat.path, stat, ByteArrayOutputStream()) {} }.isFailure)
        }
    }

    @Test fun malformedUtf8AndAnIncompleteFinalCharacterAreBinary() {
        for (bytes in listOf(byteArrayOf(65, -1, 66), byteArrayOf(65, -28, -72))) {
            val backend = backend(bytes)
            val stat = backend.stat("unused")
            assertTrue(WorkspaceFileAccess.preview(backend, stat.path, stat, 8) {}.binary)
        }
    }

    @Test fun cancellationDuringReadDoesNotPublishTheChunk() {
        var cancelled = false
        val backend = backend(byteArrayOf(1), read = { _, _ -> cancelled = true; byteArrayOf(1) })
        val stat = backend.stat("unused")
        val output = ByteArrayOutputStream()
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            WorkspaceFileAccess.copy(backend, stat.path, stat, output) {
                if (cancelled) throw java.util.concurrent.CancellationException()
            }
        }
        assertEquals(0, output.size())
    }

    @Test fun propagatesCancellationBeforeReading() {
        val backend = backend("hello".toByteArray())
        val stat = backend.stat("unused")
        val failure = runCatching {
            WorkspaceFileAccess.copy(backend, stat.path, stat, ByteArrayOutputStream()) { throw java.util.concurrent.CancellationException() }
        }.exceptionOrNull()
        assertTrue(failure is java.util.concurrent.CancellationException)
    }
}
