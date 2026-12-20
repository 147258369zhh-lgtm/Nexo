package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Executes enabled Plugin 2.0 `watchers` with host eligibility gating, per-watcher cooldown
 * (>= 15 min), hard timeout cap, atomic JSON snapshot persistence, and [Plugin2ProactiveProposalEmitter].
 */
class Plugin2WatcherEngine(
    private val invocationScope: () -> RunExecutionScope,
    private val store: Plugin2Store,
    snapshotFile: File = File(store.rootDir, SNAPSHOT_FILE_NAME),
    handlerInvoker: suspend (record: Plugin2Record, handler: String, args: JSONObject) -> JSONObject,
    appendLog: (pluginId: String, level: String, message: String) -> Unit = { _, _, _ -> },
    private val eligibilityCheck: (manual: Boolean) -> String?,
    defaultEmitter: () -> Plugin2ProactiveProposalEmitter? = { null },
    watcherTimeoutMs: Long = DEFAULT_WATCHER_TIMEOUT_MS,
    clockMs: () -> Long = System::currentTimeMillis,
) : Plugin2WatcherRuntime(snapshotFile, handlerInvoker, appendLog, watcherTimeoutMs, clockMs, defaultEmitter) {
    suspend fun runDueWatchers(
        eventFilter: String? = null,
        force: Boolean = false,
        pluginIdFilter: String? = null,
    ): List<Plugin2WatcherRunOutcome> = withContext(Dispatchers.IO + invocationScope()) {
        if (store.isSafeMode() || RunExecutionScope.current()?.isOnDeviceOnly == true) return@withContext emptyList()
        eligibilityCheck(force)?.let { reason ->
            return@withContext listOf(Plugin2WatcherRunOutcome(pluginIdFilter ?: "*", "*", true, skippedReason = reason))
        }
        val candidates = if (!pluginIdFilter.isNullOrBlank()) {
            listOfNotNull(store.findRecord(pluginIdFilter)?.takeIf { it.isOperational(false) })
        } else {
            store.listOperational()
        }
        buildList {
            for (record in candidates) {
                if (record.manifest.runtime == null || record.manifest.watchers.isEmpty()) continue
                record.manifest.watchers
                    .filter { eventFilter == null || matchesEvent(it, eventFilter) }
                    .forEach { watcher ->
                        add(executeWatcher(record, watcher, eventFilter ?: watcher.event ?: "schedule", JSONObject(), force))
                    }
            }
        }
    }

    suspend fun runWatcher(
        pluginId: String,
        watcherId: String,
        triggerEvent: String = "manual",
        force: Boolean = true,
    ): Plugin2WatcherRunOutcome = withContext(Dispatchers.IO + invocationScope()) {
        if (store.isSafeMode()) return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, false, error = "PLUGIN2_SAFE_MODE")
        val record = store.findRecord(pluginId)?.takeIf { it.isOperational(false) }
            ?: return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, false, error = "PLUGIN2_NOT_OPERATIONAL")
        val watcher = record.manifest.watchers.firstOrNull { it.id == watcherId }
            ?: return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, false, error = "WATCHER_NOT_FOUND")
        eligibilityCheck(force)?.let { reason ->
            return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, true, skippedReason = reason)
        }
        executeWatcher(record, watcher, triggerEvent, JSONObject(), force)
    }

    suspend fun dispatchEventWatchers(
        event: String,
        payload: JSONObject = JSONObject(),
        recipientPluginId: String? = null,
    ): List<Plugin2WatcherRunOutcome> = withContext(Dispatchers.IO + invocationScope()) {
        if (store.isSafeMode() || RunExecutionScope.current()?.isOnDeviceOnly == true) return@withContext emptyList()
        if (eligibilityCheck(false) != null) return@withContext emptyList()
        val candidates = if (!recipientPluginId.isNullOrBlank()) {
            listOfNotNull(store.findRecord(recipientPluginId)?.takeIf { it.isOperational(false) })
        } else {
            store.listOperational()
        }
        buildList {
            for (record in candidates) {
                if (record.manifest.runtime == null || record.manifest.watchers.isEmpty()) continue
                record.manifest.watchers.filter { matchesEvent(it, event) }.forEach { watcher ->
                    add(executeWatcher(record, watcher, event, payload, force = false))
                }
            }
        }
    }

    companion object {
        private const val SNAPSHOT_FILE_NAME = "watcher_snapshots.json"
        private const val DEFAULT_WATCHER_TIMEOUT_MS = 20_000L
    }
}
