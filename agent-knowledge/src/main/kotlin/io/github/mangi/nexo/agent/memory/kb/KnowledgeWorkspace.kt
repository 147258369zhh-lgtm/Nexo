package io.github.mangi.nexo.agent.memory.kb

import android.content.Context
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingProvider
import io.github.mangi.nexo.agent.memory.MemoryLexicalIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

open class KnowledgeWorkspace<DB : RoomDatabase>(
    private val database: (Context) -> DB,
    private val tables: (DB) -> KnowledgeBaseDao,
    embedding: () -> MemoryEmbeddingProvider?,
) : KnowledgeLibrary<DB>(database, tables, MemoryLexicalIndex::query, embedding) {
    val tools = KnowledgeTools(this)

    internal suspend fun allTables(context: Context) = tables(database(context)).allTables()

    /** Lookup, optional table creation and row patch must commit together, even across processes. */
    internal suspend fun saveTableRow(
        context: Context, ref: String, description: String, values: Map<String, String>, rowId: String?,
    ): SavedRow? {
        val db = database(context)
        return db.withTransaction {
            val dao = tables(db)
            val existing = dao.findTable(ref, ref)
            if (rowId != null && dao.rowById(rowId)?.let { it.tableId != existing?.id } == true) {
                return@withTransaction null
            }
            val table = existing ?: createTable(context, ref, description, values.keys.toList())
            val row = upsertRow(context, table.id, values, rowId)
            SavedRow(table, row, existing == null)
        }
    }

    internal data class SavedRow(val table: KbTableEntity, val row: KbTableRowEntity, val created: Boolean)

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
        when (val converted = clipWebUrl(url)) {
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
