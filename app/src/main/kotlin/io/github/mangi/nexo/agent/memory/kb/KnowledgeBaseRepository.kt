package io.github.mangi.nexo.agent.memory.kb

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.data.repository.WorkspaceArtifact
import io.github.mangi.nexo.data.repository.WorkspaceArtifactStore
import io.github.mangi.nexo.storage.NexoCoreDatabase
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object KnowledgeBaseRepository : KnowledgeWorkspace<NexoCoreDatabase>(
    database = { context -> NexoCoreDatabase.get(context.applicationContext) },
    tables = NexoCoreDatabase::knowledgeBaseDao,
    embedding = { MemoryEmbeddingRegistry.provider },
) {
    private val sourceMutex = Mutex()

    override suspend fun ingestMarkdown(
        context: Context,
        title: String,
        markdown: String,
        sourceType: String,
        sourceUri: String,
        mimeType: String,
        conversionMode: String,
        tags: String,
        existingId: String?,
    ): KbDocumentEntity = sourceMutex.withLock {
        val previous = existingId?.let { getDocument(context, it) }
        val document = super.ingestMarkdown(context, title, markdown, sourceType, sourceUri, mimeType, conversionMode, tags, existingId)
        val store = WorkspaceArtifactStore(context)
        val reference = sourceReference(document)
        if (reference != null) recordSource(store, document, reference)
        previous?.let(::sourceReference)?.takeIf { it.id != reference?.id }?.let { store.remove(it.id) }
        document
    }

    override suspend fun deleteDocument(context: Context, documentId: String) = sourceMutex.withLock {
        val previous = getDocument(context, documentId)
        super.deleteDocument(context, documentId)
        previous?.let(::sourceReference)?.let { WorkspaceArtifactStore(context).remove(it.id) }
        Unit
    }

    suspend fun reconcileSources(context: Context) = withContext(Dispatchers.IO) {
        sourceMutex.withLock {
            val documents = NexoCoreDatabase.get(context.applicationContext).knowledgeBaseDao().allDocuments()
            val sources = documents.mapNotNull { document ->
                sourceReference(document)?.let { reference -> document to reference }
            }
            val store = WorkspaceArtifactStore(context)
            val expectedIds = sources.mapTo(mutableSetOf()) { it.second.id }
            sources.forEach { (document, reference) ->
                val existing = store.find(reference.id)
                if (existing == null || existing.label != document.title.take(255) || existing.mediaType != document.mimeType) {
                    recordSource(store, document, reference)
                }
            }
            store.list(10_000).filter {
                it.runId == "knowledge-import" && it.kind == "input" &&
                    it.location in setOf("device", "content") && it.id.matches(Regex("knowledge-[0-9a-f]{64}")) && it.id !in expectedIds
            }.forEach { store.remove(it.id) }
        }
    }

    private fun recordSource(store: WorkspaceArtifactStore, document: KbDocumentEntity, reference: KnowledgeSourceReference) {
        store.record(
            id = reference.id,
            runId = "knowledge-import",
            path = reference.path,
            label = document.title,
            kind = "input",
            status = WorkspaceArtifact.STATUS_VERIFIED,
            location = reference.location,
            mediaType = document.mimeType,
            now = document.createdAt,
        )
    }

    private fun sourceReference(document: KbDocumentEntity): KnowledgeSourceReference? {
        if (document.sourceType !in setOf("local_file", "file")) return null
        val uri = Uri.parse(document.sourceUri)
        val location: String
        val path: String
        when (uri.scheme) {
            "content" -> { location = "content"; path = document.sourceUri }
            "file" -> { location = "device"; path = uri.path ?: return null }
            null -> {
                if (!File(document.sourceUri).isAbsolute) return null
                location = "device"
                path = document.sourceUri
            }
            else -> return null
        }
        val digest = MessageDigest.getInstance("SHA-256").digest("${document.id}:$location:$path".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return KnowledgeSourceReference("knowledge-$digest", location, path)
    }

    private data class KnowledgeSourceReference(val id: String, val location: String, val path: String)
}

internal val KnowledgeBaseTools = KnowledgeBaseRepository.tools
