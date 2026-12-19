package io.github.mangi.nexo.agent.mcp.server

import android.content.Context
import android.content.Intent
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class McpHostState(val address: String? = null, val starting: Boolean = false, val error: String? = null)
data class McpCallSummary(val time: Long, val tool: String, val outcome: String)
data class McpNoteRequest(val id: String, val title: String, val text: String)

/** Foreground service owns the listening socket. The application boundary handles local commands. */
class LocalMcpHost(private val service: Class<out LocalMcpService>) {
    companion object { const val PORT = 8791 }
    private val runtime = MutableStateFlow(McpHostState())
    private val options = MutableStateFlow(McpServerSettings())
    private val pending = MutableStateFlow<McpNoteRequest?>(null)
    private val history = MutableStateFlow<List<McpCallSummary>>(emptyList())
    val state = runtime.asStateFlow()
    val settings = options.asStateFlow()
    val confirmation = pending.asStateFlow()
    val calls = history.asStateFlow()
    private var reply: CompletableDeferred<Boolean>? = null
    private var initialized = false
    @Volatile private var secret = byteArrayOf()

    private fun file(context: Context) = File(context.noBackupFilesDir, "local-mcp-settings.v1")
    private fun recent(entries: List<McpCallSummary>, now: Long = System.currentTimeMillis()) =
        entries.filter { now - it.time in 0L until 86_400_000L }.take(400)

    @Synchronized fun load(context: Context) {
        if (initialized) return
        val data = runCatching { JSONObject(file(context).readBytes().decodeToString()) }.getOrNull()
        if (data != null) {
            options.value = McpServerSettings(data.optBoolean("device"), data.optBoolean("notes"),
                data.optString("alias").takeIf { it.isNotEmpty() })
            val rows = data.optJSONArray("calls") ?: JSONArray()
            history.value = recent((0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                McpCallSummary(row.optLong("time"), row.optString("tool"), row.optString("outcome"))
            })
        }
        initialized = true
    }

    private fun persist(context: Context, value: McpServerSettings, logs: List<McpCallSummary>) {
        val data = JSONObject().put("device", value.device).put("notes", value.notes)
            .put("alias", value.tlsAlias).put("calls", JSONArray(logs.map {
                JSONObject().put("time", it.time).put("tool", it.tool).put("outcome", it.outcome)
            }))
        file(context).replaceMcpData(data.toString().toByteArray())
    }

    @Synchronized fun configure(context: Context, update: (McpServerSettings) -> McpServerSettings) {
        load(context)
        val next = update(options.value)
        if (next.tlsAlias != options.value.tlsAlias) require(runtime.value.address == null && !runtime.value.starting)
        persist(context, next, recent(history.value))
        options.value = next
        if (!next.notes) reply?.complete(false)
    }

    @Synchronized internal fun audit(context: Context, tool: String, outcome: String) {
        load(context)
        history.value = recent(listOf(McpCallSummary(System.currentTimeMillis(), tool, outcome)) + history.value)
        runCatching { persist(context, options.value, history.value) }
    }
    @Synchronized fun refreshHistory(context: Context) {
        val entries = recent(history.value)
        if (entries != history.value) {
            history.value = entries
            runCatching { persist(context, options.value, entries) }
        }
    }
    @Synchronized fun answer(id: String, approved: Boolean) {
        if (pending.value?.id == id) reply?.complete(approved)
    }
    internal suspend fun ask(title: String, text: String, timeout: Long = 45_000): Boolean {
        val response = CompletableDeferred<Boolean>()
        synchronized(this) {
            if (reply != null || !options.value.notes || runtime.value.address == null) return false
            reply = response
            pending.value = McpNoteRequest(UUID.randomUUID().toString(), title, text)
        }
        return try {
            withTimeoutOrNull(timeout) { response.await() } == true
        } finally {
            synchronized(this) {
                if (reply === response) {
                    reply = null
                    pending.value = null
                }
            }
        }
    }
    fun configureLan(context: Context, alias: String) {
        McpServerAccess.tls(context, alias, McpServerAccess.wifiAddress(context))
        configure(context) { it.copy(tlsAlias = alias) }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val intent = Intent(context, service)
        if (enabled) {
            if (runtime.value.address != null || runtime.value.starting) return
            runtime.value = McpHostState(starting = true)
            runCatching { checkNotNull(context.startForegroundService(intent.setAction(LocalMcpService.START))) }
                .onFailure { stopped("系统未允许启动前台服务") }
        } else {
            stopped()
            context.stopService(intent)
        }
    }
    @Synchronized fun token(context: Context, rotate: Boolean = false): String {
        val key = McpServerAccess(context).token(rotate)
        if (rotate) reply?.complete(false)
        secret = key.toByteArray()
        return key
    }
    internal fun authorized(supplied: String) = runtime.value.address != null && McpServerAccess.matches(secret, supplied)
    internal fun listening(address: String) { runtime.value = McpHostState(address) }
    @Synchronized internal fun stopped(error: String? = null) {
        secret = byteArrayOf()
        reply?.complete(false)
        runtime.value = McpHostState(error = error)
    }
}
