package io.github.mangi.nexo.data.repository

import android.content.Context
import android.os.Build
import android.os.FileObserver
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import java.io.File
import android.util.JsonWriter
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.StandardCopyOption
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update

/**
 * Small, append-safe index for files produced by a run.  The file itself remains the source of
 * truth; this index only lets the UI find a verified artifact after the run has gone away.
 */
data class WorkspaceArtifact(
    val id: String,
    val runId: String,
    val path: String,
    val label: String,
    val kind: String = "file",
    val status: String = STATUS_VERIFIED,
    val createdAt: Long,
    val verifiedAt: Long? = null,
    val projectId: String? = null,
    val subjectType: String? = null,
    val subjectId: String? = null,
    val location: String = "workspace",
    val mediaType: String? = null,
    val sizeBytes: Long? = null,
) {
    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_VERIFIED = "verified"
        const val STATUS_FAILED = "failed"
    }
}

class WorkspaceArtifactStore(context: Context) {
    private val filesDir = context.applicationContext.filesDir
    private val file = File(filesDir, "workspace-artifacts.json")

    fun list(limit: Int = 40): List<WorkspaceArtifact> =
        snapshot().ordered.take(limit.coerceIn(1, MAX_RECORDS))

    fun find(id: String): WorkspaceArtifact? = snapshot().byId[id]

    fun forSubject(type: String, id: String): List<WorkspaceArtifact> =
        snapshot().bySubject[type to id].orEmpty().take(MAX_RECORDS)

    fun forProject(id: String): List<WorkspaceArtifact> = snapshot().byProject[id].orEmpty().take(MAX_RECORDS)

    fun forTaskRun(taskRunId: String, underlyingRunIds: Set<String>): List<WorkspaceArtifact> {
        require(taskRunId.isNotBlank())
        val runs = snapshot().byRun
        val prefix = "$taskRunId:"
        val related = runs.tailMap(prefix).keys.asSequence().takeWhile { it.startsWith(prefix) }
        return (related + underlyingRunIds.asSequence()).distinct()
            .flatMap { runs[it].orEmpty() }.sortedWith(displayOrder).take(MAX_RECORDS).toList()
    }

    private fun snapshot(): ArtifactSnapshot = synchronized(lock) { read() }

    fun changes(): StateFlow<Long> = changeSignal

    fun notifyExternalRefresh() {
        synchronized(lock) { cached = null }
        changeSignal.update { it + 1L }
    }

    /** Watches both in-process mutations and cross-process atomic replacements of the artifact index. */
    fun observeChanges(): Flow<Long> {
        val targetName = file.name
        val parentDir = filesDir
        val diskWatcher = callbackFlow {
            trySend(changeSignal.value)
            val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE or FileObserver.DELETE
            val observer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    object : FileObserver(parentDir, mask) {
                        override fun onEvent(event: Int, path: String?) {
                            if (path == null || path == targetName) {
                                synchronized(lock) { cached = null }
                                trySend(System.nanoTime())
                            }
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    object : FileObserver(parentDir.absolutePath, mask) {
                        override fun onEvent(event: Int, path: String?) {
                            if (path == null || path == targetName) {
                                synchronized(lock) { cached = null }
                                trySend(System.nanoTime())
                            }
                        }
                    }
                }
            }.getOrNull()
            runCatching { observer?.startWatching() }
            awaitClose { runCatching { observer?.stopWatching() } }
        }
        return merge(changeSignal, diskWatcher)
    }

    fun record(
        runId: String,
        path: String,
        label: String = path.substringAfterLast('/').ifBlank { path },
        kind: String = "file",
        status: String = WorkspaceArtifact.STATUS_PENDING,
        now: Long = System.currentTimeMillis(),
        projectId: String? = null,
        id: String = "artifact_${UUID.randomUUID()}",
        subjectType: String? = null,
        subjectId: String? = null,
        location: String = "workspace",
        mediaType: String? = null,
        sizeBytes: Long? = null,
        verifiedAt: Long? = now.takeIf { status == WorkspaceArtifact.STATUS_VERIFIED },
    ): WorkspaceArtifact = mutate {
        val normalized = normalizePath(path, location)
        require(id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}"))) { "ARTIFACT_ID_INVALID" }
        require((subjectType == null) == (subjectId == null)) { "ARTIFACT_SUBJECT_INVALID" }
        require(subjectType == null || subjectType in setOf("conversation", "meeting", "task")) { "ARTIFACT_SUBJECT_INVALID" }
        require(sizeBytes == null || sizeBytes >= 0)
        require(runId.isNotBlank() && runId.length <= 256) { "ARTIFACT_RUN_INVALID" }
        require(kind.isNotBlank() && kind.length <= 64) { "ARTIFACT_KIND_INVALID" }
        require(status in setOf(
            WorkspaceArtifact.STATUS_PENDING,
            WorkspaceArtifact.STATUS_VERIFIED,
            WorkspaceArtifact.STATUS_FAILED,
        )) { "ARTIFACT_STATUS_INVALID" }
        val artifact = withActualWorkspaceSize(WorkspaceArtifact(
            id = id,
            runId = runId,
            path = normalized,
            label = label.trim().take(255).ifBlank { normalized.substringAfterLast('/') },
            kind = kind.trim(),
            status = status,
            createdAt = now,
            verifiedAt = verifiedAt,
            projectId = projectId?.trim()?.takeIf { it.isNotEmpty() },
            subjectType = subjectType, subjectId = subjectId, location = location, mediaType = mediaType, sizeBytes = sizeBytes,
        ))
        val snapshot = read()
        val history = snapshot.rows
        val existing = snapshot.byId[id]
        require(existing == null || existing.runId == runId && existing.path == normalized && existing.location == location &&
            existing.subjectType == subjectType && existing.subjectId == subjectId && existing.projectId == artifact.projectId) {
            "ARTIFACT_ID_CONFLICT"
        }
        WorkspaceArtifactCapacityPolicy.requireAdmission(
            existing = history,
            incoming = artifact,
            usableBytes = filesDir.usableSpace,
        )
        write(history.filterNot { it.id == id } + artifact)
        artifact
    }

    fun updateStatus(id: String, status: String, now: Long = System.currentTimeMillis()): Boolean = mutate {
        require(status in setOf(
            WorkspaceArtifact.STATUS_PENDING,
            WorkspaceArtifact.STATUS_VERIFIED,
            WorkspaceArtifact.STATUS_FAILED,
        )) { "ARTIFACT_STATUS_INVALID" }
        var changed = false
        val history = read().rows
        val updated = history.map { item ->
            if (item.id != id) item else {
                changed = true
                withActualWorkspaceSize(item.copy(
                    status = status,
                    verifiedAt = now.takeIf { status == WorkspaceArtifact.STATUS_VERIFIED },
                ))
            }
        }
        if (changed) {
            updated.firstOrNull { it.id == id }?.let { candidate ->
                WorkspaceArtifactCapacityPolicy.requireAdmission(history, candidate, filesDir.usableSpace)
            }
            write(updated)
        }
        changed
    }

    fun remove(id: String): Boolean = mutate {
        val history = read().rows
        val next = history.filterNot { it.id == id }
        if (next.size == history.size) return@mutate false
        write(next)
        true
    }

    // Shared by instances in this process. Check path and file identity on every read so an
    // atomic replacement by another process or a restore never reuses the previous rows.
    private fun read(): ArtifactSnapshot = try {
        val path = file.toPath()
        val before = stamp(path)
        cached?.takeIf { before != null && it.path == path && it.stamp == before }?.snapshot
            ?: ArtifactSnapshot(readRows()).also { result ->
                if (before != null && before.size <= MAX_CACHED_BYTES && stamp(path) == before) {
                    cached = CachedSnapshot(path, before, result)
                }
            }
    } catch (error: Exception) {
        throw IllegalStateException("ARTIFACT_INDEX_INVALID", error)
    }

    private fun stamp(path: Path): FileStamp? = try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        attributes.fileKey()?.takeIf { attributes.isRegularFile }?.let {
            FileStamp(it, attributes.size(), attributes.lastModifiedTime())
        }
    } catch (_: NoSuchFileException) {
        null
    }

    private fun <T> mutate(change: () -> T): T = synchronized(lock) {
        Files.createDirectories(filesDir.toPath())
        // The lock file is not the data file: replacing the data file must not replace the lock.
        FileChannel.open(File(filesDir, "${file.name}.lock").toPath(), StandardOpenOption.CREATE,
            StandardOpenOption.WRITE).use { channel ->
            channel.lock().use { change() }
        }
    }

    private fun readRows(): List<WorkspaceArtifact> {
        if (Files.notExists(file.toPath())) return emptyList()
        val array = JSONArray(file.readText(Charsets.UTF_8))
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val path = item.optString("path").takeIf(String::isNotBlank) ?: continue
                val runId = item.optString("runId").takeIf(String::isNotBlank) ?: continue
                add(WorkspaceArtifact(
                    id = item.optString("id").ifBlank { "artifact_${index}" },
                    runId = runId,
                    path = normalizePath(path, item.optString("location", "workspace")),
                    label = item.optString("label").ifBlank { path.substringAfterLast('/') },
                    kind = item.optString("kind").ifBlank { "file" },
                    status = item.optString("status").ifBlank { WorkspaceArtifact.STATUS_PENDING },
                    createdAt = item.optLong("createdAt"),
                    verifiedAt = item.optLong("verifiedAt").takeIf { it > 0 },
                    projectId = item.optString("projectId").takeIf { it.isNotBlank() },
                    subjectType = item.optString("subjectType").takeIf(String::isNotBlank),
                    subjectId = item.optString("subjectId").takeIf(String::isNotBlank),
                    location = item.optString("location", "workspace"),
                    mediaType = item.optString("mediaType").takeIf(String::isNotBlank),
                    sizeBytes = if (item.isNull("sizeBytes")) null else item.getLong("sizeBytes"),
                ))
            }
        }
    }

    private fun write(items: List<WorkspaceArtifact>) {
        val parent = file.parentFile ?: return
        if (!parent.exists() && !parent.mkdirs()) error("ARTIFACT_INDEX_UNAVAILABLE")
        val temporary = File(parent, "${file.name}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                val json = JsonWriter(output.bufferedWriter(Charsets.UTF_8))
                json.beginArray()
                items.forEach { item ->
                    json.beginObject()
                        .name("id").value(item.id).name("runId").value(item.runId)
                        .name("path").value(item.path).name("label").value(item.label)
                        .name("kind").value(item.kind).name("status").value(item.status)
                        .name("createdAt").value(item.createdAt)
                    item.verifiedAt?.let { json.name("verifiedAt").value(it) }
                    item.projectId?.let { json.name("projectId").value(it) }
                    item.subjectType?.let { json.name("subjectType").value(it) }
                    item.subjectId?.let { json.name("subjectId").value(it) }
                    json.name("location").value(item.location)
                    item.mediaType?.let { json.name("mediaType").value(it) }
                    item.sizeBytes?.let { json.name("sizeBytes").value(it) }
                    json.endObject()
                }
                json.endArray()
                json.flush()
                output.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Exception) {
            throw IllegalStateException("ARTIFACT_INDEX_WRITE_FAILED", error)
        } finally {
            // Only our lock holder owns the temporary file; failed writes never replace the index.
            if (temporary.exists()) temporary.delete()
        }
        cached = null
        changeSignal.update { it + 1L }
    }

    private fun normalizePath(path: String, location: String = "workspace"): String {
        require(location in setOf("workspace", "device", "content")) { "ARTIFACT_LOCATION_INVALID" }
        if (location == "content") return path.trim().also {
            require(it.startsWith("content://") && it.length <= 4096 && '\u0000' !in it) { "ARTIFACT_URI_INVALID" }
        }
        val portable = path.replace('\\', '/').trim()
        // Android uses absolute POSIX paths. JVM hosts may use drive-qualified local paths.
        if (location == "device") {
            val nativeDrive = File.separatorChar == '\\' && portable.getOrNull(1) == ':' && File(portable).isAbsolute
            require(portable.startsWith('/') || nativeDrive) { "ARTIFACT_DEVICE_PATH_INVALID" }
        }
        val normalized = if (location == "workspace") portable.trim('/') else portable.trimEnd('/')
        require(normalized.isNotEmpty() && normalized.length <= 1_024) { "ARTIFACT_PATH_INVALID" }
        require(normalized.trimStart('/').split('/').none { it.isEmpty() || it == "." || it == ".." || '\u0000' in it }) {
            "ARTIFACT_PATH_INVALID"
        }
        return normalized
    }

    private fun withActualWorkspaceSize(artifact: WorkspaceArtifact): WorkspaceArtifact {
        if (artifact.location != "workspace") return artifact
        val root = TerminalPrivateStorage.workspace(filesDir).canonicalFile
        val target = runCatching { File(root, artifact.path).canonicalFile }.getOrNull() ?: return artifact
        if (!target.toPath().startsWith(root.toPath())) return artifact
        if (!target.isFile || Files.isSymbolicLink(target.toPath())) return artifact
        return artifact.copy(sizeBytes = target.length())
    }

    private data class FileStamp(val key: Any, val size: Long, val lastModified: FileTime)
    private data class CachedSnapshot(val path: Path, val stamp: FileStamp, val snapshot: ArtifactSnapshot)

    private class ArtifactSnapshot(val rows: List<WorkspaceArtifact>) {
        val ordered by lazy { rows.sortedWith(displayOrder) }
        val byId by lazy { buildMap { rows.forEach { putIfAbsent(it.id, it) } } }
        val bySubject by lazy { ordered.filter { it.subjectId != null }.groupBy { it.subjectType to it.subjectId } }
        val byProject by lazy { ordered.filter { it.projectId != null }.groupBy { it.projectId } }
        val byRun by lazy { rows.groupBy { it.runId }.toSortedMap() }
    }

    private companion object {
        const val MAX_RECORDS = 10_000
        const val MAX_CACHED_BYTES = 8L * 1024 * 1024
        var cached: CachedSnapshot? = null
        val displayOrder = compareByDescending<WorkspaceArtifact> { it.createdAt }.thenBy { it.id }
        val lock = Any()
        val changeSignal = MutableStateFlow(0L)
    }
}

/** Admission for files explicitly registered in the durable artifact ledger. */
object WorkspaceArtifactCapacityPolicy {
    const val MAX_MANAGED_BYTES = 512L * 1024L * 1024L
    const val MIN_FREE_BYTES = 64L * 1024L * 1024L

    fun requireAdmission(
        existing: List<WorkspaceArtifact>,
        incoming: WorkspaceArtifact,
        usableBytes: Long,
    ) {
        if (incoming.status != WorkspaceArtifact.STATUS_VERIFIED || incoming.location != "workspace") return
        var managedBytes = incoming.sizeBytes ?: 0L
        require(managedBytes <= MAX_MANAGED_BYTES) { "ARTIFACT_STORAGE_QUOTA_EXCEEDED" }
        existing.asSequence()
            .filter { it.id != incoming.id }
            .filter { it.status == WorkspaceArtifact.STATUS_VERIFIED && it.location == "workspace" }
            .forEach { item ->
                val itemBytes = item.sizeBytes ?: 0L
                require(itemBytes <= MAX_MANAGED_BYTES - managedBytes) {
                    "ARTIFACT_STORAGE_QUOTA_EXCEEDED"
                }
                managedBytes += itemBytes
            }
        require(managedBytes <= MAX_MANAGED_BYTES) {
            "ARTIFACT_STORAGE_QUOTA_EXCEEDED"
        }
        require(usableBytes >= MIN_FREE_BYTES) { "ARTIFACT_STORAGE_LOW_SPACE" }
    }
}
