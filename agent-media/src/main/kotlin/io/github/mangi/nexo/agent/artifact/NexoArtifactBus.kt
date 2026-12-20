package io.github.mangi.nexo.agent.artifact

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactFilter
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleIds
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactInspectionMethod
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactTransferRoute
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * 跨运行时对象句柄总线实现（位于 `agent/artifact/`，严格避免新增 `data -> agent` 依赖）。
 * 统一连接 Android 附件、Ubuntu `/workspace`、`terminal_daemon` 本地端口、内置浏览器标签页、
 * 插件页面与虚拟屏会话，优先给出结构化零拷贝路由与检查建议。
 */
class NexoArtifactBus(
    private val maxEntries: Int = MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val userWorkspaceProvider: () -> String = { WorkspaceLayout.workspacePath(null) },
    private val persistenceFileProvider: () -> File? = { null },
    private val persistDebounceMs: Long = DEFAULT_PERSIST_DEBOUNCE_MS,
) : ArtifactBus {

    private val lock = Any()
    private val persistWriteLock = Any()
    private val handles = object : LinkedHashMap<String, ArtifactHandle>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArtifactHandle>?): Boolean =
            size > maxEntries
    }
    private val revision = MutableStateFlow(0L)
    private var overridePersistenceFile: File? = null
    private var loadedPersistenceFile: File? = null
    private var dirty = false
    private var pendingPersistFuture: ScheduledFuture<*>? = null

    init {
        val pruned = synchronized(lock) { ensureLoadedLocked() }
        if (pruned) schedulePersist()
    }

    @Volatile private var workspaceFilesDir: File? = null

    /** Host supplies only its application files directory, independent of the terminal lifecycle. */
    fun attachStorage(filesDir: File) {
        workspaceFilesDir = filesDir
        attachPersistenceFile(File(filesDir, PERSISTENCE_FILE_NAME))
    }

    internal fun workspacePath(): String = workspaceFilesDir?.let(WorkspaceLayout::workspacePath)
        ?: userWorkspaceProvider()

    /** Attaches or switches the JSON persistence backing file (reloading valid handles and pruning missing files). */
    fun attachPersistenceFile(file: File) {
        val canonical = runCatching { file.canonicalFile }.getOrDefault(file)
        val needsPersist = synchronized(persistWriteLock) {
            synchronized(lock) {
                if (loadedPersistenceFile == canonical) return
                if (loadedPersistenceFile != null) {
                    // Save pending edits to their original file before switching stores.
                    pendingPersistFuture?.cancel(false)
                    pendingPersistFuture = null
                    if (dirty) persistSnapshotNow(requireSuccess = true)
                    handles.clear()
                }
                overridePersistenceFile = canonical
                loadedPersistenceFile = canonical
                // A registration during host startup may have had no backing file to schedule against.
                loadFromFileLocked(canonical) || dirty
            }
        }
        revision.update { it + 1L }
        if (needsPersist) schedulePersist()
    }

    /** Flushes any pending debounced write synchronously and atomically to disk. */
    fun flushPersistence() {
        synchronized(lock) {
            pendingPersistFuture?.cancel(false)
            pendingPersistFuture = null
        }
        persistSnapshotNow()
    }

    override fun register(handle: ArtifactHandle): ArtifactHandle {
        val stamped = if (handle.createdAtMs == 0L) handle.copy(createdAtMs = clock()) else handle
        synchronized(lock) {
            ensureLoadedLocked()
            handles[stamped.id] = stamped
            dirty = true
        }
        revision.update { it + 1L }
        schedulePersist()
        return stamped
    }

    override fun get(handleId: String): ArtifactHandle? {
        val (found, pruned) = synchronized(lock) {
            val wasPruned = ensureLoadedLocked()
            handles[handleId.trim()] to wasPruned
        }
        if (pruned) schedulePersist()
        return found
    }

    override fun list(filter: ArtifactFilter): List<ArtifactHandle> {
        val (result, pruned) = synchronized(lock) {
            val wasPruned = ensureLoadedLocked()
            val items = handles.values
                .asSequence()
                .filter(filter::matches)
                .sortedByDescending { it.createdAtMs }
                .take(filter.limit)
                .toList()
            items to wasPruned
        }
        if (pruned) schedulePersist()
        return result
    }

    override fun remove(handleId: String): Boolean {
        val (removed, pruned) = synchronized(lock) {
            val wasPruned = ensureLoadedLocked()
            val removed = handles.remove(handleId.trim()) != null
            if (removed) dirty = true
            removed to wasPruned
        }
        if (removed) {
            revision.update { it + 1L }
            schedulePersist()
        } else if (pruned) {
            schedulePersist()
        }
        return removed
    }

    fun clear() {
        val hadEntries = synchronized(lock) {
            ensureLoadedLocked()
            val nonEmpty = handles.isNotEmpty()
            if (nonEmpty) dirty = true
            handles.clear()
            nonEmpty
        }
        if (hadEntries) {
            revision.update { it + 1L }
            schedulePersist()
        }
    }

    override fun observeChanges(): Flow<Long> = revision.asStateFlow()

    override fun resolveForTarget(
        handleId: String,
        targetKind: ArtifactHandleKind,
    ): ArtifactTransferRoute? {
        val handle = get(handleId) ?: return null
        return when (handle.kind to targetKind) {
            ArtifactHandleKind.ANDROID_ATTACHMENT to ArtifactHandleKind.WORKSPACE_FILE -> {
                val guest = handle.guestPath ?: mapHostToInputsGuestPath(handle.hostPath)
                if (guest != null) {
                    ArtifactTransferRoute(
                        sourceHandleId = handle.id,
                        targetKind = targetKind,
                        targetUriOrPath = guest,
                        zeroCopy = true,
                        actionHint = "read_file(environment=linux, android_input=true, path=${handle.hostPath ?: handle.uriOrPath})",
                    )
                } else {
                    ArtifactTransferRoute(
                        sourceHandleId = handle.id,
                        targetKind = targetKind,
                        targetUriOrPath = handle.hostPath ?: handle.uriOrPath,
                        zeroCopy = false,
                        actionHint = "copy_attachment_to_workspace",
                    )
                }
            }

            ArtifactHandleKind.ANDROID_ATTACHMENT to ArtifactHandleKind.BROWSER_TAB -> {
                val path = handle.hostPath ?: handle.uriOrPath
                ArtifactTransferRoute(
                    sourceHandleId = handle.id,
                    targetKind = targetKind,
                    targetUriOrPath = path,
                    zeroCopy = handle.hostPath != null,
                    actionHint = "browser_use(action=preview_file, path=$path)",
                )
            }

            ArtifactHandleKind.WORKSPACE_FILE to ArtifactHandleKind.WORKSPACE_FILE -> ArtifactTransferRoute(
                sourceHandleId = handle.id,
                targetKind = targetKind,
                targetUriOrPath = handle.guestPath ?: handle.uriOrPath,
                zeroCopy = true,
                actionHint = "read_file(environment=linux, path=${handle.guestPath ?: handle.uriOrPath})",
            )

            ArtifactHandleKind.WORKSPACE_FILE to ArtifactHandleKind.BROWSER_TAB -> {
                val path = handle.hostPath ?: handle.guestPath ?: handle.uriOrPath
                ArtifactTransferRoute(
                    sourceHandleId = handle.id,
                    targetKind = targetKind,
                    targetUriOrPath = path,
                    zeroCopy = handle.hostPath != null,
                    actionHint = "browser_use(action=preview_file, path=$path)",
                )
            }

            ArtifactHandleKind.WORKSPACE_FILE to ArtifactHandleKind.ANDROID_ATTACHMENT -> ArtifactTransferRoute(
                sourceHandleId = handle.id,
                targetKind = targetKind,
                targetUriOrPath = handle.hostPath ?: handle.uriOrPath,
                zeroCopy = handle.hostPath != null,
                actionHint = "deliver_file(path=${handle.guestPath ?: handle.uriOrPath})",
            )

            ArtifactHandleKind.LOCAL_PORT to ArtifactHandleKind.BROWSER_TAB -> {
                val url = normalizeLoopbackUrl(handle.uriOrPath)
                ArtifactTransferRoute(
                    sourceHandleId = handle.id,
                    targetKind = targetKind,
                    targetUriOrPath = url,
                    zeroCopy = true,
                    actionHint = "browser_use(action=navigate, url=$url)",
                )
            }

            ArtifactHandleKind.LOCAL_PORT to ArtifactHandleKind.WORKSPACE_FILE -> {
                val url = normalizeLoopbackUrl(handle.uriOrPath)
                ArtifactTransferRoute(
                    sourceHandleId = handle.id,
                    targetKind = targetKind,
                    targetUriOrPath = url,
                    zeroCopy = true,
                    actionHint = "curl -fsS $url",
                )
            }

            ArtifactHandleKind.BROWSER_TAB to ArtifactHandleKind.WORKSPACE_FILE -> {
                val downloadPath = handle.guestPath ?: handle.hostPath ?: handle.metadata["downloadGuestPath"]
                if (!downloadPath.isNullOrBlank()) {
                    ArtifactTransferRoute(
                        sourceHandleId = handle.id,
                        targetKind = targetKind,
                        targetUriOrPath = downloadPath,
                        zeroCopy = true,
                        actionHint = "read_file(environment=linux, path=$downloadPath)",
                    )
                } else {
                    ArtifactTransferRoute(
                        sourceHandleId = handle.id,
                        targetKind = targetKind,
                        targetUriOrPath = handle.uriOrPath,
                        zeroCopy = false,
                        actionHint = "browser_use(action=inspect, tab_id=${handle.metadata["tabId"].orEmpty()})",
                    )
                }
            }

            ArtifactHandleKind.BROWSER_TAB to ArtifactHandleKind.BROWSER_TAB -> ArtifactTransferRoute(
                sourceHandleId = handle.id,
                targetKind = targetKind,
                targetUriOrPath = handle.uriOrPath,
                zeroCopy = true,
                actionHint = "browser_use(action=inspect, tab_id=${handle.metadata["tabId"].orEmpty()})",
            )

            ArtifactHandleKind.PLUGIN_PAGE to ArtifactHandleKind.PLUGIN_PAGE,
            ArtifactHandleKind.PLUGIN_PAGE to ArtifactHandleKind.BROWSER_TAB -> ArtifactTransferRoute(
                sourceHandleId = handle.id,
                targetKind = targetKind,
                targetUriOrPath = handle.uriOrPath,
                zeroCopy = targetKind == ArtifactHandleKind.PLUGIN_PAGE,
                actionHint = "plugin(action=inspect, plugin_id=${handle.metadata["pluginId"].orEmpty()})",
            )

            ArtifactHandleKind.VIRTUAL_DISPLAY to ArtifactHandleKind.VIRTUAL_DISPLAY -> ArtifactTransferRoute(
                sourceHandleId = handle.id,
                targetKind = targetKind,
                targetUriOrPath = handle.uriOrPath,
                zeroCopy = true,
                actionHint = "observe_screen",
            )

            ArtifactHandleKind.MEDIA_REF to ArtifactHandleKind.WORKSPACE_FILE,
            ArtifactHandleKind.MEDIA_REF to ArtifactHandleKind.BROWSER_TAB -> {
                val target = handle.guestPath ?: handle.hostPath ?: handle.uriOrPath
                ArtifactTransferRoute(
                    sourceHandleId = handle.id,
                    targetKind = targetKind,
                    targetUriOrPath = target,
                    zeroCopy = handle.hostPath != null || handle.guestPath != null,
                    actionHint = if (targetKind == ArtifactHandleKind.BROWSER_TAB) {
                        "browser_use(action=preview_file, path=$target)"
                    } else {
                        "read_image(path=$target)"
                    },
                )
            }

            else -> {
                if (handle.kind == targetKind) {
                    ArtifactTransferRoute(
                        sourceHandleId = handle.id,
                        targetKind = targetKind,
                        targetUriOrPath = handle.uriOrPath,
                        zeroCopy = true,
                        actionHint = handle.preferredInspection.wireValue,
                    )
                } else {
                    null
                }
            }
        }
    }

    private fun mapHostToInputsGuestPath(hostPath: String?): String? {
        if (hostPath.isNullOrBlank()) return null
        val workspaceRoot = runCatching { workspacePath() }.getOrNull() ?: return null
        return ArtifactBusEndpointBridges.mapHostToInputsGuestPath(hostPath, workspaceRoot)
    }

    private fun activePersistenceFileLocked(): File? =
        overridePersistenceFile ?: persistenceFileProvider()

    private fun ensureLoadedLocked(): Boolean {
        val target = activePersistenceFileLocked() ?: return false
        val canonical = runCatching { target.canonicalFile }.getOrDefault(target)
        if (loadedPersistenceFile == canonical) return false
        if (loadedPersistenceFile != null) handles.clear()
        loadedPersistenceFile = canonical
        return loadFromFileLocked(canonical)
    }

    private fun loadFromFileLocked(file: File): Boolean {
        if (!file.isFile) return false
        var pruned = false
        runCatching {
            val text = file.readText(Charsets.UTF_8).trim()
            if (text.isEmpty()) return false
            val array = if (text.startsWith("[")) {
                JSONArray(text)
            } else {
                JSONObject(text).optJSONArray("handles") ?: JSONArray()
            }
            for (index in 0 until array.length()) {
                val obj = array.optJSONObject(index) ?: run { pruned = true; continue }
                val handle = fromJson(obj) ?: run { pruned = true; continue }
                val hostPath = handle.hostPath?.trim().orEmpty()
                if (hostPath.isNotEmpty() && !File(hostPath).exists()) {
                    pruned = true
                    continue
                }
                if (handle.id !in handles) {
                    handles[handle.id] = handle
                }
            }
        }
        return pruned
    }

    private fun schedulePersist() {
        val hasTarget = synchronized(lock) { activePersistenceFileLocked() != null }
        if (!hasTarget) return
        if (persistDebounceMs <= 0L) {
            persistSnapshotNow()
            return
        }
        synchronized(lock) {
            pendingPersistFuture?.cancel(false)
            pendingPersistFuture = PERSIST_EXECUTOR.schedule(
                { persistSnapshotNow() },
                persistDebounceMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun persistSnapshotNow(requireSuccess: Boolean = false) {
        // Take the snapshot in write order. A delayed worker must never overwrite a newer flush.
        synchronized(persistWriteLock) {
            val (target, entries) = synchronized(lock) {
                val file = loadedPersistenceFile ?: return
                dirty = false
                file to handles.values.toList()
            }
            val payload = JSONObject()
                .put("version", 1)
                .put("updated_at_ms", clock())
                .put("handles", listToJson(entries))
                .toString()
            runCatching {
                val parent = target.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val tmp = File(parent ?: target.absoluteFile.parentFile, ".${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
                try {
                    tmp.writeText(payload, Charsets.UTF_8)
                    try {
                        Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }.onFailure { failure ->
                synchronized(lock) { dirty = true }
                if (requireSuccess || failure is Error) throw failure
                io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                    "Artifact bus persistence failed: type=${failure.javaClass.simpleName}",
                )
            }
        }
    }

    companion object {
        const val MAX_ENTRIES: Int = 512
        const val PERSISTENCE_FILE_NAME: String = "nexo-artifact-bus.json"
        const val DEFAULT_PERSIST_DEBOUNCE_MS: Long = 250L

        private val PERSIST_EXECUTOR = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "nexo-artifact-bus-persist").apply { isDaemon = true }
        }

        val shared: NexoArtifactBus by lazy { NexoArtifactBus() }

        fun fromJson(json: JSONObject): ArtifactHandle? = runCatching {
            val id = json.optString("id").trim()
            val kind = ArtifactHandleKind.fromWireValue(json.optString("kind")) ?: return null
            val label = json.optString("label").trim()
            val uriOrPath = json.optString("uri_or_path").trim()
            if (id.isEmpty() || label.isEmpty() || uriOrPath.isEmpty()) return null
            fun optNullableString(key: String): String? =
                if (!json.has(key) || json.isNull(key)) null else json.optString(key).takeIf(String::isNotBlank)
            val sizeBytes = if (!json.has("size_bytes") || json.isNull("size_bytes")) null else json.optLong("size_bytes").takeIf { it >= 0L }
            val inspection = ArtifactInspectionMethod.fromWireValue(optNullableString("preferred_inspection"))
                ?: kind.defaultInspection
            val metadataObj = json.optJSONObject("metadata")
            val metadata = buildMap {
                if (metadataObj != null) {
                    val keys = metadataObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (!metadataObj.isNull(key)) {
                            put(key, metadataObj.optString(key))
                        }
                    }
                }
            }
            ArtifactHandle(
                id = id,
                kind = kind,
                label = label,
                runId = optNullableString("run_id"),
                subjectType = optNullableString("subject_type"),
                subjectId = optNullableString("subject_id"),
                uriOrPath = uriOrPath,
                hostPath = optNullableString("host_path"),
                guestPath = optNullableString("guest_path"),
                mimeType = optNullableString("mime_type"),
                sizeBytes = sizeBytes,
                preferredInspection = inspection,
                metadata = metadata,
                createdAtMs = json.optLong("created_at_ms", 0L).coerceAtLeast(0L),
            )
        }.getOrNull()

        fun normalizeLoopbackUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return trimmed
                    .replace("://0.0.0.0:", "://127.0.0.1:", ignoreCase = true)
                    .replace("://[::]:", "://127.0.0.1:", ignoreCase = true)
            }
            return "http://${trimmed.removePrefix("0.0.0.0").let { if (it.startsWith(":")) "127.0.0.1$it" else trimmed }}"
        }

        fun toJson(handle: ArtifactHandle): JSONObject = JSONObject()
            .put("id", handle.id)
            .put("kind", handle.kind.wireValue)
            .put("label", handle.label)
            .put("run_id", handle.runId ?: JSONObject.NULL)
            .put("subject_type", handle.subjectType ?: JSONObject.NULL)
            .put("subject_id", handle.subjectId ?: JSONObject.NULL)
            .put("uri_or_path", handle.uriOrPath)
            .put("host_path", handle.hostPath ?: JSONObject.NULL)
            .put("guest_path", handle.guestPath ?: JSONObject.NULL)
            .put("mime_type", handle.mimeType ?: JSONObject.NULL)
            .put("size_bytes", handle.sizeBytes ?: JSONObject.NULL)
            .put("preferred_inspection", handle.preferredInspection.wireValue)
            .put("metadata", JSONObject(handle.metadata))
            .put("created_at_ms", handle.createdAtMs)

        fun listToJson(handles: List<ArtifactHandle>): JSONArray = JSONArray().apply {
            handles.forEach { put(toJson(it)) }
        }

        fun routeToJson(route: ArtifactTransferRoute): JSONObject = JSONObject()
            .put("source_handle_id", route.sourceHandleId)
            .put("target_kind", route.targetKind.wireValue)
            .put("target_uri_or_path", route.targetUriOrPath)
            .put("zero_copy", route.zeroCopy)
            .put("action_hint", route.actionHint)

        fun buildHandleId(kind: ArtifactHandleKind, rawId: String): String =
            ArtifactHandleIds.format(kind, rawId)
    }
}
