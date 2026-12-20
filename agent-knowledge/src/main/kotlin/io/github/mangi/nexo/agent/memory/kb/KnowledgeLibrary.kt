package io.github.mangi.nexo.agent.memory.kb

import androidx.room.RoomDatabase
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import android.content.Context
import android.util.Base64
import io.github.mangi.nexo.storage.withTransaction
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val CHUNK_TARGET_CHARS = 560
private const val CHUNK_OVERLAP_CHARS = 80
private const val MAX_CHUNKS_PER_DOC = 600

data class KnowledgeSearchHit(
    val documentId: String,
    val documentTitle: String,
    val chunkIndex: Int,
    val heading: String,
    val excerpt: String,
    val score: Double,
    val sourceUri: String,
)

abstract class KnowledgeLibrary<DB : RoomDatabase>(
    private val databaseFor: (Context) -> DB,
    private val knowledgeDao: (DB) -> KnowledgeBaseDao,
    private val tokens: (String) -> List<String>,
    private val embedding: () -> MemoryEmbeddingProvider?,
) {
    private fun dao(context: Context): KnowledgeBaseDao =
        knowledgeDao(databaseFor(context))

    fun observeDocuments(context: Context): Flow<List<KbDocumentEntity>> = dao(context).observeDocuments()

    suspend fun getDocument(context: Context, documentId: String): KbDocumentEntity? =
        dao(context).documentById(documentId)

    fun observeTables(context: Context): Flow<List<KbTableEntity>> = dao(context).observeTables()

    fun observeRows(context: Context, tableId: String): Flow<List<KbTableRowEntity>> = dao(context).observeRows(tableId)

    open suspend fun ingestMarkdown(
        context: Context,
        title: String,
        markdown: String,
        sourceType: String,
        sourceUri: String = "",
        mimeType: String = "text/markdown",
        conversionMode: String = "local_native",
        tags: String = "",
        existingId: String? = null,
    ): KbDocumentEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cleanTitle = title.trim().ifBlank { "未命名知识文档" }.take(160)
        val cleanMd = markdown.trim()
        require(cleanMd.isNotEmpty()) { "知识库文档内容不能为空" }
        val docId = existingId?.takeIf(String::isNotBlank) ?: "kbdoc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val sections = chunkMarkdown(cleanMd)
        val embedProvider = embedding()?.takeIf { optionalEmbedding { it.isReady() } == true }

        val chunkEntities = sections.mapIndexed { idx, (heading, body) ->
            currentCoroutineContext().ensureActive()
            val tokens = tokens("$cleanTitle $heading $body").joinToString(" ")
            val vecBase64 = if (embedProvider != null && idx < 48) {
                optionalEmbedding { embedProvider.embed("$heading\n$body".take(800))?.let(::encodeFloatArray) }
            } else null
            KbChunkEntity(
                id = "${docId}_c$idx",
                documentId = docId,
                chunkIndex = idx,
                heading = heading.take(120),
                content = body,
                tokensText = tokens,
                embeddingBase64 = vecBase64,
                updatedAt = now,
            )
        }

        val doc = KbDocumentEntity(
            id = docId,
            title = cleanTitle,
            sourceType = sourceType,
            sourceUri = sourceUri,
            mimeType = mimeType.take(120),
            conversionMode = conversionMode,
            tags = tags.take(240),
            markdownContent = cleanMd,
            charCount = cleanMd.length,
            chunkCount = chunkEntities.size,
            createdAt = existingId?.let { dao(context).documentById(it)?.createdAt } ?: now,
            updatedAt = now,
        )
        val db = databaseFor(context)
        db.withTransaction {
            val kbDao = knowledgeDao(db)
            kbDao.upsertDocument(doc)
            kbDao.deleteChunksForDocument(docId)
            kbDao.insertChunks(chunkEntities)
        }
        doc
    }

    open suspend fun deleteDocument(context: Context, documentId: String) = withContext(Dispatchers.IO) {
        dao(context).deleteDocument(documentId)
    }

    suspend fun readSection(
        context: Context,
        documentId: String,
        startChunk: Int = 0,
        chunkCount: Int = 4,
    ): Pair<KbDocumentEntity, List<KbChunkEntity>>? = withContext(Dispatchers.IO) {
        val kbDao = dao(context)
        val doc = kbDao.documentById(documentId) ?: return@withContext null
        val chunks = kbDao.chunksForDocument(documentId)
        val safeStart = startChunk.coerceAtLeast(0)
        val safeCount = chunkCount.coerceIn(1, 12)
        doc to chunks.drop(safeStart).take(safeCount)
    }

    suspend fun search(
        context: Context,
        query: String,
        limit: Int = 6,
    ): List<KnowledgeSearchHit> = withContext(Dispatchers.IO) {
        val needle = query.trim()
        if (needle.isEmpty()) return@withContext emptyList()
        val kbDao = dao(context)
        val embedProvider = embedding()?.takeIf { optionalEmbedding { it.isReady() } == true }
        val queryVec = if (embedProvider != null) optionalEmbedding { embedProvider.embed(needle.take(500)) } else null
        val matches = KnowledgeFullText.search(kbDao, needle)
        val ranks = matches.mapIndexed { index, chunk -> chunk.id to index }.toMap()
        val chunks = if (queryVec == null) matches else (matches + kbDao.embeddedChunks()).distinctBy { it.id }
        if (chunks.isEmpty()) return@withContext emptyList()
        val docs = kbDao.searchDocuments(chunks.map { it.documentId }.distinct()).associateBy { it.id }

        val queryTokens = tokens(needle).toSet()
        val lowerNeedle = needle.lowercase()
        val cancellation = currentCoroutineContext()
        chunks.mapNotNull { chunk ->
            cancellation.ensureActive()
            val doc = docs[chunk.documentId] ?: return@mapNotNull null
            var lexical = ranks[chunk.id]?.let { 1.5 * 10.0 / (10 + it) } ?: 0.0
            if (chunk.content.lowercase().contains(lowerNeedle)) lexical += 3.0
            if (doc.title.lowercase().contains(lowerNeedle) || chunk.heading.lowercase().contains(lowerNeedle)) lexical += 2.0
            if (doc.tags.contains(needle, ignoreCase = true)) lexical += 2.0
            if (queryTokens.isNotEmpty() && chunk.tokensText.isNotEmpty()) {
                val chunkTokens = chunk.tokensText.split(' ').toSet()
                val overlap = queryTokens.count { it in chunkTokens }
                lexical += (overlap.toDouble() / queryTokens.size.toDouble()) * 4.0
            }
            val semantic = if (queryVec != null && !chunk.embeddingBase64.isNullOrBlank()) {
                decodeFloatArray(chunk.embeddingBase64)?.let { vec -> cosineSimilarity(queryVec, vec).coerceAtLeast(0.0) * 3.0 } ?: 0.0
            } else 0.0
            val total = lexical + semantic
            if (total <= 0.15) return@mapNotNull null
            KnowledgeSearchHit(
                documentId = doc.id,
                documentTitle = doc.title,
                chunkIndex = chunk.chunkIndex,
                heading = chunk.heading,
                excerpt = chunk.content.take(420),
                score = total,
                sourceUri = doc.sourceUri,
            )
        }.sortedByDescending { it.score }.take(limit.coerceIn(1, 20))
    }

    suspend fun createTable(
        context: Context,
        name: String,
        description: String,
        columns: List<String>,
    ): KbTableEntity = withContext(Dispatchers.IO) {
        val cleanName = name.trim().take(80)
        require(cleanName.isNotEmpty()) { "数据表名称不能为空" }
        val cleanCols = columns.map { it.trim().take(40) }.filter(String::isNotEmpty).distinct().take(16)
        require(cleanCols.isNotEmpty()) { "至少需要 1 个字段列" }
        val now = System.currentTimeMillis()
        val entity = KbTableEntity(
            id = "kbtbl_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            name = cleanName,
            description = description.trim().take(240),
            columnsJson = JSONArray(cleanCols).toString(),
            createdAt = now,
            updatedAt = now,
        )
        dao(context).upsertTable(entity)
        entity
    }

    suspend fun deleteTable(context: Context, tableId: String) = withContext(Dispatchers.IO) {
        dao(context).deleteTable(tableId)
    }

    suspend fun upsertRow(
        context: Context,
        tableId: String,
        values: Map<String, String>,
        rowId: String? = null,
    ): KbTableRowEntity = withContext(Dispatchers.IO) {
        require(values.keys.any(String::isNotBlank)) { "微表至少需要一列" }
        val db = databaseFor(context)
        db.withTransaction {
            val rows = knowledgeDao(db)
            val id = rowId?.takeIf(String::isNotBlank) ?: "kbrow_${UUID.randomUUID()}"
            val previous = rows.rowById(id)
            require(previous == null || previous.tableId == tableId) { "微表行不属于当前表" }
            // A corrupt row must fail closed. An empty fallback would erase the untouched columns.
            val obj = previous?.let { JSONObject(it.valuesJson) } ?: JSONObject()
            values.forEach { (key, value) -> if (key.isNotBlank()) obj.put(key.trim(), value.trim()) }
            val search = obj.keys().asSequence().joinToString(" ") { "$it ${obj.optString(it)}" }.lowercase()
            val now = System.currentTimeMillis()
            val row = KbTableRowEntity(
                id = id, tableId = tableId, valuesJson = obj.toString(), searchText = search,
                createdAt = previous?.createdAt ?: now, updatedAt = now,
            )
            rows.upsertRow(row)
            row
        }
    }

    suspend fun deleteRow(context: Context, rowId: String) = withContext(Dispatchers.IO) {
        dao(context).deleteRow(rowId)
    }

    suspend fun queryTable(
        context: Context,
        tableIdOrName: String,
        query: String = "",
        limit: Int = 30,
    ): Pair<KbTableEntity, List<KbTableRowEntity>>? = withContext(Dispatchers.IO) {
        val kbDao = dao(context)
        val table = kbDao.findTable(tableIdOrName, tableIdOrName) ?: return@withContext null
        val rows = kbDao.rowsForTable(table.id, limit = 500)
        val needle = query.trim().lowercase()
        val matched = if (needle.isEmpty()) rows else rows.filter { it.searchText.contains(needle) }
        table to matched.take(limit.coerceIn(1, 100))
    }

    fun parseColumns(table: KbTableEntity): List<String> = runCatching {
        val arr = JSONArray(table.columnsJson)
        List(arr.length()) { arr.optString(it) }.filter(String::isNotBlank)
    }.getOrDefault(emptyList())

    fun parseRowValues(row: KbTableRowEntity): Map<String, String> = runCatching {
        val obj = JSONObject(row.valuesJson)
        buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                put(k, obj.optString(k))
            }
        }
    }.getOrDefault(emptyMap())

    fun chunkMarkdown(markdown: String): List<Pair<String, String>> {
        val lines = markdown.lines()
        val result = mutableListOf<Pair<String, String>>()
        var currentHeading = "正文"
        val currentBuf = StringBuilder()

        fun flush() {
            val text = currentBuf.toString().trim()
            if (text.isEmpty()) return
            if (text.length <= CHUNK_TARGET_CHARS) {
                result += currentHeading to text
            } else {
                var pos = 0
                while (pos < text.length && result.size < MAX_CHUNKS_PER_DOC) {
                    val end = (pos + CHUNK_TARGET_CHARS).coerceAtMost(text.length)
                    val piece = text.substring(pos, end).trim()
                    if (piece.isNotEmpty()) result += currentHeading to piece
                    if (end >= text.length) break
                    pos = (end - CHUNK_OVERLAP_CHARS).coerceAtLeast(pos + 1)
                }
            }
            currentBuf.clear()
        }

        for (line in lines) {
            if (result.size >= MAX_CHUNKS_PER_DOC) break
            val trimmed = line.trim()
            if (trimmed.startsWith("#")) {
                flush()
                currentHeading = trimmed.trimStart('#').trim().ifBlank { "章节" }
            } else if (trimmed.isEmpty() && currentBuf.length >= CHUNK_TARGET_CHARS) {
                flush()
            } else {
                if (currentBuf.isNotEmpty()) currentBuf.append('\n')
                currentBuf.append(line)
                if (currentBuf.length >= CHUNK_TARGET_CHARS * 2) flush()
            }
        }
        flush()
        return result.take(MAX_CHUNKS_PER_DOC)
    }

    private inline fun <T> optionalEmbedding(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A missing vector still allows lexical indexing and search.
        null
    }

    private fun encodeFloatArray(vec: FloatArray): String {
        val buf = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        vec.forEach(buf::putFloat)
        return Base64.encodeToString(buf.array(), Base64.NO_WRAP)
    }

    private fun decodeFloatArray(raw: String): FloatArray? = runCatching {
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        if (bytes.size % 4 != 0) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        FloatArray(bytes.size / 4) { buf.float }
    }.getOrNull()

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
        if (a.size != b.size || a.isEmpty()) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 0.0) dot / denom else 0.0
    }
}
