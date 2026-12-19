package io.github.mangi.nexo.fork.tasks

import android.Manifest
import android.app.Application
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.provider.DocumentsContract
import io.github.mangi.nexo.data.repository.BackupTestDocumentsProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36, 37], application = Application::class)
class AutomationFilePipelineTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val authority = "nexo.automation.test.documents"
    private lateinit var provider: BackupTestDocumentsProvider
    @Before fun setup() {
        AgentTaskDatabase.closeForTests(); io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        provider = BackupTestDocumentsProvider()
        provider.attachInfo(context, ProviderInfo().apply { authority = this@AutomationFilePipelineTest.authority; exported = true; grantUriPermissions = true
            readPermission = Manifest.permission.MANAGE_DOCUMENTS; writePermission = Manifest.permission.MANAGE_DOCUMENTS })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }
    @After fun close() { AgentTaskDatabase.closeForTests() }

    @Test fun baselineThenNewExcelQueuesOnceAndImportsToolReadableBytes() = runBlocking {
        val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(children, arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        ), Bundle.EMPTY, null)?.close()
        val db = AgentTaskDatabase.get(context)
        val id = AutomationRepository(db).save(null, "表格处理", "读取触发文件并核对表格", AutomationSpec(),
            AutomationTriggerEntity("", "", AutomationTrigger.FILE_CREATED.name, tree.toString(), "xlsx"), null)
        provider.seed("existing.xlsx")
        AutomationTriggers.poll(context)
        assertTrue(db.agentTaskDao().runsForDefinition(id).isEmpty())
        provider.seed("new-report.xlsx"); provider.seed("notes.txt")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "file-2")
        val bytes = byteArrayOf(80, 75, 3, 4, 42)
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        AutomationTriggers.poll(context); AutomationTriggers.poll(context)
        val runs = db.agentTaskDao().runsForDefinition(id)
        val trigger = db.triggerDao().get("trigger:$id")
        assertEquals("expected one run; trigger=${trigger?.detail.orEmpty()}", 1, runs.size)
        val run = runs.single()
        val payload = JSONObject(db.agentTaskDao().events(run.id).single().payloadJson)
        assertEquals(uri.toString(), payload.getString("fileUri"))
        val imported = AutomationInputFiles.import(context, run.id, payload)
        assertEquals("new-report.xlsx", imported.getString("name")); assertTrue(imported.getBoolean("isCopy"))
        assertArrayEquals(bytes, File(imported.getString("importedPath")).readBytes())
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        // A WAIT resume keeps the original imported bytes even if the external file changed.
        context.contentResolver.openOutputStream(uri)!!.use { it.write(byteArrayOf(9, 8, 7)) }
        val resumed = AutomationInputFiles.import(context, run.id, payload)
        assertEquals(imported.getString("importedPath"), resumed.getString("importedPath"))
        val copy = File(resumed.getString("importedPath"))
        assertArrayEquals(bytes, copy.readBytes())
        copy.writeBytes(bytes.reversedArray())
        assertThrows(IllegalArgumentException::class.java) { AutomationInputFiles.import(context, run.id, payload) }
        assertArrayEquals(bytes.reversedArray(), copy.readBytes())
        copy.writeBytes(bytes)
        val state = File(copy.parentFile, ".nexo-input-state.json")
        val metadata = JSONObject(state.readText())
        metadata.remove("taskRunId")
        metadata.remove("sha256")
        state.writeText(metadata.toString())
        assertEquals(copy.path, AutomationInputFiles.import(context, run.id, payload).getString("importedPath"))
        state.writeBytes(ByteArray(1024 * 1024 + 1))
        assertThrows(IllegalArgumentException::class.java) { AutomationInputFiles.import(context, run.id, payload) }
        assertEquals(1024L * 1024L + 1, state.length())
        assertArrayEquals(bytes, copy.readBytes())
    }
}
