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
import kotlinx.coroutines.flow.Flow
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

@Entity(
    tableName = "pending_approvals",
    indices = [
        Index(value = ["status", "created_at"]),
        Index(value = ["run_id", "status"]),
    ],
)
data class PendingApprovalEntity(
    @PrimaryKey @ColumnInfo(name = "approval_id") val approvalId: String,
    @ColumnInfo(name = "run_id") val runId: String,
    @ColumnInfo(name = "tool_name") val toolName: String,
    val origin: String,
    @ColumnInfo(name = "risk_class") val riskClass: String,
    @ColumnInfo(name = "summary_json") val summaryJson: String,
    val status: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    @ColumnInfo(name = "resolved_at") val resolvedAt: Long? = null,
)

@Dao
interface PendingApprovalDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPending(item: PendingApprovalEntity): Long

    @Query("UPDATE pending_approvals SET run_id = :parentId, summary_json = :summary " +
        "WHERE approval_id = :approvalId AND status = 'PENDING' AND run_id = :owner AND summary_json = :previous")
    suspend fun linkParent(approvalId: String, owner: String, previous: String, parentId: String, summary: String): Int

    @Query("SELECT * FROM pending_approvals WHERE status = :status ORDER BY created_at DESC")
    suspend fun byStatus(status: String): List<PendingApprovalEntity>

    @Query("SELECT * FROM pending_approvals WHERE approval_id = :approvalId")
    suspend fun find(approvalId: String): PendingApprovalEntity?

    @Query("UPDATE pending_approvals SET status = 'CANCELLED', resolved_at = :now " +
        "WHERE approval_id = :id AND run_id = :owner AND summary_json = :summary AND status = 'PENDING'")
    suspend fun cancelLinked(id: String, owner: String, summary: String, now: Long): Int

    @Query("UPDATE pending_approvals SET status = 'CANCELLED', resolved_at = :now " +
        "WHERE run_id = :runId AND status = 'PENDING'")
    suspend fun cancelPending(runId: String, now: Long): Int

    @Query("UPDATE pending_approvals SET status = :status, resolved_at = :resolvedAt " +
        "WHERE approval_id = :approvalId AND status = 'PENDING' AND expires_at > :resolvedAt " +
        "AND run_id = :runId AND summary_json = :summary")
    suspend fun resolveIfPending(
        approvalId: String,
        status: String,
        resolvedAt: Long,
        runId: String,
        summary: String,
    ): Int

    @Query("SELECT * FROM pending_approvals WHERE status = 'PENDING' AND expires_at > :now ORDER BY created_at DESC")
    fun observePending(now: Long): Flow<List<PendingApprovalEntity>>

    @Query("UPDATE pending_approvals SET status = 'EXPIRED', resolved_at = :now WHERE status = 'PENDING' AND expires_at <= :now")
    suspend fun expireStale(now: Long): Int

    @Query("SELECT * FROM pending_approvals WHERE run_id = :runId ORDER BY created_at DESC, rowid DESC LIMIT 1")
    suspend fun latestForRun(runId: String): PendingApprovalEntity?

    @Transaction
    suspend fun replacePendingIfCurrent(
        item: PendingApprovalEntity,
        expectedId: String?,
        expectedStatus: String?,
    ): Boolean {
        val current = latestForRun(item.runId)
        if (current?.approvalId != expectedId || current?.status != expectedStatus) return false
        if (current != null && current.createdAt > item.createdAt) return false
        if (current?.status == "PENDING") {
            check(cancelLinked(current.approvalId, item.runId, current.summaryJson, item.createdAt) == 1)
        }
        check(insertPending(item) != -1L) { "APPROVAL_ID_CONFLICT" }
        return true
    }

    // Include rejected and expired decisions: neither may expose an older grant for this action.
    @Query("SELECT * FROM pending_approvals WHERE run_id = :runId AND tool_name = :tool " +
        "AND origin IN ('automation_task','AUTOMATION_TASK') ORDER BY created_at DESC, rowid DESC LIMIT 1")
    suspend fun latestAutomationAction(runId: String, tool: String): PendingApprovalEntity?

    @Query("UPDATE pending_approvals SET summary_json = :consumed " +
        "WHERE approval_id = :id AND run_id = :runId AND tool_name = :tool " +
        "AND origin IN ('automation_task','AUTOMATION_TASK') AND status = 'APPROVED_ONCE' AND summary_json = :original " +
        "AND resolved_at >= created_at AND resolved_at <= :now AND expires_at > :now")
    suspend fun markAutomationConsumed(
        id: String,
        runId: String,
        tool: String,
        original: String,
        consumed: String,
        now: Long,
    ): Int

    @Query("DELETE FROM pending_approvals WHERE run_id = :runId")
    suspend fun deleteForRun(runId: String)
}

