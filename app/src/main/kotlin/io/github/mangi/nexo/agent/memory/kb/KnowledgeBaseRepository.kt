package io.github.mangi.nexo.agent.memory.kb

import kotlinx.coroutines.CancellationException
import android.content.Context
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.memory.MemoryLexicalIndex
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object KnowledgeBaseRepository : KnowledgeLibrary<NexoCoreDatabase>(
    databaseFor = { context -> NexoCoreDatabase.get(context.applicationContext) },
    knowledgeDao = NexoCoreDatabase::knowledgeBaseDao,
    tokens = MemoryLexicalIndex::query,
    embedding = { MemoryEmbeddingRegistry.provider },
) {
    suspend fun clipWebPage(
        context: Context,
        url: String,
        title: String? = null,
        markdown: String? = null,
    ): Result<KbDocumentEntity> = withContext(Dispatchers.IO) {
        if (!markdown.isNullOrBlank()) {
            val resolvedTitle = title?.trim()?.ifBlank { null } ?: url.substringAfter("://").substringBefore('/').ifBlank { "网页剪藏" }
            val body = if (markdown.contains(url)) markdown else "# $resolvedTitle\n\n> 来源：$url\n\n$markdown"
            return@withContext runCatching {
                ingestMarkdown(
                    context = context,
                    title = resolvedTitle,
                    markdown = body,
                    sourceType = "web_clip",
                    sourceUri = url,
                    mimeType = "text/markdown",
                    conversionMode = "web_clip",
                )
            }.onFailure { if (it is CancellationException) throw it }
        }
        when (val converted = KnowledgeDocumentConverter.clipWebUrl(url)) {
            is KnowledgeConversionOutcome.Ready -> runCatching {
                ingestMarkdown(
                    context = context,
                    title = title?.takeIf(String::isNotBlank) ?: converted.title,
                    markdown = converted.markdown,
                    sourceType = "web_clip",
                    sourceUri = url,
                    mimeType = converted.mimeType,
                    conversionMode = converted.conversionMode,
                )
            }.onFailure { if (it is CancellationException) throw it }
            is KnowledgeConversionOutcome.Failed -> Result.failure(IllegalStateException(converted.message))
            else -> Result.failure(IllegalStateException("网页剪藏未能完成"))
        }
    }
}
