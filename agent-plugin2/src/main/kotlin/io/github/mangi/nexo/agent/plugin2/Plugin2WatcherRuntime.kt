package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** The host selects eligible records and validates the install before and after invoking its backend. */
abstract class Plugin2WatcherRuntime protected constructor(
    private val snapshotFile: File,
    private val handlerInvoker: suspend (record: Plugin2Record, handler: String, args: JSONObject) -> JSONObject,
    private val appendLog: (pluginId: String, level: String, message: String) -> Unit,
    private val watcherTimeoutMs: Long,
    private val clockMs: () -> Long,
    private val defaultEmitter: () -> Plugin2ProactiveProposalEmitter?,
) {
    @Volatile
    var proposalEmitter: Plugin2ProactiveProposalEmitter? = null

    private val fileLock = Any()
    private val active = mutableMapOf<String, Any>()
    private val snapshots = ConcurrentHashMap<String, Plugin2WatcherSnapshot>()
    private val _snapshotsFlow = MutableStateFlow<Map<String, Plugin2WatcherSnapshot>>(emptyMap())
    val snapshotsFlow: StateFlow<Map<String, Plugin2WatcherSnapshot>> = _snapshotsFlow.asStateFlow()

    init { loadSnapshotsFromDisk() }

    fun snapshotFor(pluginId: String, watcherId: String): Plugin2WatcherSnapshot? =
        snapshots[Plugin2WatcherSnapshot.snapshotKey(pluginId, watcherId)]

    fun snapshotsForPlugin(pluginId: String): List<Plugin2WatcherSnapshot> =
        snapshots.values.filter { it.pluginId == pluginId }.sortedByDescending { it.lastRunAt }

    fun latestSnapshotForPlugin(pluginId: String): Plugin2WatcherSnapshot? =
        snapshotsForPlugin(pluginId).firstOrNull()

    fun clearSnapshots(pluginId: String): Unit = synchronized(fileLock) {
        // Invalidate unfinished runs too, even when there is no previous snapshot.
        active.keys.removeAll { it.startsWith("$pluginId::") }
        if (snapshots.keys.removeAll { it.startsWith("$pluginId::") }) persistAndPublish(pluginId)
    }

    protected suspend fun executeWatcher(
        record: Plugin2Record,
        watcher: Plugin2WatcherRef,
        triggerEvent: String,
        extraPayload: JSONObject,
        force: Boolean,
    ): Plugin2WatcherRunOutcome {
        val startedAt = clockMs()
        val key = Plugin2WatcherSnapshot.snapshotKey(record.id, watcher.id)
        val token = Any()
        synchronized(fileLock) {
            if (key in active) return Plugin2WatcherRunOutcome(record.id, watcher.id, true, skippedReason = "ALREADY_RUNNING")
            active[key] = token
        }
        try {
            return runOnce(record, watcher, triggerEvent, extraPayload, force, startedAt, key, token)
        } finally {
            synchronized(fileLock) { active.remove(key, token) }
        }
    }

    private suspend fun runOnce(
        record: Plugin2Record,
        watcher: Plugin2WatcherRef,
        triggerEvent: String,
        extraPayload: JSONObject,
        force: Boolean,
        startedAt: Long,
        key: String,
        token: Any,
    ): Plugin2WatcherRunOutcome {
        currentCoroutineContext().ensureActive()
        val previous = snapshots[key]
        val cooldownMs = watcher.intervalMinutes.coerceAtLeast(Plugin2WatcherRef.MIN_INTERVAL_MINUTES) * 60_000L
        if (!force && previous != null && previous.lastRunAt > 0L && (startedAt - previous.lastRunAt) < cooldownMs) {
            return Plugin2WatcherRunOutcome(record.id, watcher.id, true, skippedReason = "COOLDOWN", summary = previous.lastSummary)
        }
        val args = JSONObject(extraPayload.toString())
            .put("_event", triggerEvent)
            .put("_watcherId", watcher.id)
            .put("_watcherTitle", watcher.title)
            .put("_triggeredAt", startedAt)
            .put("_lastRunAt", previous?.lastRunAt ?: 0L)
            .put("_invocationPath", PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE.wireValue)

        return try {
            val result = withTimeoutOrNull(watcherTimeoutMs.coerceIn(MIN_WATCHER_TIMEOUT_MS, MAX_WATCHER_TIMEOUT_MS)) {
                handlerInvoker(record, watcher.handler, args)
            }
            currentCoroutineContext().ensureActive()
            if (result == null) return recordFailure(record, watcher, previous, startedAt, "WATCHER_TIMEOUT", token)
            if (synchronized(fileLock) { active[key] !== token }) {
                return Plugin2WatcherRunOutcome(record.id, watcher.id, true, skippedReason = "CLEARED")
            }
            val finishedAt = clockMs()
            val summary = extractSummary(result)
            val emitted = maybeEmitProposal(record, watcher, result, summary)
            currentCoroutineContext().ensureActive()
            val snapshot = Plugin2WatcherSnapshot(
                pluginId = record.id,
                watcherId = watcher.id,
                title = watcher.title.ifBlank { watcher.id },
                lastRunAt = finishedAt,
                lastSuccessAt = finishedAt,
                lastSummary = summary.take(MAX_SUMMARY_CHARS),
                lastError = null,
                lastPayloadJson = result.toString().take(MAX_PAYLOAD_CHARS),
                emittedProposal = emitted,
            )
            if (!publishIfCurrent(snapshot, token)) {
                return Plugin2WatcherRunOutcome(record.id, watcher.id, true, skippedReason = "CLEARED")
            }
            Plugin2WatcherRunOutcome(record.id, watcher.id, true, summary = snapshot.lastSummary,
                proposalEmitted = emitted, durationMs = (finishedAt - startedAt).coerceAtLeast(0L))
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val code = Plugin2Events.failureCode(failure)
            if (failure is Plugin2InvocationDenied && code in INVALIDATED_INVOCATIONS) {
                // The candidate may have been queued before uninstall and started after clearSnapshots.
                return Plugin2WatcherRunOutcome(record.id, watcher.id, false, error = code)
            }
            recordFailure(record, watcher, previous, startedAt, code, token)
        }
    }

    private fun publishIfCurrent(snapshot: Plugin2WatcherSnapshot, token: Any): Boolean = synchronized(fileLock) {
        if (active[snapshot.key] !== token) return false
        snapshots[snapshot.key] = snapshot
        persistAndPublish(snapshot.pluginId)
        true
    }

    private fun recordFailure(
        record: Plugin2Record,
        watcher: Plugin2WatcherRef,
        previous: Plugin2WatcherSnapshot?,
        startedAt: Long,
        errorMessage: String,
        token: Any,
    ): Plugin2WatcherRunOutcome {
        val finishedAt = clockMs()
        val cleanErr = errorMessage.take(160)
        val snapshot = Plugin2WatcherSnapshot(
            pluginId = record.id,
            watcherId = watcher.id,
            title = watcher.title.ifBlank { watcher.id },
            lastRunAt = finishedAt,
            lastSuccessAt = previous?.lastSuccessAt ?: 0L,
            lastSummary = previous?.lastSummary.orEmpty(),
            lastError = cleanErr,
            lastPayloadJson = previous?.lastPayloadJson.orEmpty(),
            emittedProposal = false,
        )
        if (!publishIfCurrent(snapshot, token)) {
            return Plugin2WatcherRunOutcome(record.id, watcher.id, true, skippedReason = "CLEARED")
        }
        appendLog(record.id, "WARN", "watcher[${watcher.id}] failed: $cleanErr")
        return Plugin2WatcherRunOutcome(record.id, watcher.id, false, error = cleanErr, durationMs = (finishedAt - startedAt).coerceAtLeast(0L))
    }

    private fun maybeEmitProposal(
        record: Plugin2Record,
        watcher: Plugin2WatcherRef,
        result: JSONObject,
        defaultSummary: String,
    ): Boolean {
        if (!watcher.emitProposal) return false
        val emitter = proposalEmitter ?: defaultEmitter() ?: return false
        if (result.has("emitProposal") && !result.optBoolean("emitProposal", true)) return false
        val prop = result.optJSONObject("proposal")
        if (prop == null && result.has("changed") && !result.optBoolean("changed", true)) return false

        val title = prop?.optString("title")?.trim()?.takeIf(String::isNotEmpty)
            ?: result.optString("title").trim().takeIf(String::isNotEmpty)
            ?: watcher.title.ifBlank { record.manifest.name.resolve() }
        val summary = prop?.optString("summary")?.trim()?.takeIf(String::isNotEmpty) ?: defaultSummary
        if (summary.isBlank()) return false

        val urgency = (prop?.optString("urgency") ?: result.optString("urgency")).trim().lowercase()
            .takeIf { it in ALLOWED_URGENCIES } ?: "normal"
        val actionPayload = (prop?.optJSONObject("actionPayload") ?: result.optJSONObject("actionPayload")
            ?: JSONObject().put("pluginId", record.id).put("watcherId", watcher.id).apply {
                record.manifest.primaryEntryPage()?.let { put("page", it) }
            }).toString()
        val dedupKey = (prop?.optString("dedupKey") ?: result.optString("dedupKey")).trim()
            .ifBlank { "plugin2:${record.id}:${watcher.id}:${summary.hashCode().toUInt().toString(16)}" }

        return try {
            emitter.emit(record.id, watcher.id, title.take(80), summary.take(MAX_SUMMARY_CHARS),
                urgency, actionPayload.take(MAX_PAYLOAD_CHARS), dedupKey.take(128))
            true
        } catch (failure: Exception) {
            appendLog(record.id, "WARN", "Proposal emission failed: ${Plugin2Events.failureCode(failure)}")
            false
        }
    }

    private fun extractSummary(result: JSONObject): String =
        listOf("summary", "headline", "status", "text", "message")
            .firstNotNullOfOrNull { key -> result.optString(key).trim().takeIf(String::isNotEmpty) }
            ?: result.optJSONObject("proposal")?.optString("summary")?.trim().orEmpty()

    protected fun matchesEvent(watcher: Plugin2WatcherRef, event: String): Boolean {
        val target = watcher.event?.trim()?.lowercase()
        val incoming = event.trim().lowercase()
        if (target == null) return incoming == "schedule" || incoming == Plugin2HookEvents.SCHEDULE_FIRED
        return target == incoming || (target == "schedule" && incoming == Plugin2HookEvents.SCHEDULE_FIRED)
    }

    private fun loadSnapshotsFromDisk(): Unit = synchronized(fileLock) {
        if (!snapshotFile.isFile) return
        try {
            val arr = JSONObject(snapshotFile.readText(Charsets.UTF_8)).optJSONArray("snapshots") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pid = o.optString("pluginId").trim()
                val wid = o.optString("watcherId").trim()
                if (pid.isEmpty() || wid.isEmpty()) continue
                val s = Plugin2WatcherSnapshot(
                    pluginId = pid, watcherId = wid, title = o.optString("title", wid),
                    lastRunAt = o.optLong("lastRunAt", 0L), lastSuccessAt = o.optLong("lastSuccessAt", 0L),
                    lastSummary = o.optString("lastSummary", ""), lastError = o.optString("lastError").takeIf(String::isNotBlank),
                    lastPayloadJson = o.optString("lastPayloadJson", ""), emittedProposal = o.optBoolean("emittedProposal", false),
                )
                snapshots[s.key] = s
            }
        } catch (failure: Exception) {
            appendLog("*", "WARN", "Snapshot read failed: ${Plugin2Events.failureCode(failure)}")
        }
        _snapshotsFlow.value = snapshots.toMap()
    }

    private fun persistAndPublish(pluginId: String) {
        val current = snapshots.toMap()
        _snapshotsFlow.value = current
        try {
            snapshotFile.parentFile?.mkdirs()
            val arr = JSONArray()
            current.values.sortedByDescending { it.lastRunAt }.take(MAX_PERSISTED_SNAPSHOTS).forEach { s ->
                arr.put(JSONObject().put("pluginId", s.pluginId).put("watcherId", s.watcherId).put("title", s.title)
                    .put("lastRunAt", s.lastRunAt).put("lastSuccessAt", s.lastSuccessAt).put("lastSummary", s.lastSummary)
                    .put("lastError", s.lastError ?: "").put("lastPayloadJson", s.lastPayloadJson)
                    .put("emittedProposal", s.emittedProposal))
            }
            val tmp = File.createTempFile("watchers-", ".tmp", snapshotFile.parentFile)
            try {
                tmp.writeText(JSONObject().put("snapshots", arr).toString(), Charsets.UTF_8)
                try {
                    Files.move(tmp.toPath(), snapshotFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), snapshotFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally { tmp.delete() }
        } catch (failure: Exception) {
            appendLog(pluginId, "WARN", "Snapshot write failed: ${Plugin2Events.failureCode(failure)}")
        }
    }

    private companion object {
        private const val MIN_WATCHER_TIMEOUT_MS = 2_000L
        private const val MAX_WATCHER_TIMEOUT_MS = 60_000L
        private const val MAX_SUMMARY_CHARS = 240
        private const val MAX_PAYLOAD_CHARS = 8_192
        private const val MAX_PERSISTED_SNAPSHOTS = 128
        private val INVALIDATED_INVOCATIONS = setOf(
            "PLUGIN2_NOT_INSTALLED", "PLUGIN2_INSTALLATION_CHANGED", "PLUGIN2_DISABLED", "PLUGIN2_CIRCUIT_OPEN",
            "PLUGIN2_SAFE_MODE", "PLUGIN2_APPROVAL_REQUIRED", "PLUGIN2_SESSION_CHANGED",
        )
        private val ALLOWED_URGENCIES = setOf("low", "normal", "high", "critical")
    }
}
