package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.ArtifactLedger
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus

class NexoArtifactLedger(private val context: Context) : ArtifactLedger {
    private val store = WorkspaceArtifactStore(context)

    override fun list(limit: Int): List<ArtifactRecord> = store.list(limit).map { it.toContract() }
    fun find(id: String): ArtifactRecord? = store.find(id)?.toContract()
    fun forSubject(type: String, id: String): List<ArtifactRecord> = store.forSubject(type, id).map { it.toContract() }
    fun forProject(id: String): List<ArtifactRecord> = store.forProject(id).map { it.toContract() }

    fun forTaskRun(taskRunId: String, underlyingRunIds: Set<String>): List<ArtifactRecord> =
        store.forTaskRun(taskRunId, underlyingRunIds).map { it.toContract() }

    override fun record(record: ArtifactRecord): ArtifactRecord = register(record)

    internal fun register(record: ArtifactRecord, sourcePath: String? = null, sourceHash: String? = null,
        exported: Boolean = false): ArtifactRecord {
        val mediaType = resolvedMediaType(record)
        val stored = store.record(
            runId = record.runId,
            path = record.path,
            label = record.label,
            kind = record.kind,
            status = record.status.wireValue,
            now = record.createdAt,
            projectId = record.projectId,
            id = record.id, subjectType = record.subjectType, subjectId = record.subjectId, location = record.location,
            mediaType = mediaType, sizeBytes = record.sizeBytes,
            sourcePath = sourcePath, sourceHash = sourceHash, exported = exported,
            verifiedAt = record.verifiedAt ?: record.createdAt.takeIf { record.status == ArtifactStatus.VERIFIED },
        )
        val registered = stored.toContract()
        // Failure to copy or save the optional archive receipt must not undo registration.
        if (registered.status == ArtifactStatus.VERIFIED) runCatching {
            GeneratedFilesPublicationStore.publishIfNeeded(context, registered)
        }.onFailure { failure ->
            if (failure is java.util.concurrent.CancellationException) throw failure
            io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                "Generated file SAF publish failed: id=${registered.id} type=${failure.javaClass.simpleName}",
            )
        }
        return registered
    }

    private fun resolvedMediaType(record: ArtifactRecord): String = runCatching {
        if (record.status != ArtifactStatus.VERIFIED) return@runCatching NexoArtifactMedia.mimeType(record.mediaType, record.label, record.path)
        val uri = if (record.location == "content") artifactContentUri(record.path) else null
        val supplied = record.mediaType ?: uri?.let { context.contentResolver.getType(it) }
        val explicit = NexoArtifactMedia.mimeType(supplied, "")
        if (explicit !in setOf("application/octet-stream", "binary/octet-stream", "application/unknown")) return@runCatching explicit
        val source = when (record.location) {
            "content" -> uri?.let { context.contentResolver.openInputStream(it) }
            "workspace" -> {
                val root = WorkspaceLayout.workspace(context.filesDir).canonicalFile
                val file = java.io.File(root, record.path).canonicalFile
                check(file.toPath().startsWith(root.toPath()))
                file.inputStream()
            }
            "device" -> java.io.File(record.path).inputStream()
            else -> null
        }
        val header = source?.use { input -> ByteArray(512).let { buffer ->
            val count = input.read(buffer)
            if (count <= 0) byteArrayOf() else buffer.copyOf(count)
        } } ?: byteArrayOf()
        NexoArtifactMedia.detectedMimeType(supplied, record.label, record.path, header)
    }.getOrElse {
        if (it is java.util.concurrent.CancellationException) throw it
        NexoArtifactMedia.mimeType(record.mediaType, record.label, record.path)
    }

    override fun updateStatus(id: String, status: ArtifactStatus, now: Long): Boolean =
        store.updateStatus(id, status.wireValue, now)

    fun setPinned(id: String, pinned: Boolean) = store.setPinned(id, pinned)
    fun markExported(id: String) = store.markExported(id)
    fun removeConversation(id: String) = store.removeConversation(id)
    fun workspaceChanged(source: java.io.File, destination: java.io.File? = null) = store.workspaceChanged(source, destination)

    override fun remove(id: String): Boolean = store.remove(id)

    private fun WorkspaceArtifact.toContract() = ArtifactRecord(
        id = id,
        runId = runId,
        path = path,
        label = label,
        kind = kind,
        status = when (status) {
            WorkspaceArtifact.STATUS_PENDING -> ArtifactStatus.PENDING
            WorkspaceArtifact.STATUS_VERIFIED -> ArtifactStatus.VERIFIED
            else -> ArtifactStatus.FAILED
        },
        createdAt = createdAt,
        verifiedAt = verifiedAt,
        projectId = projectId,
        subjectType = subjectType, subjectId = subjectId, location = location,
        mediaType = NexoArtifactMedia.mimeType(mediaType, label, path), sizeBytes = sizeBytes,
    )

    private val ArtifactStatus.wireValue: String
        get() = when (this) {
            ArtifactStatus.PENDING -> WorkspaceArtifact.STATUS_PENDING
            ArtifactStatus.VERIFIED -> WorkspaceArtifact.STATUS_VERIFIED
            ArtifactStatus.FAILED -> WorkspaceArtifact.STATUS_FAILED
        }
}
