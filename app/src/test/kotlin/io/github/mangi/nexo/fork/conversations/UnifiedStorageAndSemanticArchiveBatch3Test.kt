package io.github.mangi.nexo.fork.conversations

import android.Manifest
import android.app.Application
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import io.github.mangi.nexo.data.repository.AutoBackupDocuments
import io.github.mangi.nexo.data.repository.AutoBackupSettings
import io.github.mangi.nexo.data.repository.GeneratedFilesArchive
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UnifiedStorageAndSemanticArchiveBatch3Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: Batch3MemoryDocumentsProvider

    @Before
    fun setup() {
        provider = Batch3MemoryDocumentsProvider()
        provider.attachInfo(
            context,
            ProviderInfo().apply {
                authority = AUTHORITY
                exported = true
                grantUriPermissions = true
                readPermission = Manifest.permission.MANAGE_DOCUMENTS
                writePermission = Manifest.permission.MANAGE_DOCUMENTS
            },
        )
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
    }

    @Test
    fun unifiedStorageRootTogglesAndBackupFallbackWorkCleanly() {
        val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root")
        GeneratedFilesArchiveSettingsStore.selectTree(context, tree, "UnifiedRoot")

        // Verify conversation category uses "对话文件"
        val sample = File(context.cacheDir, "note.txt").apply { writeText("hello nexo") }
        val convPublished = GeneratedFilesArchive.publish(
            context = context,
            source = sample,
            runId = "r1",
            subjectType = "conversation",
            subjectId = "c-101",
            label = "note.txt",
        )
        assertNotNull(convPublished)
        assertEquals("对话文件/c-101/note.txt", convPublished!!.relativePath)

        // Verify plugin export helper
        val zipSample = File(context.cacheDir, "calc.nexusapp").apply { writeText("zipbytes") }
        val pluginPublished = GeneratedFilesArchive.publishCustomFile(
            context = context,
            category = "plugin_export",
            subFolder = "calc",
            fileName = "calc-v1.nexusapp",
            expectedBytes = zipSample.length(),
        ) { zipSample.inputStream() }
        assertNotNull(pluginPublished)
        assertEquals("插件导出/calc/calc-v1.nexusapp", pluginPublished!!.relativePath)

        // Verify category toggle disables publishing for that category
        GeneratedFilesArchiveSettingsStore.updateCategoryToggles(context) { it.copy(syncPluginExports = false) }
        val blocked = GeneratedFilesArchive.publishCustomFile(
            context = context,
            category = "plugin_export",
            subFolder = "calc",
            fileName = "calc-v2.nexusapp",
        ) { zipSample.inputStream() }
        assertNull(blocked)

        // Verify AutoBackupDocuments.resolveTarget falls back to "自动备份" subfolder under unified root
        val (resolvedTree, backupParentId) = AutoBackupDocuments.resolveTarget(context, AutoBackupSettings(tree = ""))
        assertEquals(tree, resolvedTree)
        assertTrue(provider.directories().contains("自动备份"))
        assertTrue(backupParentId.isNotBlank())

        // Disabling syncBackups prevents fallback resolution
        GeneratedFilesArchiveSettingsStore.updateCategoryToggles(context) { it.copy(syncBackups = false) }
        val fallbackFailure = runCatching {
            AutoBackupDocuments.resolveTarget(context, AutoBackupSettings(tree = ""))
        }.exceptionOrNull()
        assertNotNull(fallbackFailure)
    }

    private companion object {
        const val AUTHORITY = "io.github.mangi.nexo.test.batch3documents"
    }
}

internal class Batch3MemoryDocumentsProvider : DocumentsProvider() {
    private data class Node(
        val id: String,
        val parentId: String?,
        var name: String,
        val directory: Boolean,
        val file: File? = null,
    )

    private var seq = 0
    private val nodes = linkedMapOf("root" to Node("root", null, "UnifiedRoot", true))

    fun directories(): List<String> = nodes.values.filter { it.directory }.map { it.name }

    override fun onCreate() = true

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = requireNotNull(nodes[parentDocumentId])
        require(parent.directory)
        val id = "doc-${++seq}"
        val dir = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
        nodes[id] = Node(
            id = id,
            parentId = parentDocumentId,
            name = displayName,
            directory = dir,
            file = if (dir) null else File.createTempFile("b3-", ".bin", requireNotNull(context).cacheDir),
        )
        return id
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        requireNotNull(nodes[documentId]).name = displayName
        return documentId
    }

    override fun deleteDocument(documentId: String) {
        requireNotNull(nodes.remove(documentId)).file?.delete()
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_TITLE)
        return MatrixCursor(cols).apply {
            addRow(cols.map {
                when (it) {
                    DocumentsContract.Root.COLUMN_ROOT_ID -> "root"
                    DocumentsContract.Root.COLUMN_TITLE -> "UnifiedRoot"
                    else -> null
                }
            })
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        rows(listOf(documentId), projection)

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        rows(nodes.values.filter { it.parentId == parentDocumentId }.map { it.id }, projection)

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        var current = nodes[documentId]?.parentId
        while (current != null) {
            if (current == parentDocumentId) return true
            current = nodes[current]?.parentId
        }
        return false
    }

    private fun rows(ids: List<String>, projection: Array<out String>?): Cursor {
        val cols = projection ?: arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        return MatrixCursor(cols).apply {
            ids.forEach { id ->
                val node = nodes[id] ?: return@forEach
                addRow(cols.map { col ->
                    when (col) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> node.name
                        DocumentsContract.Document.COLUMN_MIME_TYPE ->
                            if (node.directory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                        DocumentsContract.Document.COLUMN_SIZE -> node.file?.length()
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> node.file?.lastModified()
                        DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_SUPPORTS_RENAME
                        else -> null
                    }
                })
            }
        }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val file = nodes[documentId]?.file ?: throw FileNotFoundException(documentId)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }
}
