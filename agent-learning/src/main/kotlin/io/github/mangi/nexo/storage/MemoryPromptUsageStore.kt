package io.github.mangi.nexo.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(
    tableName = "memory_prompt_usage",
    indices = [
        Index(
            value = ["entry_id", "version", "operation_id", "model", "included"],
            unique = true,
        ),
        Index(value = ["submitted_at"]),
        Index(value = ["entry_id", "submitted_at"]),
    ],
)
data class MemoryPromptUsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "entry_id") val entryId: String,
    val scope: String,
    val version: String,
    @ColumnInfo(name = "source_kind") val sourceKind: String,
    @ColumnInfo(name = "operation_id") val operationId: String,
    val model: String,
    @ColumnInfo(name = "submitted_at") val submittedAt: Long,
    val included: Boolean,
)

@Dao
interface MemoryPromptUsageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(rows: List<MemoryPromptUsageEntity>)

    @Query("SELECT * FROM memory_prompt_usage ORDER BY submitted_at DESC, id DESC LIMIT :limit")
    fun recentAll(limit: Int = 100): List<MemoryPromptUsageEntity>

    @Query("SELECT * FROM memory_prompt_usage WHERE entry_id = :entryId ORDER BY submitted_at DESC, id DESC LIMIT :limit")
    fun recentForEntry(entryId: String, limit: Int = 20): List<MemoryPromptUsageEntity>

    @Query(
        "SELECT * FROM memory_prompt_usage " +
            "WHERE submitted_at >= :start AND submitted_at < :end AND included = 1 " +
            "ORDER BY submitted_at DESC, id DESC",
    )
    fun betweenIncluded(start: Long, end: Long): List<MemoryPromptUsageEntity>

    @Query("DELETE FROM memory_prompt_usage")
    fun clear()
}

