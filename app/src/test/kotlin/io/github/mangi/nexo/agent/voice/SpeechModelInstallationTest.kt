package io.github.mangi.nexo.agent.voice

import android.app.Application
import io.github.mangi.nexo.data.repository.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.net.InetSocketAddress
import com.sun.net.httpserver.HttpServer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SpeechModelInstallationTest {
    @Test fun installedOldSpeechManifestKeepsItsDirectoryHashAcrossRepeatedVerification() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val data = context.filesDir.resolve("local_models")
        val root = data.resolve("models/speech-existing").apply { mkdirs() }
        listOf("model.onnx", "tokens.txt").forEach { root.resolve(it).writeText("fixture") }
        val old = root.resolve("nexus-speech.json").apply { writeText(speechManifest) }
        val hash = SpeechModelPackage.directoryHash(root)
        val record = LocalModelRecord(
            id = "speech-existing", displayName = "Existing speech model", fileName = root.name,
            format = LocalModelFormat.ONNX, sizeBytes = SpeechModelPackage.directorySize(root), sha256 = hash,
        )
        val disk = LocalModelCatalogDisk(data.resolve("index-v1.json"), Json { encodeDefaults = true })
        disk.exclusiveWrite { disk.write(LocalModelCatalog(models = listOf(record))) }
        LocalModelRepository.init(context)
        LocalModelRepository.refresh()

        repeat(2) {
            val verified = LocalModelRepository.verify(record.id)
            assertNotNull(verified.lastVerifiedAt)
            assertEquals(hash, verified.sha256)
            assertEquals("sensevoice", SpeechModelPackage.inspect(root)?.architecture)
            assertEquals(hash, SpeechModelPackage.directoryHash(root))
            assertFalse(root.resolve("nexo-speech.json").exists())
            assertEquals(speechManifest, old.readText())
        }
    }

    private val speechManifest = """{"version":1,"architecture":"sensevoice","files":{"model":"model.onnx","tokens":"tokens.txt"}}"""

    private fun archive(files: Map<String, ByteArray>, tar: Boolean): ByteArray {
        val bytes = ByteArrayOutputStream()
        if (tar) (TarArchiveOutputStream(BZip2CompressorOutputStream(bytes)) as org.apache.commons.compress.archivers.ArchiveOutputStream<TarArchiveEntry>).use { output ->
            files.forEach { (name, content) ->
                val entry = TarArchiveEntry(name).apply { size = content.size.toLong() }
                output.putArchiveEntry(entry); output.write(content); output.closeArchiveEntry()
            }
        } else ZipOutputStream(bytes).use { output -> files.forEach { (name, content) ->
            output.putNextEntry(ZipEntry(name)); output.write(content); output.closeEntry()
        } }
        return bytes.toByteArray()
    }
    private fun fixture(root: String = "sherpa-sensevoice", extra: Map<String, ByteArray> = emptyMap()) =
        mapOf("$root/tokens.txt" to "a 0".toByteArray(), "$root/model.int8.onnx" to byteArrayOf(8, 1, 2, 3)) + extra

    @Test fun actualHttpDownloadInstallsSpeechMetadataDeduplicatesAndVerifiesTheWholeDirectory() = runBlocking {
        val bytes = archive(fixture(), true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.tar.bz2") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val context = RuntimeEnvironment.getApplication()
        org.robolectric.shadows.ShadowStatFs.registerStats(context.filesDir.absolutePath, 1024 * 1024, 512 * 1024, 512 * 1024)
        try {
            suspend fun install(id: String) = LocalModelRepository.performDownload(context, id, "Fixture ASR",
                "http://127.0.0.1:${server.address.port}/model.tar.bz2", bytes.size.toLong(), null, "fixture",
                listOf("audio"), listOf("text")) { _, _ -> }
            val first = install("speech-one")
            assertEquals(LocalModelFormat.ONNX, first.format)
            assertEquals(listOf("audio"), first.inputModalities)
            assertEquals(LocalSpeechKind.ASR, localSpeechKind(first))
            assertNotNull(first.archiveSha256)
            assertEquals(first.id, install("speech-two").id)
            assertNotNull(LocalModelRepository.verify(first.id).lastVerifiedAt)
            val folder = LocalModelRepository.artifactFile(context, first)
            assertTrue(folder.isDirectory)
            folder.resolve("model.int8.onnx").appendBytes(byteArrayOf(9))
            assertTrue(runCatching { LocalModelRepository.verify(first.id) }.isFailure)
        } finally { server.stop(0) }
    }
}
