package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.fork.projects.ProjectDocument
import io.github.mangi.nexo.fork.projects.SafDocumentTree
import io.github.mangi.nexo.fork.projects.SafDocumentTree.Companion.validateName
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONObject

data class GeneratedFilesArchiveSettings(
    val tree: String = "",
    val displayName: String = "",
    val enabled: Boolean = false,
    val syncConversations: Boolean = true,
    val syncMeetings: Boolean = true,
    val syncTasks: Boolean = true,
    val syncPluginExports: Boolean = true,
    val syncBackups: Boolean = true,
    val syncRewards: Boolean = true,
    val lastSyncAtMs: Long = 0L,
    val syncedCount: Int = 0,
) {
    val configured: Boolean get() = tree.isNotBlank()

    fun allowsCategory(subjectType: String?): Boolean = when (subjectType) {
        "conversation" -> syncConversations
        "meeting" -> syncMeetings
        "task" -> syncTasks
        "plugin_export" -> syncPluginExports
        "backup" -> syncBackups
        "reward" -> syncRewards
        else -> true
    }
}

object GeneratedFilesArchiveSettingsStore {
    private const val PREFERENCES = "generated_files_archive"
    private const val KEY_TREE = "tree"
    private const val KEY_NAME = "display_name"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SYNC_CONVERSATIONS = "sync_conversations"
    private const val KEY_SYNC_MEETINGS = "sync_meetings"
    private const val KEY_SYNC_TASKS = "sync_tasks"
    private const val KEY_SYNC_PLUGIN_EXPORTS = "sync_plugin_exports"
    private const val KEY_SYNC_BACKUPS = "sync_backups"
    private const val KEY_SYNC_REWARDS = "sync_rewards"
    private const val KEY_LAST_SYNC_AT_MS = "last_sync_at_ms"
    private const val KEY_SYNCED_COUNT = "synced_count"

    fun read(context: Context): GeneratedFilesArchiveSettings {
        val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        return GeneratedFilesArchiveSettings(
            tree = preferences.getString(KEY_TREE, "").orEmpty(),
            displayName = preferences.getString(KEY_NAME, "").orEmpty(),
            enabled = preferences.getBoolean(KEY_ENABLED, false),
            syncConversations = preferences.getBoolean(KEY_SYNC_CONVERSATIONS, true),
            syncMeetings = preferences.getBoolean(KEY_SYNC_MEETINGS, true),
            syncTasks = preferences.getBoolean(KEY_SYNC_TASKS, true),
            syncPluginExports = preferences.getBoolean(KEY_SYNC_PLUGIN_EXPORTS, true),
            syncBackups = preferences.getBoolean(KEY_SYNC_BACKUPS, true),
            syncRewards = preferences.getBoolean(KEY_SYNC_REWARDS, true),
            lastSyncAtMs = preferences.getLong(KEY_LAST_SYNC_AT_MS, 0L),
            syncedCount = preferences.getInt(KEY_SYNCED_COUNT, 0),
        )
    }

    fun observe(context: Context): Flow<GeneratedFilesArchiveSettings> = callbackFlow {
        val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(read(context)) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(read(context))
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().distinctUntilChanged()

    fun hasWriteAccess(context: Context, settings: GeneratedFilesArchiveSettings): Boolean =
        settings.configured && context.applicationContext.contentResolver.persistedUriPermissions.any {
            it.uri == Uri.parse(settings.tree) && it.isReadPermission && it.isWritePermission
        }

    @Synchronized
    fun selectTree(context: Context, uri: Uri, displayName: String): GeneratedFilesArchiveSettings {
        require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri)) { "GENERATED_FILES_ROOT_INVALID" }
        val resolver = context.applicationContext.contentResolver
        resolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        check(resolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }) { "GENERATED_FILES_ROOT_WRITE_PERMISSION_REQUIRED" }
        val value = read(context).copy(
            tree = uri.toString(),
            displayName = displayName.trim().take(160),
            enabled = true,
        )
        write(context, value)
        return value
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean): GeneratedFilesArchiveSettings {
        val current = read(context)
        if (enabled) {
            check(current.configured) { "GENERATED_FILES_ROOT_REQUIRED" }
            check(hasWriteAccess(context, current)) { "GENERATED_FILES_ROOT_WRITE_PERMISSION_REQUIRED" }
        }
        return current.copy(enabled = enabled).also { write(context, it) }
    }

    @Synchronized
    fun updateCategoryToggles(
        context: Context,
        transform: (GeneratedFilesArchiveSettings) -> GeneratedFilesArchiveSettings,
    ): GeneratedFilesArchiveSettings = transform(read(context)).also { write(context, it) }

    @Synchronized
    fun recordSyncResult(context: Context, syncedCount: Int, nowMs: Long = System.currentTimeMillis()): GeneratedFilesArchiveSettings =
        read(context).copy(lastSyncAtMs = nowMs, syncedCount = syncedCount.coerceAtLeast(0)).also { write(context, it) }

    @Synchronized
    fun clearRoot(context: Context): GeneratedFilesArchiveSettings =
        read(context).copy(tree = "", displayName = "", enabled = false).also { write(context, it) }

    private fun write(context: Context, value: GeneratedFilesArchiveSettings) {
        check(context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY_TREE, value.tree)
            .putString(KEY_NAME, value.displayName)
            .putBoolean(KEY_ENABLED, value.enabled)
            .putBoolean(KEY_SYNC_CONVERSATIONS, value.syncConversations)
            .putBoolean(KEY_SYNC_MEETINGS, value.syncMeetings)
            .putBoolean(KEY_SYNC_TASKS, value.syncTasks)
            .putBoolean(KEY_SYNC_PLUGIN_EXPORTS, value.syncPluginExports)
            .putBoolean(KEY_SYNC_BACKUPS, value.syncBackups)
            .putBoolean(KEY_SYNC_REWARDS, value.syncRewards)
            .putLong(KEY_LAST_SYNC_AT_MS, value.lastSyncAtMs)
            .putInt(KEY_SYNCED_COUNT, value.syncedCount)
            .commit()) { "GENERATED_FILES_SETTINGS_UNAVAILABLE" }
    }
}

object GeneratedFilesArchive {
    data class Published(val uri: String, val relativePath: String)

    fun publish(
        context: Context,
        source: File,
        runId: String,
        subjectType: String?,
        subjectId: String?,
        label: String,
        settings: GeneratedFilesArchiveSettings = GeneratedFilesArchiveSettingsStore.read(context),
    ): Published? {
        if (!source.isFile) return null
        return publishStream(context, runId, subjectType, subjectId, label, settings, source.length(), null, source::inputStream)
    }

    private fun publishStream(
        context: Context,
        runId: String,
        subjectType: String?,
        subjectId: String?,
        label: String,
        settings: GeneratedFilesArchiveSettings,
        expectedBytes: Long?,
        journal: GeneratedFilePublicationJournal?,
        openSource: () -> InputStream?,
    ): Published? {
        if (!settings.enabled || !settings.configured || !settings.allowsCategory(subjectType)) return null
        require(expectedBytes == null || expectedBytes > 0) { "GENERATED_FILE_SIZE_INVALID" }
        checkActive()
        val tree = archiveTree(context, Uri.parse(settings.tree))
        tree.ensureAccess(write = true)
        val resolver = context.applicationContext.contentResolver
        val publishedDirectories = mutableListOf<String>()
        io.github.mangi.nexo.core.StoragePressure.beforeWrite(context.filesDir, expectedBytes)
        val input = openSource() ?: return null
        var parent = tree.rootId
        var staging: ArchiveTransfer? = null
        var pendingId: String? = null
        var stagedFingerprint: ArchiveFingerprint? = null
        var renameAttempted = false
        try {
            val ready = input.use { source ->
                for (requested in archiveDirectories(subjectType, subjectId)) {
                    checkActive()
                    val directory = ensureDirectory(tree, parent, requested)
                    publishedDirectories += directory.name
                    parent = directory.id
                }
                val desiredName = GeneratedFilesArchivePlan.safeName(label, "nexo-${runId.takeLast(8)}.bin")
                val name = GeneratedFilesArchivePlan.uniqueFileName(desiredName, tree.children(parent, requireComplete = true))
                val initial = ArchiveTransfer(ArchivePhase.WRITING, parent, ".nexo-${UUID.randomUUID()}.part",
                    (publishedDirectories + name).joinToString("/"))
                journal?.save(initial)
                staging = initial
                val created = requireNotNull(DocumentsContract.createDocument(
                    resolver, tree.uriFor(parent), "application/octet-stream", initial.stagingName,
                )) { "GENERATED_FILE_CREATE_FAILED" }
                val id = DocumentsContract.getDocumentId(created)
                val temporary = tree.document(id)
                check(!temporary.directory && temporary.name.isNotBlank() && temporary.name.startsWith(initial.stagingName)) {
                    "GENERATED_FILE_CREATE_FAILED"
                }
                val prepared = if (temporary.name == initial.stagingName) initial else initial.copy(stagingName = temporary.name)
                pendingId = id
                journal?.save(prepared.copy(stagingId = id))
                val sizeLimit = expectedBytes ?: MAX_EXTERNAL_FILE_BYTES
                val written = MessageDigest.getInstance("SHA-256")
                var writtenSize = 0L
                val hash = try {
                    tree.write(id).use { output ->
                        fingerprint(source, sizeLimit) { bytes, count ->
                            output.write(bytes, 0, count)
                            written.update(bytes, 0, count)
                            writtenSize += count
                        }.also { output.flush() }
                    }
                } finally {
                    stagedFingerprint = ArchiveFingerprint(writtenSize, written.digest().hex())
                }
                require(hash.size > 0 && (expectedBytes == null || hash.size == expectedBytes)) { "GENERATED_FILE_SIZE_INVALID" }
                check(tree.matchesContent(id, hash)) { "GENERATED_FILE_STAGE_UNVERIFIED" }
                prepared.copy(stagingId = id, fingerprint = hash)
            }
            checkActive()
            val currentSettings = GeneratedFilesArchiveSettingsStore.read(context)
            if (!currentSettings.enabled || currentSettings.tree != settings.tree) return null
            tree.ensureAccess(write = true)
            val children = tree.children(parent, requireComplete = true)
            check(children.none { it.name.equals(ready.finalName, ignoreCase = true) }) { "GENERATED_FILE_DESTINATION_OCCUPIED" }
            check(children.any { it.id == ready.stagingId && it.name == ready.stagingName && !it.directory }) {
                "GENERATED_FILE_STAGE_CHANGED"
            }
            val rename = ready.copy(phase = ArchivePhase.RENAMING)
            journal?.save(rename)
            renameAttempted = true
            val renamed = try {
                DocumentsContract.renameDocument(resolver, tree.uriFor(checkNotNull(ready.stagingId)), ready.finalName)
            } catch (_: UnsupportedOperationException) {
                null
            }
            if (renamed != null) {
                val id = DocumentsContract.getDocumentId(renamed)
                val acknowledged = rename.copy(renamedId = id)
                // Persist the returned ID before making any other provider calls. A provider is free
                // to replace the original document ID. No name-only adoption after a crash.
                journal?.save(acknowledged)
                val published = tree.reconcile(acknowledged) ?: throw ArchiveOutcomeUncertain()
                journal?.save(acknowledged.copy(phase = ArchivePhase.PUBLISHED))
                return published
            }
            // Fallback for SAF providers that disallow renameDocument: create target directly, copy, verify, remove staging.
            val finalMime = NexoArtifactMedia.mimeType(null, ready.finalName)
            val finalUri = requireNotNull(
                DocumentsContract.createDocument(resolver, tree.uriFor(parent), finalMime, ready.finalName),
            ) { "GENERATED_FILE_RENAME_UNCONFIRMED" }
            val finalId = DocumentsContract.getDocumentId(finalUri)
            val acknowledged = rename.copy(renamedId = finalId)
            journal?.save(acknowledged)
            resolver.openInputStream(tree.uriFor(checkNotNull(ready.stagingId)))?.use { stagedIn ->
                tree.write(finalId).use { finalOut ->
                    stagedIn.copyTo(finalOut)
                    finalOut.flush()
                }
            } ?: error("GENERATED_FILE_STAGE_CHANGED")
            check(tree.matchesContent(finalId, checkNotNull(ready.fingerprint))) { "GENERATED_FILE_STAGE_UNVERIFIED" }
            runCatching { DocumentsContract.deleteDocument(resolver, tree.uriFor(checkNotNull(ready.stagingId))) }
                .onFailure { if (it is java.util.concurrent.CancellationException) throw it }
            journal?.save(acknowledged.copy(phase = ArchivePhase.PUBLISHED))
            return Published(tree.uriFor(finalId).toString(), ready.relativePath)
        } finally {
            // After invoking rename the final outcome may be unknown. Never delete its return/target ID.
            // Live failures may clean up just the fresh staging file, by ID and exact random name.
            val pending = staging
            val id = pendingId
            val written = stagedFingerprint
            if (!renameAttempted && pending != null && id != null && written != null) {
                val deleted = runCatching {
                    val document = tree.document(id)
                    !document.directory && document.name == pending.stagingName && tree.matchesContent(id, written) &&
                        DocumentsContract.deleteDocument(resolver, tree.uriFor(id))
                }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }.getOrDefault(false)
                if (deleted) journal?.clear()
            }
        }
    }

    fun publishArtifact(
        context: Context,
        artifact: ArtifactRecord,
        settings: GeneratedFilesArchiveSettings,
        journal: GeneratedFilePublicationJournal,
    ): Published? {
        // A verified input can be readable without being a generated output.
        if (artifact.status != ArtifactStatus.VERIFIED || artifact.kind in NON_OUTPUT_KINDS ||
            artifact.runId in NON_OUTPUT_RUNS) return null
        if (artifact.location == "content") {
            val uri = artifactContentUri(artifact.path) ?: return null
            require((artifact.sizeBytes ?: 0L) <= MAX_EXTERNAL_FILE_BYTES) { "GENERATED_FILE_SIZE_INVALID" }
            return publishStream(context, artifact.runId, artifact.subjectType, artifact.subjectId, artifact.label,
                settings, artifact.sizeBytes, journal) { context.contentResolver.openInputStream(uri) }
        }
        val source = when (artifact.location) {
            "workspace" -> {
                val root = WorkspaceLayout.workspace(context.filesDir).canonicalFile
                root.resolve(artifact.path).canonicalFile.takeIf { it.toPath().startsWith(root.toPath()) } ?: return null
            }
            "device" -> File(artifact.path).also {
                require(it.length() <= MAX_EXTERNAL_FILE_BYTES) { "GENERATED_FILE_SIZE_INVALID" }
            }
            else -> return null
        }
        if (!source.isFile) return null
        return publishStream(context, artifact.runId, artifact.subjectType, artifact.subjectId,
            artifact.label.ifBlank { source.name }, settings, source.length(), journal, source::inputStream)
    }

    fun publishCustomFile(
        context: Context,
        category: String,
        subFolder: String?,
        fileName: String,
        expectedBytes: Long? = null,
        openSource: () -> InputStream?,
    ): Published? = publishStream(
        context = context,
        runId = "unified-$category",
        subjectType = category,
        subjectId = subFolder,
        label = fileName,
        settings = GeneratedFilesArchiveSettingsStore.read(context),
        expectedBytes = expectedBytes,
        journal = null,
        openSource = openSource,
    )

    fun syncExistingArtifacts(context: Context): Int {
        val settings = GeneratedFilesArchiveSettingsStore.read(context)
        if (!settings.enabled || !settings.configured) return 0
        val ledger = NexoArtifactLedger(context)
        val candidates = ledger.list(2000).filter {
            it.status == ArtifactStatus.VERIFIED &&
                it.kind !in NON_OUTPUT_KINDS &&
                it.runId !in NON_OUTPUT_RUNS &&
                settings.allowsCategory(it.subjectType)
        }
        var synced = 0
        for (artifact in candidates) {
            val existing = runCatching { GeneratedFilesPublicationStore.read(context, artifact.id, settings) }
                .onFailure { if (it is java.util.concurrent.CancellationException) throw it }.getOrNull()
            if (existing != null) {
                WorkspaceArtifactStore(context).markExported(artifact.id)
                synced++
                continue
            }
            val published = runCatching { GeneratedFilesPublicationStore.publishIfNeeded(context, artifact) }
                .onFailure { if (it is java.util.concurrent.CancellationException) throw it }.getOrDefault(false)
            if (published) synced++
        }
        GeneratedFilesArchiveSettingsStore.recordSyncResult(context, synced)
        return synced
    }

    private fun archiveDirectories(subjectType: String?, subjectId: String?): List<String> {
        val category = when (subjectType) {
            "conversation" -> "对话文件"
            "meeting" -> "会议室"
            "task" -> "定时任务"
            "plugin_export" -> "插件导出"
            "backup" -> "自动备份"
            "reward" -> "应用成果"
            else -> "应用功能"
        }
        // Stable IDs avoid merging different subjects with the same name, or scattering one
        // subject across directories when its title changes.
        return listOfNotNull(category, subjectId?.let { GeneratedFilesArchivePlan.safeName(it, "未命名") })
    }

    private fun ensureDirectory(tree: SafDocumentTree, parentId: String, requestedName: String): ProjectDocument {
        val children = tree.children(parentId, requireComplete = true)
        val matching = children.filter { it.directory && it.name == requestedName }
        check(matching.size <= 1) { "GENERATED_FILE_DIRECTORY_AMBIGUOUS" }
        matching.singleOrNull()?.let { return it }
        val names = children.mapTo(HashSet()) { it.name }
        var candidate = requestedName
        var sequence = 2
        while (candidate in names) {
            candidate = GeneratedFilesArchivePlan.withSequence(requestedName, sequence++)
        }
        return tree.create(parentId, candidate, directory = true)
    }

    private val NON_OUTPUT_KINDS = setOf("input", "directory", "plugin-export", "reward-export", "local-note", "chat-canvas")
    private val NON_OUTPUT_RUNS = setOf("manual-import", "subject-import", "subject-directory")
    private const val MAX_EXTERNAL_FILE_BYTES = 256L * 1024 * 1024
}

internal fun artifactContentUri(path: String): Uri? {
    val value = path.trim()
    if (!value.startsWith("content://") || value.length > 4096 || '\u0000' in value) return null
    return Uri.parse(value).takeIf { !it.authority.isNullOrBlank() }
}

object GeneratedFilesPublicationStore {
    private const val PREFERENCES = "generated_files_publications"
    private val publicationLocks = Array(32) { Any() }
    private fun lock(tree: Uri) = publicationLocks[(tree.hashCode() and Int.MAX_VALUE) % publicationLocks.size]

    fun publishIfNeeded(context: Context, artifact: ArtifactRecord): Boolean {
        val settings = GeneratedFilesArchiveSettingsStore.read(context)
        val tree = treeOf(settings.tree) ?: return false
        if (!settings.enabled || !settings.allowsCategory(artifact.subjectType)) return false
        return synchronized(lock(tree)) {
            if (GeneratedFilesArchiveSettingsStore.read(context) != settings) return@synchronized false
            val journal = GeneratedFilePublicationJournal(context, artifact.id, tree)
            val existing = readLocked(context, artifact.id, tree, journal)
            val published = existing == null && GeneratedFilesArchive.publishArtifact(context, artifact, settings, journal) != null
            if (existing != null || published) WorkspaceArtifactStore(context).markExported(artifact.id)
            published
        }
    }

    private fun treeOf(value: String): Uri? {
        val uri = Uri.parse(value)
        val authority = uri.authority ?: return null
        if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) return null
        return DocumentsContract.buildTreeDocumentUri(authority, DocumentsContract.getTreeDocumentId(uri))
    }

    fun read(context: Context, artifactId: String,
        settings: GeneratedFilesArchiveSettings = GeneratedFilesArchiveSettingsStore.read(context)): GeneratedFilesArchive.Published? {
        val tree = treeOf(settings.tree) ?: return null
        return synchronized(lock(tree)) {
            readLocked(context, artifactId, tree, GeneratedFilePublicationJournal(context, artifactId, tree))
        }
    }

    private fun readLocked(
        context: Context,
        artifactId: String,
        tree: Uri,
        journal: GeneratedFilePublicationJournal,
    ): GeneratedFilesArchive.Published? {
        val archive = archiveTree(context, tree)
        journal.read()?.let { entry ->
            when (entry.phase) {
                ArchivePhase.WRITING -> {
                    val files = archive.children(entry.parentId, requireComplete = true)
                    if (files.none { it.id == entry.stagingId || it.name == entry.stagingName }) {
                        // Rename is never attempted before its own durable checkpoint. The abandoned
                        // temporary file is gone, so a new attempt cannot duplicate a final copy.
                        journal.clear()
                        return null
                    }
                    throw ArchiveOutcomeUncertain()
                }
                ArchivePhase.RENAMING -> {
                    val published = try {
                        archive.reconcile(entry)
                    } catch (failure: IOException) {
                        if (failure is InterruptedIOException) throw failure
                        throw ArchiveOutcomeUncertain(failure)
                    } catch (failure: SecurityException) {
                        throw ArchiveOutcomeUncertain(failure)
                    } catch (cancelled: java.util.concurrent.CancellationException) {
                        throw cancelled
                    } catch (failure: IllegalStateException) {
                        throw ArchiveOutcomeUncertain(failure)
                    } ?: throw ArchiveOutcomeUncertain()
                    journal.save(entry.copy(phase = ArchivePhase.PUBLISHED,
                        renamedId = DocumentsContract.getDocumentId(Uri.parse(published.uri))))
                    return published
                }
                ArchivePhase.PUBLISHED -> return archive.readCommitted(
                    checkNotNull(entry.renamedId ?: entry.stagingId), entry.relativePath,
                )
            }
        }
        val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        // Older installations stored one receipt per artifact. Its document URI still identifies its tree.
        val value = preferences.getString("$artifactId@$tree", null) ?: preferences.getString(artifactId, null) ?: return null
        val parts = value.split('\n', limit = 3)
        if (parts.size != 3 || treeOf(parts[1]) != tree) return null
        return archive.readCommitted(DocumentsContract.getDocumentId(Uri.parse(parts[1])), parts[2])
    }

    /** A saved workspace file and an external archive copy are separate outcomes. */
    fun attachReceipt(context: Context, artifactId: String, result: org.json.JSONObject): org.json.JSONObject {
        result.remove("visible_uri")
        result.remove("visible_path")
        if (result.has("publication")) result.remove("message")
        val settings = GeneratedFilesArchiveSettingsStore.read(context)
        val published = try {
            read(context, artifactId, settings)
        } catch (_: ArchiveOutcomeUncertain) {
            return result.put("publication", "uncertain")
                .put("message", "文件已保存在 Nexo；无法确认外部归档结果，已停止自动重复归档。")
        } catch (_: ArchivePreviouslyPublished) {
            return result.put("publication", "removed")
                .put("message", "归档文件已移除或移动；Nexo 保留原文件，不会自动再次归档。")
        } catch (_: IOException) { null }
        catch (_: SecurityException) { null }
        catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (_: IllegalStateException) { null }
        if (published != null) {
            return result.put("publication", "published")
                .put("visible_uri", published.uri).put("visible_path", published.relativePath)
        }
        val (status, message) = when {
            !settings.configured -> "not_configured" to "文件已保存在 Nexo；尚未选择生成文件归档总目录。"
            !settings.enabled -> "paused" to "文件已保存在 Nexo；自动归档已暂停。"
            else -> "failed" to "文件已保存在 Nexo，但没有复制到归档目录；请检查归档目录的授权和可用性。"
        }
        return result.put("publication", status).put("message", message)
    }

}

enum class ArchivePhase { WRITING, RENAMING, PUBLISHED }
data class ArchiveFingerprint(val size: Long, val sha256: String)
data class ArchiveTransfer(
    val phase: ArchivePhase,
    val parentId: String,
    val stagingName: String,
    val relativePath: String,
    val stagingId: String? = null,
    val fingerprint: ArchiveFingerprint? = null,
    val renamedId: String? = null,
) {
    val finalName: String get() = relativePath.substringAfterLast('/')
}

/** Append-only checkpoints keep the previous recovery state intact until each new fsynced record exists. */
class GeneratedFilePublicationJournal(context: Context, artifactId: String, tree: Uri) {
    private val root = File(context.applicationContext.noBackupFilesDir, "generated-file-publication-v1")
    private val key = sha256("$artifactId\u0000$tree".toByteArray(Charsets.UTF_8))
    private val legacyFile = File(root, "$key.json")
    private val checkpoints = File(root, "$key.checkpoints")
    private val checkpointPattern = Regex("checkpoint-([0-9]{20})\\.json")

    @Synchronized
    fun read(): ArchiveTransfer? {
        val candidates = checkpoints.listFiles().orEmpty().mapNotNull { file ->
            checkpointPattern.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull()?.let { it to file }
        }.sortedByDescending { it.first }
        for ((_, file) in candidates) {
            val entry = try { readEntry(file) }
            catch (_: ArchiveOutcomeUncertain) { null }
            ?: continue
            return entry
        }
        return if (legacyFile.isFile) readEntry(legacyFile) ?: throw ArchiveOutcomeUncertain() else null
    }

    @Synchronized
    fun save(value: ArchiveTransfer) {
        check(root.isDirectory || root.mkdirs() || root.isDirectory) { "GENERATED_FILE_JOURNAL_UNAVAILABLE" }
        check(checkpoints.isDirectory || checkpoints.mkdirs() || checkpoints.isDirectory) { "GENERATED_FILE_JOURNAL_UNAVAILABLE" }
        val nextSequence = checkpoints.listFiles().orEmpty().mapNotNull { file ->
            checkpointPattern.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull()
        }.maxOrNull()?.let { Math.addExact(it, 1L) } ?: 1L
        val target = File(checkpoints, "checkpoint-${nextSequence.toString().padStart(20, '0')}.json")
        check(target.createNewFile()) { "GENERATED_FILE_JOURNAL_UNAVAILABLE" }
        try {
            val raw = JSONObject().put("phase", value.phase.name).put("parentId", value.parentId)
                .put("stagingName", value.stagingName).put("path", value.relativePath)
                .put("stagingId", value.stagingId).put("renamedId", value.renamedId)
                .put("size", value.fingerprint?.size).put("sha256", value.fingerprint?.sha256)
            FileOutputStream(target, false).use { output ->
                output.write(raw.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            check(readEntry(target) == value && read() == value) { "GENERATED_FILE_JOURNAL_UNAVAILABLE" }
        } catch (failure: Throwable) {
            // A partial newest checkpoint is ignored on recovery; the prior durable checkpoint remains.
            throw failure
        }
        checkpoints.listFiles().orEmpty().filter { it != target && checkpointPattern.matches(it.name) }
            .forEach { it.delete() }
        legacyFile.delete()
    }

    @Synchronized
    fun clear() {
        checkpoints.deleteRecursively()
        legacyFile.delete()
    }

    private fun readEntry(file: File): ArchiveTransfer? {
        val data = try { file.inputStream().bufferedReader().use { it.readText() } }
        catch (_: FileNotFoundException) { return null }
        return try {
            val raw = JSONObject(data)
            val phase = ArchivePhase.valueOf(raw.getString("phase"))
            val stagingId = raw.optString("stagingId").takeIf(String::isNotBlank)
            val hash = raw.optString("sha256").takeIf(String::isNotBlank)?.let { ArchiveFingerprint(raw.getLong("size"), it) }
            check(phase == ArchivePhase.WRITING || (stagingId != null && hash != null))
            ArchiveTransfer(phase, raw.getString("parentId"), raw.getString("stagingName"), raw.getString("path"),
                stagingId, hash, raw.optString("renamedId").takeIf(String::isNotBlank))
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw ArchiveOutcomeUncertain(failure)
        }
    }
}

private class ArchiveOutcomeUncertain(cause: Throwable? = null) : IOException("GENERATED_FILE_ARCHIVE_UNCERTAIN", cause)
private class ArchivePreviouslyPublished : IOException("GENERATED_FILE_ARCHIVE_REMOVED_OR_MOVED")

private fun archiveTree(context: Context, uri: Uri) = SafDocumentTree(
    context.applicationContext, uri,
    checkCancelled = { RunExecutionScope.current()?.throwIfCancelled() },
    bindCancellation = { RunExecutionScope.current()?.registerCancel(it) },
)

private fun SafDocumentTree.uriFor(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(uri, id)

private fun SafDocumentTree.reconcile(entry: ArchiveTransfer): GeneratedFilesArchive.Published? {
    val id = entry.renamedId ?: entry.stagingId ?: return null
    val expected = entry.fingerprint ?: return null
    val actual = children(entry.parentId, requireComplete = true)
        .filter { it.name.equals(entry.finalName, ignoreCase = true) }.singleOrNull() ?: return null
    if (actual.id != id || actual.directory || actual.name != entry.finalName || !matchesContent(id, expected)) return null
    return GeneratedFilesArchive.Published(uriFor(id).toString(), entry.relativePath)
}

private fun SafDocumentTree.readCommitted(id: String, path: String): GeneratedFilesArchive.Published {
    try {
        read(id).close()
        return GeneratedFilesArchive.Published(uriFor(id).toString(), path)
    } catch (_: FileNotFoundException) {
        // A provider can represent an offline document as missing; require a complete listing.
    } catch (_: SecurityException) {
        // A removed item may fail a provider's tree membership check.
    }
    var parent = rootId
    for (name in path.split('/').dropLast(1)) {
        val next = children(parent, requireComplete = true).singleOrNull { it.directory && it.name == name }
            ?: throw ArchivePreviouslyPublished()
        parent = next.id
    }
    if (children(parent, requireComplete = true).none { it.id == id }) throw ArchivePreviouslyPublished()
    throw IOException("GENERATED_FILE_TEMPORARILY_UNREADABLE")
}

private fun SafDocumentTree.matchesContent(id: String, expected: ArchiveFingerprint): Boolean = try {
    read(id).use { fingerprint(it, expected.size) == expected }
} catch (_: ArchiveSizeLimit) {
    false
}

private class ArchiveSizeLimit : IOException("GENERATED_FILE_SIZE_INVALID")

private fun fingerprint(input: InputStream, limit: Long, onBytes: (ByteArray, Int) -> Unit = { _, _ -> }): ArchiveFingerprint {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        checkActive()
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) throw IOException("GENERATED_FILE_READ_STALLED")
        total += read
        if (total > limit) throw ArchiveSizeLimit()
        digest.update(buffer, 0, read)
        onBytes(buffer, read)
    }
    return ArchiveFingerprint(total, digest.digest().hex())
}

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
private fun checkActive() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    RunExecutionScope.current()?.throwIfCancelled()
}

internal object GeneratedFilesArchivePlan {
    private val unsafe = Regex("[\\u0000-\\u001f\\u007f\\\\/:*?\"<>|]")

    fun safeName(value: String?, fallback: String): String {
        val normalized = value.orEmpty().trim()
            .replace(unsafe, "_")
            .replace(Regex("_+"), "_")
            .trim(' ', '.')
            .take(96)
            .ifBlank { fallback }
        validateName(normalized)
        return normalized
    }

    fun uniqueFileName(desired: String, existing: List<ProjectDocument>): String {
        validateName(desired)
        val names = existing.mapTo(hashSetOf()) { it.name.lowercase() }
        if (desired.lowercase() !in names) return desired
        val dot = desired.lastIndexOf('.').takeIf { it > 0 }
        val base = if (dot == null) desired else desired.substring(0, dot)
        val extension = if (dot == null) "" else desired.substring(dot)
        var sequence = 2
        while (true) {
            val candidate = withSequence(base, sequence++) + extension
            if (candidate.lowercase() !in names) return candidate
        }
    }

    fun withSequence(base: String, sequence: Int): String {
        val suffix = "-$sequence"
        return base.take(96 - suffix.length).trimEnd(' ', '.') + suffix
    }
}
