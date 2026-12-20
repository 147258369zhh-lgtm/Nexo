package io.github.mangi.nexo.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

@Entity(
    tableName = "approval_audit",
    indices = [
        Index(value = ["channel", "id"]),
        Index(value = ["channel", "created_at"]),
    ],
)
data class ApprovalAuditEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val channel: String,
    val payload: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(tableName = "approval_audit_migrations")
data class ApprovalAuditMigrationEntity(
    @PrimaryKey val channel: String,
)

@Dao
interface ApprovalAuditDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun markMigrated(marker: ApprovalAuditMigrationEntity): Long

    @Insert
    fun insert(row: ApprovalAuditEntity): Long

    @Insert
    fun insertAll(rows: List<ApprovalAuditEntity>)

    @Query("SELECT payload FROM approval_audit WHERE channel = :channel ORDER BY id ASC")
    fun payloads(channel: String): List<String>

    @Query(
        "DELETE FROM approval_audit WHERE channel = :channel AND id <= (" +
            "SELECT id FROM approval_audit WHERE channel = :channel ORDER BY id DESC LIMIT 1 OFFSET :maxRows" +
            ")",
    )
    fun trimChannel(channel: String, maxRows: Int)

    @Query("DELETE FROM approval_audit WHERE channel = :channel")
    fun clearChannel(channel: String)

    @Query("DELETE FROM approval_audit_migrations WHERE channel = :channel")
    fun clearMigration(channel: String)

    @Transaction
    fun discardChannel(channel: String) {
        clearChannel(channel)
        clearMigration(channel)
    }
}
