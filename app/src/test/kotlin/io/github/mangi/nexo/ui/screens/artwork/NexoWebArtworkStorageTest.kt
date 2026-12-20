package io.github.mangi.nexo.ui.screens.artwork

import android.app.Application
import android.Manifest
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.DocumentsContract
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import io.github.mangi.nexo.data.repository.GeneratedFilesPublicationStore
import io.github.mangi.nexo.data.repository.NexoArtifactLedger
import io.github.mangi.nexo.data.repository.WebArtworkExport
import io.github.mangi.nexo.fork.projects.ProjectTestDocumentsProvider
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoWebArtworkStorageTest {
    @Test fun verifiedMediaStreamsBeyond32MiBAndStaysWithinTheRun() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val workspace = TerminalPrivateStorage.workspace(context.filesDir).apply { mkdirs() }
        val source = File(workspace, "video.html").apply {
            writeText("<video src='movie.mp4'></video><img src='other.png'>")
        }
        val media = File(workspace, "movie.mp4")
        val bytes = 33L * 1024 * 1024
        java.io.RandomAccessFile(media, "rw").use {
            it.seek(bytes - 1)
            it.write(42)
        }
        val other = File(workspace, "other.png").apply { writeText("foreign") }
        val ledger = NexoArtifactLedger(context)
        val parent = ledger.record(ArtifactRecord(id = "video-src", runId = "video-run",
            path = source.name, label = source.name, kind = "file", status = ArtifactStatus.VERIFIED,
            createdAt = 1, location = "workspace", mediaType = "text/html"))
        ledger.record(parent.copy(id = "movie", path = media.name, label = media.name, mediaType = "video/mp4"))
        ledger.record(parent.copy(id = "foreign", runId = "other-run", path = other.name, label = other.name, mediaType = "image/png"))
        val snapshot = NexoWebArtworkStore.prepareArtifact(context, parent.id)
        val copied = File(snapshot.root, media.name)
        assertEquals(bytes, copied.length())
        java.io.RandomAccessFile(copied, "r").use {
            it.seek(bytes - 1)
            assertEquals(42, it.read())
        }
        org.junit.Assert.assertFalse(File(snapshot.root, other.name).exists())
    }

    @Test fun savedZipKeepsItsOwnerAndIdenticalUserAndArchiveCopies() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val authority = "nexo.artwork.export.test"
        val provider = ProjectTestDocumentsProvider()
        provider.attachInfo(context, ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
            readPermission = Manifest.permission.MANAGE_DOCUMENTS
            writePermission = Manifest.permission.MANAGE_DOCUMENTS
        })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)
        val root = DocumentsContract.buildTreeDocumentUri(authority, "root")
        val destination = DocumentsContract.buildDocumentUri(authority, provider.createDocument("root", "application/zip", "manual.zip"))
        val workspace = TerminalPrivateStorage.workspace(context.filesDir).apply { mkdirs() }
        val source = File(workspace, "page.html").apply { writeText("<html><link rel='stylesheet' href='page.css'>Hello</html>") }
        val style = File(workspace, "page.css").apply { writeText("body { color: green }") }
        val ledger = NexoArtifactLedger(context)
        val parent = ledger.record(ArtifactRecord(id = "page-src", runId = "page-run", path = source.name, label = source.name,
            kind = "file", status = ArtifactStatus.VERIFIED, createdAt = 1, projectId = "project", subjectType = "conversation",
            subjectId = "chat", location = "workspace", mediaType = "text/html"))
        ledger.record(parent.copy(id = "page-style", path = style.name, label = style.name, mediaType = "text/css"))
        val bundle = NexoWebArtworkStore.prepareArtifact(context, parent.id)
        GeneratedFilesArchiveSettingsStore.selectTree(context, root, "Archive")
        val record = WebArtworkExport.save(context, bundle.id, parent.id, destination) { NexoWebArtworkStore.export(bundle, it) }
        assertEquals(parent.runId, record.runId)
        assertEquals(parent.projectId, record.projectId)
        assertEquals(record, NexoArtifactLedger(context).forSubject("conversation", "chat").single { it.id == record.id })
        val archived = requireNotNull(GeneratedFilesPublicationStore.read(context, record.id))
        fun bytes(uri: Uri) = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val manual = bytes(destination)
        assertArrayEquals(manual, File(workspace, record.path).readBytes())
        assertArrayEquals(manual, bytes(Uri.parse(archived.uri)))
        java.util.zip.ZipInputStream(manual.inputStream()).use { zip ->
            val contents = buildMap { while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes().toString(Charsets.UTF_8))
            } }
            assertEquals(mapOf("index.html" to source.readText(), style.name to style.readText()), contents)
        }
        val before = ledger.list(100)
        val bad = DocumentsContract.buildDocumentUri(authority, "root")
        assertTrue(runCatching { WebArtworkExport.save(context, bundle.id, null, bad) { NexoWebArtworkStore.export(bundle, it) } }.isFailure)
        assertEquals(before, ledger.list(100))
        assertEquals(listOf(File(workspace, record.path).name), File(workspace, "web-exports").list()!!.toList())
        assertTrue(ledger.remove(parent.id))
        val orphanExport = WebArtworkExport.save(context, bundle.id, parent.id, destination) { NexoWebArtworkStore.export(bundle, it) }
        assertTrue(orphanExport.subjectId == null && orphanExport.projectId == null)
        assertArrayEquals(bytes(destination), File(workspace, orphanExport.path).readBytes())
    }
    @Test fun anIncompleteExistingBundleCannotMasqueradeAsANewPublication() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = "<html>" + UUID.randomUUID() + "</html>"
        val bundle = NexoWebArtworkStore.prepareSource(context, source, "html")
        check(bundle.source.delete())
        val marker = File(bundle.root, "preserve.txt").apply { writeText("original") }
        val result = runCatching { NexoWebArtworkStore.prepareSource(context, source, "html") }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals("original", marker.readText())
        org.junit.Assert.assertNull(NexoWebArtworkStore.load(context, bundle.id))
    }

    @Test fun newIdentityUsesOnlyItsNexoArtworkRoot() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val legacyId = "b".repeat(64)
        val legacy = File(context.filesDir, "nexa-web-artworks/$legacyId").apply { check(mkdirs()) }
        File(legacy, "bundle.json").writeText("{\"entry\":\"index.html\",\"title\":\"Old\"}")
        File(legacy, "index.html").writeText("<html>Existing</html>")
        org.junit.Assert.assertNull(NexoWebArtworkStore.load(context, legacyId))
        val source = "<html>${UUID.randomUUID()}</html>"
        val current = NexoWebArtworkStore.prepareSource(context, source, "html")
        assertEquals("nexo-web-artworks", current.root.parentFile?.name)
        assertEquals("${current.id}.nexo-artwork.invalid", current.webOriginHost)
        assertEquals(source, NexoWebArtworkStore.load(context, current.id)?.source?.readText())
        assertTrue(File(legacy, "index.html").isFile)
    }
}
