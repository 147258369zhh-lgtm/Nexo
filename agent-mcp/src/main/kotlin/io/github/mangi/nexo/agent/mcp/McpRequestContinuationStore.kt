package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.data.model.McpServerSetting
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** One record belongs to one original tool call; no credentials or reusable transport session ids are saved. */
class McpRequestContinuationStore(context: Context) {
    private val root = File(context.applicationContext.noBackupFilesDir, "mcp-continuations")
    fun create(body: JSONObject): McpContinuationSession = synchronized(lock) {
        check(root.isDirectory || root.mkdirs())
        // Protocol state expires after 30 minutes and is never transported by backup.
        val obsolete = System.currentTimeMillis() - 60 * 60_000L
        root.listFiles()?.filter { it.isFile && (it.name.endsWith(".json") || it.name.endsWith(".json.tmp")) && it.lastModified() < obsolete }?.forEach {
            Files.deleteIfExists(it.toPath())
        }
        require((root.listFiles()?.count { it.name.endsWith(".json") } ?: 0) < 128) { "MCP_CONTINUATION_STORAGE_LIMIT" }
        val id = "mcp-cont-${UUID.randomUUID()}"
        body.put("id", id).put("created_at", System.currentTimeMillis()).put("updated_at", System.currentTimeMillis())
        body.put("expires_at", System.currentTimeMillis() + 30 * 60_000L)
        write(id, body)
        McpContinuationSession(this, id)
    }
    fun read(id: String): JSONObject = synchronized(lock) {
        val file = target(id)
        require(file.isFile && file.length() <= MAX_BYTES) { "MCP_CONTINUATION_UNAVAILABLE" }
        val bytes = file.inputStream().use { it.readNBytes(MAX_BYTES.toInt() + 1) }
        require(bytes.size <= MAX_BYTES)
        JSONObject(bytes.toString(Charsets.UTF_8)).also { require(it.getString("id") == id) }
    }
    fun update(id: String, change: (JSONObject) -> Unit): JSONObject = synchronized(lock) {
        val body = read(id); change(body); body.put("updated_at", System.currentTimeMillis()); write(id, body); body
    }
    fun snapshots(): List<JSONObject> = synchronized(lock) {
        var bytes = 0L
        root.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.sortedByDescending { it.lastModified() }?.take(32)?.mapNotNull { file ->
            bytes += file.length()
            if (bytes > 24L * 1024 * 1024) null else runCatching { read(file.name.removeSuffix(".json")) }.getOrNull()
        }.orEmpty()
    }
    private fun write(id: String, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "MCP_CONTINUATION_TOO_LARGE" }
        val destination = target(id).toPath()
        val staged = root.toPath().resolve("$id.json.tmp")
        try {
            staged.toFile().outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staged, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(staged)
        }
    }
    private fun target(id: String): File {
        require(id.matches(Regex("mcp-cont-[a-f0-9-]{36}"))) { "MCP_CONTINUATION_ID_INVALID" }
        check(root.isDirectory || root.mkdirs())
        return File(root, "$id.json")
    }
    companion object {
        private val lock = Any()
        private const val MAX_BYTES = 24L * 1024 * 1024
        fun fingerprint(server: McpServerSetting, token: String?, boundRevision: String? = null): String = digest(JSONObject()
            .put("id", server.id).put("url", server.url).put("transport", server.transportType)
            .put("protocol", server.protocolMode).put("authorization", server.authorizationType)
            .put("stdio_command", server.stdioCommand).put("stdio_arguments", JSONArray(server.stdioArguments))
            .put("launch", server.launchCommand).put("working_directory", server.workingDirectory)
            .put("credential_digest", digest(boundRevision ?: token.orEmpty())).toString())
        private fun digest(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

class McpContinuationSession(private val store: McpRequestContinuationStore, val id: String) {
    val originRunId: String get() = store.read(id).getString("origin_run_id")
    val callId: String get() = store.read(id).getString("tool_call_id")
    val toolName: String get() = store.read(id).getString("model_tool_name")
    fun snapshot(): JSONObject = store.read(id)
    fun checkpoint(result: JSONObject) {
        val opaque = result.opt("requestState") as? String
        require(!opaque.isNullOrEmpty()) { "MCP_OPAQUE_STATE_REQUIRED" }
        store.update(id) { body ->
            val previous = body.optJSONObject("server_result")?.toString()
            if (previous != result.toString()) {
                body.put("input_responses", JSONObject()).put("form_progress", JSONObject()).remove("last_input_body")
                body.remove("last_input_ref")
            }
            body.put("server_result", JSONObject(result.toString())).put("request_state", opaque).put("state", "waiting")
        }
    }
    fun response(requestId: String): JSONObject? = store.read(id).getJSONObject("input_responses").optJSONObject(requestId)
    fun saveResponse(requestId: String, response: JSONObject) = store.update(id) { body ->
        body.getJSONObject("input_responses").put(requestId, JSONObject(response.toString()))
    }
    fun progress(requestId: String): JSONObject = store.read(id).getJSONObject("form_progress").optJSONObject(requestId) ?: JSONObject()
    fun saveProgress(requestId: String, values: JSONObject, completedPage: Int) = store.update(id) { body ->
        body.getJSONObject("form_progress").put(requestId, JSONObject().put("values", JSONObject(values.toString())).put("completed_page", completedPage))
        body.getJSONObject("input_responses").remove(requestId)
    }
    fun rememberQuestion(body: JSONObject, reference: String) = store.update(id) {
        it.put("last_input_body", JSONObject(body.toString())).put("last_input_ref", reference).remove("recovery_claim")
    }
    fun ready(params: JSONObject) = store.update(id) { it.put("retry_params", JSONObject(params.toString())).put("state", "ready") }
    fun dispatched() = store.update(id) { body ->
        check(body.optString("state") == "ready") { "MCP_CONTINUATION_ALREADY_DISPATCHED" }
        body.put("state", "dispatched")
    }
    fun received(result: JSONObject) {
        if (result.optString("resultType") == "complete") store.update(id) { it.put("final_result", JSONObject(result.toString())).put("state", "completed") }
        else if (result.optString("resultType") == "input_required" && !result.optString("requestState").isNullOrEmpty()) checkpoint(result)
        else unrecoverable("MCP_CONTINUATION_RESULT_UNSUPPORTED")
    }
    fun unrecoverable(reason: String) = store.update(id) { it.put("state", "unrecoverable").put("failure", reason) }
    fun claimRecovery(runId: String) = store.update(id) { body ->
        require(body.optString("state") in setOf("waiting", "ready", "completed")) { "MCP_CONTINUATION_NOT_SAFE_TO_RETRY" }
        require(body.optString("recovery_claim").isEmpty()) { "MCP_CONTINUATION_ALREADY_CLAIMED" }
        body.put("recovery_claim", runId)
    }
}
