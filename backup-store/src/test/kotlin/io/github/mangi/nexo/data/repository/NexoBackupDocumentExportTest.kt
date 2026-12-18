package io.github.mangi.nexo.data.repository

import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NexoBackupDocumentExportTest {
    @Test fun inputDocumentIsCopiedOffMainAndAlwaysCleansTheLocalSnapshot() = runBlocking {
        val uri = Uri.parse("content://backup.test/input")
        val bytes = ByteArray(600_000) { (it % 97).toByte() }
        shadowOf(context.contentResolver).registerInputStream(uri, object : java.io.ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                assertNotEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                return super.read(buffer, offset, length)
            }
        })
        val phases = mutableListOf<NexoBackupProgress>()
        val read = NexoBackupDocumentImport.read(context, uri, phases::add) { it.readBytes() }
        assertArrayEquals(bytes, read)
        assertTrue(phases.any { it.phase == "read_document" && it.bytes > 0 })
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("nexo-document-import-") })
    }

    @Test fun restoreRejectsAChangedDocumentBeforePassingAnyDataToTheImporter() = runBlocking {
        val file = File(context.cacheDir, "changing-backup").apply { writeText("previewed bytes") }
        var hash: String? = null
        val first = NexoBackupDocumentImport.read(context, Uri.fromFile(file), {}, onSnapshot = { hash = it }) { it.readBytes() }
        assertEquals("previewed bytes", String(first))
        assertEquals(64, hash!!.length)
        file.writeText("different backup")
        var importCalled = false
        val failure = runCatching { NexoBackupDocumentImport.read(context, Uri.fromFile(file), {}, expectedSha256 = hash) {
            importCalled = true; it.readBytes()
        } }.exceptionOrNull()
        assertTrue(failure is NexoBackupException)
        assertFalse(importCalled)
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("nexo-document-import-") })
    }
    private val context = RuntimeEnvironment.getApplication()
    private val summary = NexoBackupSummary(1, 2, 3, 4, 5)
    private fun assertClean() = assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("nexo-document-export-") })

    @Test fun cancelledCopyStartDoesNotOpenOrTruncateExistingDocument() = runBlocking {
        val file = File(context.cacheDir, "original.backup").apply { writeText("original") }
        val job = async {
            NexoBackupDocumentExport.export(context, Uri.fromFile(file), null, onProgress = {
                if (it.phase == "copy_document" && it.bytes == 0L) cancel()
            }) { output, _, _ ->
                output.write("replacement".toByteArray())
                summary
            }
        }
        assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
        assertEquals("original", file.readText())
        assertClean()
    }

    @Test fun cancelledSnapshotDoesNotInvokeRestore() = runBlocking {
        val file = File(context.cacheDir, "restore.backup").apply { writeText("preview") }
        var consumed = false
        val job = async {
            NexoBackupDocumentImport.read(context, Uri.fromFile(file), {}, onSnapshot = { cancel() }) {
                consumed = true
            }
        }
        assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
        assertFalse(consumed)
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("nexo-document-import-") })
    }

    @Test fun preparationFailureDoesNotTruncateExistingDocument() = runBlocking {
        val destination = File(context.cacheDir, "existing.backup").apply { writeText("original") }
        val result = runCatching {
            NexoBackupDocumentExport.export(context, Uri.fromFile(destination), null) { output, _, _ ->
                output.write("partial".toByteArray())
                throw IOException("snapshot failed")
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals("original", destination.readText())
        assertClean()
    }

    @Test fun cancellingPreparationDoesNotPublishOrLeaveStagingFiles() = runBlocking {
        val destination = File(context.cacheDir, "cancelled.backup")
        val result = runCatching {
            NexoBackupDocumentExport.export(context, Uri.fromFile(destination), "password") { output, _, _ ->
                output.write("partial".toByteArray())
                throw CancellationException("cancelled")
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertFalse(destination.exists())
        assertClean()
    }

    @Test fun publishesBufferedBytesAndReportsCompletionOnlyAfterClose() = runBlocking {
        val uri = Uri.parse("content://backup.test/export")
        val bytes = ByteArray(600_000) { (it % 251).toByte() }
        val received = java.io.ByteArrayOutputStream()
        var closed = false
        var calls = 0
        shadowOf(context.contentResolver).registerOutputStream(uri, object : OutputStream() {
            override fun write(value: Int) = error("Document writes must be buffered")
            override fun write(buffer: ByteArray, offset: Int, length: Int) { calls++; received.write(buffer, offset, length) }
            override fun close() { closed = true }
        })
        val progress = mutableListOf<NexoBackupProgress>()
        val result = NexoBackupDocumentExport.export(context, uri, "password", onProgress = {
            if (it.phase == "complete") assertTrue(closed)
            progress += it
        }) { output, password, report ->
            assertEquals("password", password)
            report(NexoBackupProgress("private_data", files = 1, bytes = bytes.size.toLong()))
            output.write(bytes)
            summary
        }
        assertEquals(summary, result)
        assertArrayEquals(bytes, received.toByteArray())
        assertTrue(calls in 1..4)
        assertEquals("complete", progress.last().phase)
        assertClean()
    }

    @Test fun providerCloseFailureIsNotReportedAsSuccess() = runBlocking {
        val uri = Uri.parse("content://backup.test/failing-close")
        shadowOf(context.contentResolver).registerOutputStream(uri, object : java.io.ByteArrayOutputStream() {
            override fun close() { throw IOException("provider close failed") }
        })
        val phases = mutableListOf<String>()
        val result = runCatching {
            NexoBackupDocumentExport.export(context, uri, null, onProgress = { phases += it.phase }) { output, _, _ ->
                output.write(byteArrayOf(1, 2, 3))
                summary
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertFalse("complete" in phases)
        assertClean()
    }

    @Test fun cancellationDuringPublicationStopsWithoutReportingCompletion() = runBlocking {
        val destination = File(context.cacheDir, "partial.backup")
        val phases = mutableListOf<String>()
        val result = runCatching {
            NexoBackupDocumentExport.export(context, Uri.fromFile(destination), null, onProgress = {
                phases += it.phase
                if (it.phase == "copy_document" && it.bytes > 0) throw CancellationException("cancel publication")
            }) { output, _, _ ->
                output.write(ByteArray(2 * 1024 * 1024) { 1 })
                summary
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(destination.length() in 1 until (2 * 1024 * 1024).toLong())
        assertFalse("complete" in phases)
        assertClean()
    }

    @Test fun destinationWritingRunsOffTheMainThread() = runBlocking {
        val uri = Uri.parse("content://backup.test/io")
        shadowOf(context.contentResolver).registerOutputStream(uri, object : java.io.ByteArrayOutputStream() {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                assertNotEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                super.write(buffer, offset, length)
            }
        })
        NexoBackupDocumentExport.export(context, uri, null) { output, _, _ -> output.write(byteArrayOf(1)); summary }
        assertClean()
    }
}
