package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.terminal.RuntimeFileTransferLimits
import android.app.Application
import android.net.Uri
import io.github.zhh_lgtm.nexo.workspace.files.FileToolBackend
import io.github.zhh_lgtm.nexo.workspace.files.FileToolStat
import io.github.zhh_lgtm.nexo.workspace.files.FileToolKind
import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import org.junit.Assert.assertArrayEquals
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WorkspaceFileStoreTest {
    @Test
    fun folderExportWritesCompleteZipThroughDocumentDestination() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = WorkspaceFileStore(context)
        store.createDirectory("", "export-folder")
        store.createDirectory("export-folder", "empty")
        val root = TerminalPrivateStorage.workspace(context.filesDir)
        File(root, "export-folder/report.txt").writeText("报告正文")
        val destination = File(context.cacheDir, "folder.zip")
        store.exportFolder("export-folder", Uri.fromFile(destination))
        val entries = mutableListOf<String>()
        java.util.zip.ZipInputStream(destination.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries += entry.name
                if (entry.name.endsWith("report.txt")) assertEquals("报告正文", zip.readBytes().toString(Charsets.UTF_8))
            }
        }
        assertTrue(entries.contains("export-folder/empty/"))
        assertTrue(entries.contains("export-folder/report.txt"))
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("workspace-export-") })
    }

    @Test
    fun failedFolderPreparationLeavesDestinationUntouchedAndCleansStaging() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = WorkspaceFileStore(context)
        val destination = File(context.cacheDir, "existing.zip").apply { writeText("existing") }
        assertTrue(runCatching { store.exportFolder("missing", Uri.fromFile(destination)) }.isFailure)
        assertEquals("existing", destination.readText())
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("workspace-export-") })
    }

    @Test
    fun recursiveSearchUsesTheSelectedBackendForRootOwnedText() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val content = "Root 生成的报告".toByteArray()
        var reads = 0
        val store = WorkspaceFileStore(context) { root ->
            val artifact = File(root, "root.txt").path
            object : FileToolBackend by LocalFileToolBackend(RuntimeFileTransferLimits, root) {
                override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?) =
                    io.github.zhh_lgtm.nexo.workspace.files.FileToolDirectoryPage(
                        listOf(FileToolStat(artifact, "root.txt", FileToolKind.FILE, content.size.toLong(), "1")),
                        1, false, "1",
                    )
                override fun stat(path: String) = FileToolStat(path, File(path).name,
                    if (path == artifact) FileToolKind.FILE else FileToolKind.DIRECTORY,
                    if (path == artifact) content.size.toLong() else 0, "1")
                override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
                    reads++
                    return content.copyOfRange(offset.toInt(), minOf(content.size, offset.toInt() + limit))
                }
            }
        }
        val result = store.search("", "报告", true)
        assertEquals(listOf("root.txt"), result.hits.map { it.path })
        assertTrue(reads > 0)
    }

    @Test
    fun exportUsesThePrivilegedBackendForAnAppUnreadableArtifact() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val bytes = ByteArray(70_000) { (it % 256).toByte() }
        var reads = 0
        val store = WorkspaceFileStore(context) { root ->
            object : FileToolBackend by LocalFileToolBackend(RuntimeFileTransferLimits, root) {
                override val identity = "root"
                override fun stat(path: String) = FileToolStat(path, "root.bin", FileToolKind.FILE, bytes.size.toLong(), "revision")
                override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
                    reads++
                    return bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + limit))
                }
            }
        }
        val destination = File(context.cacheDir, "export.bin")
        store.exportFile("root.bin", Uri.fromFile(destination))
        assertArrayEquals(bytes, destination.readBytes())
        assertTrue(reads > 1)
    }

    @Test
    fun changedShareSourceDoesNotLeaveAPartialCacheFile() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = WorkspaceFileStore(context) { root ->
            object : FileToolBackend by LocalFileToolBackend(RuntimeFileTransferLimits, root) {
                override fun stat(path: String) = FileToolStat(path, "changed-share.bin", FileToolKind.FILE, 2, "revision")
                override fun readBytes(path: String, offset: Long, limit: Int) =
                    if (offset == 0L) byteArrayOf(1) else byteArrayOf()
            }
        }
        val failure = runCatching { store.prepareShare("changed-share.bin") }.exceptionOrNull()
        assertEquals("WORKSPACE_FILE_CHANGED", failure?.message)
        assertTrue(File(context.cacheDir, "workspace-share").list().orEmpty().none { it.endsWith("-changed-share.bin") })
    }

    @Test
    fun freshWorkspaceCanBeListedWithoutRuntimeInitialization() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = WorkspaceFileStore(context)

        assertTrue(store.list("").isEmpty())
        assertTrue(TerminalPrivateStorage.workspace(context.filesDir).isDirectory)
    }

    @Test
    fun existingWorkspaceFilesRemainVisible() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val legacy = File(context.filesDir, "terminal/workspace").apply { mkdirs() }
        File(legacy, "saved.txt").writeText("saved")

        val entries = WorkspaceFileStore(context).list("")

        assertEquals(listOf("saved.txt"), entries.map { it.path })
        assertEquals("saved", File(legacy, "saved.txt").readText())
    }

    @Test
    fun fileManagementOperationsStayWithinTheWorkspace() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = WorkspaceFileStore(context)
        val root = TerminalPrivateStorage.workspace(context.filesDir)
        val folder = "op-${UUID.randomUUID()}"
        val destinationFolder = "dest-${UUID.randomUUID()}"

        store.createDirectory("", folder)
        store.createDirectory("", destinationFolder)
        File(root, "$folder/source.txt").writeText("hello workspace", Charsets.UTF_8)
        store.rename("$folder/source.txt", "renamed.txt")

        val preview = store.preview("$folder/renamed.txt")
        assertEquals("hello workspace", preview.text)
        assertFalse(preview.binary)

        store.copyInto("$folder/renamed.txt", destinationFolder)
        assertTrue(File(root, "$destinationFolder/renamed.txt").isFile)

        store.delete("$folder/renamed.txt")
        store.moveInto("$destinationFolder/renamed.txt", folder)
        assertFalse(File(root, "$destinationFolder/renamed.txt").exists())
        assertTrue(File(root, "$folder/renamed.txt").isFile)

        store.delete("$folder/renamed.txt")
        store.delete(folder)
        store.delete(destinationFolder)
        assertFalse(File(root, folder).exists())
        assertFalse(File(root, destinationFolder).exists())
    }

    @Test
    fun pathTraversalIsRejectedBeforeTheBackendRuns() = runBlocking {
        val store = WorkspaceFileStore(RuntimeEnvironment.getApplication())
        val rejected = runCatching { store.list("../outside") }.exceptionOrNull()

        assertTrue(rejected is IllegalArgumentException)
        assertEquals("WORKSPACE_PATH_OUTSIDE_ROOT", rejected?.message)
    }

    @Test
    fun copyReportsAnExistingDestinationWithoutOverwritingIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = WorkspaceFileStore(context)
        val root = TerminalPrivateStorage.workspace(context.filesDir)
        val sourceFolder = "source-${UUID.randomUUID()}"
        val destinationFolder = "target-${UUID.randomUUID()}"
        store.createDirectory("", sourceFolder)
        store.createDirectory("", destinationFolder)
        File(root, "$sourceFolder/report.txt").writeText("source")
        File(root, "$destinationFolder/report.txt").writeText("existing")

        val error = runCatching { store.copyInto("$sourceFolder/report.txt", destinationFolder) }.exceptionOrNull()

        assertTrue(error is io.github.zhh_lgtm.nexo.workspace.files.FileToolException)
        assertEquals("existing", File(root, "$destinationFolder/report.txt").readText())
        store.delete(sourceFolder)
        store.delete(destinationFolder)
    }

    @Test
    fun selectedCopyKeepsReadsSearchAndWritesInsideItsOwnDirectory() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val root = TerminalPrivateStorage.workspace(context.filesDir).apply { mkdirs() }
        val copyPath = "projects/selected/files"
        val otherPath = "projects/other/files"
        File(root, copyPath).mkdirs()
        File(root, otherPath).mkdirs()
        File(root, "$copyPath/report.txt").writeText("selected report")
        File(root, "$otherPath/report.txt").writeText("other report")
        val store = WorkspaceFileStore(context, boundaryPath = copyPath)

        assertEquals(listOf("$copyPath/report.txt"), store.list(copyPath).map { it.path })
        assertEquals(listOf("$copyPath/report.txt"), store.search(copyPath, "report", includeContents = false).hits.map { it.path })
        assertTrue(runCatching { store.list("") }.isFailure)
        assertTrue(runCatching { store.preview("$otherPath/report.txt") }.isFailure)
        assertTrue(runCatching { store.copyInto("$copyPath/report.txt", otherPath) }.isFailure)
        assertTrue(runCatching { store.moveInto("$copyPath/report.txt", otherPath) }.isFailure)
        assertTrue(runCatching { store.delete(copyPath) }.isFailure)
        assertTrue(runCatching { store.rename(copyPath, "renamed") }.isFailure)
        assertTrue(runCatching { store.importFile(Uri.parse("content://example/report")) }.isFailure)
        assertEquals("selected report", File(root, "$copyPath/report.txt").readText())
        assertEquals("other report", File(root, "$otherPath/report.txt").readText())
    }
}
