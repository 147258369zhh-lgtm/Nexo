package io.github.mangi.nexo.agent.mcp

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Build
import android.os.Bundle
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import io.github.mangi.nexo.data.repository.GeneratedFilesPublicationStore
import io.github.mangi.nexo.data.repository.NexoArtifactLedger
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.io.File
import java.security.MessageDigest
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

class McpTableProbe : Instrumentation() {
    private var port = 0
    private var archive = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        port = arguments?.getString("port")?.toIntOrNull() ?: 0
        archive = arguments?.getString("archive") == "true"
        start()
    }

    override fun onStart() {
        val evidence = Bundle()
        val status = try {
            check(Build.HARDWARE in setOf("ranchu", "goldfish") && port in 1024..65535)
            runBlocking { exercise(evidence) }
            Activity.RESULT_OK
        } catch (failure: Throwable) {
            evidence.putString("failure", android.util.Log.getStackTraceString(failure))
            Activity.RESULT_CANCELED
        }
        finish(status, evidence)
    }

    private suspend fun exercise(evidence: Bundle) {
        McpServerRepository.init(targetContext)
        check(McpServerRepository.servers().isEmpty()) { "Use a clean emulator" }
        if (archive) chooseArchiveFolder()
        val server = McpServerSetting("tableprobe", "Table", "http://127.0.0.1:$port/mcp")
        val discovery = McpHttpClient(server, null).use { it.discoverTools() }
        val names = discovery.tools.map { it.name }.toSet()
        evidence.putString("discovered", names.sorted().joinToString(","))
        evidence.putString("protocol", discovery.protocolVersion)
        check(names == setOf("sort_rows", "preview_rows"))
        McpServerRepository.addUnconfigured(server.copy(tools = discovery.tools, enabledToolNames = names,
            lastProtocolVersion = discovery.protocolVersion, toolsExpireAt = System.currentTimeMillis() + 60_000))
        try {
            val snapshot = mcpRuntime.load()
            val schemas = JSONArray().also(snapshot::appendModelTools)
            val catalog = NexoLazyToolCatalog(InMemoryCapabilityDirectory(emptyList()), { true }, { true }, additionalSchemas = schemas)
            val query = JSONObject().put("query", "帮我把表格按列排序")
            val selected = catalog.execute("tool_search", query)!!.getJSONArray("tools").getJSONObject(0).getString("tool_id")
            val tool = requireNotNull(snapshot.resolve(selected))
            evidence.putString("selected", tool.definition.name)
            check(tool.definition.name == "sort_rows")
            check(catalog.execute("tool_activate", JSONObject().put("tool_id", selected))!!.getBoolean("ok"))
            mcpRuntime.executor(snapshot).use { executor ->
                val call = AgentToolProtocol.ToolCall("table-sort", selected, JSONObject().put("column", "amount").toString())
                val result = JSONObject(executor.execute(call).content)
                evidence.putString("receipt", result.toString().take(800))
                check(result.optBoolean("ok")) { result.toString() }
                if (archive) verifyArchive(snapshot, executor, evidence)
                McpServerRepository.delete(server.id)
                val revoked = JSONObject(executor.execute(call.copy(id = "after-disconnect")).content)
                check(revoked.optString("code") == "MCP_TOOL_UNAVAILABLE") { revoked.toString() }
                evidence.putString("disconnected", revoked.getString("code"))
            }
        } finally {
            if (McpServerRepository.serverById(server.id) != null) McpServerRepository.delete(server.id)
        }
    }

    private fun chooseArchiveFolder() {
        val authority = "com.android.externalstorage.documents"
        val document = "primary:Documents/NexoMcpArchiveProbe"
        val tree = DocumentsContract.buildTreeDocumentUri(authority, document)
        if (targetContext.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
            GeneratedFilesArchiveSettingsStore.selectTree(targetContext, tree, "NexoMcpArchiveProbe")
            return
        }
        val activity = startActivitySync(requireNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName)))
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri(authority, document))
        runOnMainSync { activity.startActivityForResult(pick, 6201) }
        val deadline = android.os.SystemClock.elapsedRealtime() + 120_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            try {
                GeneratedFilesArchiveSettingsStore.selectTree(targetContext, tree, "NexoMcpArchiveProbe")
                return
            } catch (_: SecurityException) { Thread.sleep(250) }
        }
        error("The test archive folder was not granted by the system picker")
    }

    private fun verifyArchive(snapshot: McpRunDirectory, executor: McpToolExecutor, evidence: Bundle) {
        val reader = snapshot.tools.single { it.resourceReader }
        val call = AgentToolProtocol.ToolCall("read-sorted-file", reader.modelName,
            JSONObject().put("uri", "table://reports/sorted.csv").toString())
        val output = runBlocking { executor.execute(call) }
        check(output.files.size == 1) { "Resource reader returned ${output.content.take(500)}" }
        val file = output.files.single()
        check(file.name == "sorted.csv" && file.mediaType == "text/csv")
        val run = RunId(java.util.UUID.randomUUID().toString())
        val controller = AgentRunController().apply { bindExecutionIdentity(RunRequest(runId = run, source = RunSource.CHAT,
            mode = RunMode.CHAT, hostId = HostId("native-android"), budget = RunBudget(hardDurationMs = 30_000))) }
        val registered = RuntimeInvocationScope.withController(controller) {
            RunArtifactCapture.externalResult(targetContext, call, output, "conversation", run.value)
        }
        val id = registered.artifacts.single().id
        val saved = JSONObject(registered.content).getJSONArray("artifacts").getJSONObject(0)
        check(saved.getString("id") == id && File(saved.getString("path")).readBytes().contentEquals(file.bytes))
        check(NexoArtifactLedger(targetContext).forSubject("conversation", run.value).single().id == id)
        val receipt = GeneratedFilesPublicationStore.attachReceipt(targetContext, id, JSONObject())
        check(receipt.optString("publication") == "published") { receipt.toString() }
        val uri = Uri.parse(receipt.getString("visible_uri"))
        check(DocumentsContract.getTreeDocumentId(uri) == "primary:Documents/NexoMcpArchiveProbe")
        val bytes = requireNotNull(targetContext.contentResolver.openInputStream(uri)).use { it.readBytes() }
        check(bytes.contentEquals(file.bytes))
        fun replay() = RuntimeInvocationScope.withController(controller) {
            RunArtifactCapture.externalResult(targetContext, call, output, "conversation", run.value)
        }
        check(replay().artifacts.single().id == id)
        val second = GeneratedFilesPublicationStore.attachReceipt(targetContext, id, JSONObject())
        check(second.getString("visible_uri") == uri.toString())
        val workspace = File(saved.getString("path"))
        val edited = file.bytes.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        workspace.writeBytes(edited)
        val conflict = replay()
        check(conflict.artifacts.isEmpty() && JSONObject(conflict.content).optString("artifact_registration") == "content_conflict")
        check(workspace.readBytes().contentEquals(edited))
        check(requireNotNull(targetContext.contentResolver.openInputStream(uri)).use { it.readBytes() }.contentEquals(file.bytes))
        evidence.putString("replay", "same id and URI; edited workspace and original archive preserved")
        evidence.putString("archive_path", receipt.getString("visible_path"))
        evidence.putString("archive_sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        evidence.putInt("archive_bytes", bytes.size)
    }
}
