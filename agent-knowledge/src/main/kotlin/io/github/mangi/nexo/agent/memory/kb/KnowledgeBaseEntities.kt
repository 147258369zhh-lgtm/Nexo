package io.github.mangi.nexo.agent.memory.kb

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "kb_documents",
    indices = [
        Index(value = ["updated_at"]),
        Index(value = ["source_type"]),
    ],
)
data class KbDocumentEntity(
    @PrimaryKey val id: String,
    val title: String,
    @ColumnInfo(name = "source_type") val sourceType: String,
    @ColumnInfo(name = "source_uri") val sourceUri: String,
    @ColumnInfo(name = "mime_type") val mimeType: String,
    @ColumnInfo(name = "conversion_mode") val conversionMode: String,
    val tags: String,
    @ColumnInfo(name = "markdown_content") val markdownContent: String,
    @ColumnInfo(name = "char_count") val charCount: Int,
    @ColumnInfo(name = "chunk_count") val chunkCount: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "kb_chunks",
    indices = [
        Index(value = ["document_id", "chunk_index"]),
    ],
    foreignKeys = [
        ForeignKey(
            entity = KbDocumentEntity::class,
            parentColumns = ["id"],
            childColumns = ["document_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class KbChunkEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "document_id") val documentId: String,
    @ColumnInfo(name = "chunk_index") val chunkIndex: Int,
    val heading: String,
    val content: String,
    @ColumnInfo(name = "tokens_text") val tokensText: String,
    @ColumnInfo(name = "embedding_base64") val embeddingBase64: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "kb_tables",
    indices = [Index(value = ["updated_at"])],
)
data class KbTableEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    @ColumnInfo(name = "columns_json") val columnsJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "kb_table_rows",
    indices = [Index(value = ["table_id", "updated_at"])],
    foreignKeys = [
        ForeignKey(
            entity = KbTableEntity::class,
            parentColumns = ["id"],
            childColumns = ["table_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class KbTableRowEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "table_id") val tableId: String,
    @ColumnInfo(name = "values_json") val valuesJson: String,
    @ColumnInfo(name = "search_text") val searchText: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Dao
interface KnowledgeBaseDao {
    @Query("SELECT id, title, tags, source_uri AS sourceUri, updated_at AS updatedAt FROM kb_documents ORDER BY id")
    fun observeGraphDocuments(): Flow<List<KnowledgeGraphDocument>>

    @Query("SELECT markdown_content FROM kb_documents WHERE id = :id")
    suspend fun graphDocumentMarkdown(id: String): String?

    @Query("SELECT * FROM kb_documents ORDER BY updated_at DESC")
    fun observeDocuments(): Flow<List<KbDocumentEntity>>

    @Query("SELECT * FROM kb_documents ORDER BY updated_at DESC")
    suspend fun allDocuments(): List<KbDocumentEntity>

    @Query("SELECT * FROM kb_documents WHERE id = :id")
    suspend fun documentById(id: String): KbDocumentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDocument(document: KbDocumentEntity)

    @Query("DELETE FROM kb_documents WHERE id = :id")
    suspend fun deleteDocument(id: String)

    @Query("SELECT * FROM kb_chunks WHERE document_id = :documentId ORDER BY chunk_index ASC")
    suspend fun chunksForDocument(documentId: String): List<KbChunkEntity>

    @androidx.room.RawQuery
    suspend fun rankedChunks(query: androidx.room.RoomRawQuery): List<KbChunkEntity>

    @Query("SELECT * FROM kb_chunks WHERE embedding_base64 IS NOT NULL ORDER BY updated_at DESC LIMIT 100")
    suspend fun embeddedChunks(): List<KbChunkEntity>

    @Query("SELECT id, title, tags, source_uri AS sourceUri, updated_at AS updatedAt FROM kb_documents WHERE id IN (:ids)")
    suspend fun searchDocuments(ids: List<String>): List<KnowledgeGraphDocument>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(chunks: List<KbChunkEntity>)

    @Query("DELETE FROM kb_chunks WHERE document_id = :documentId")
    suspend fun deleteChunksForDocument(documentId: String)

    @Query("SELECT * FROM kb_tables ORDER BY updated_at DESC")
    fun observeTables(): Flow<List<KbTableEntity>>

    @Query("SELECT * FROM kb_tables ORDER BY updated_at DESC")
    suspend fun allTables(): List<KbTableEntity>

    @Query("SELECT * FROM kb_tables WHERE id = :id OR LOWER(name) = LOWER(:name) LIMIT 1")
    suspend fun findTable(id: String, name: String): KbTableEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTable(table: KbTableEntity)

    @Query("DELETE FROM kb_tables WHERE id = :id")
    suspend fun deleteTable(id: String)

    @Query("SELECT * FROM kb_table_rows WHERE table_id = :tableId ORDER BY updated_at DESC")
    fun observeRows(tableId: String): Flow<List<KbTableRowEntity>>

    @Query("SELECT * FROM kb_table_rows WHERE table_id = :tableId ORDER BY updated_at DESC LIMIT :limit")
    suspend fun rowsForTable(tableId: String, limit: Int = 500): List<KbTableRowEntity>

    @Query("SELECT * FROM kb_table_rows WHERE id = :id")
    suspend fun rowById(id: String): KbTableRowEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRow(row: KbTableRowEntity)

    @Query("DELETE FROM kb_table_rows WHERE id = :id")
    suspend fun deleteRow(id: String)
}

data class KnowledgeGraphDocument(
    val id: String, val title: String, val tags: String, val sourceUri: String, val updatedAt: Long,
)
