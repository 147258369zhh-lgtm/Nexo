package io.github.mangi.nexo.fork.tasks

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

enum class ProactiveProposalCategory(val label: String) {
    EXPRESS("快递"),
    TRAVEL("行程"),
    BILL("账单"),
    MEETING("日程"),
    SCREENSHOT("截屏"),
    ROUTINE("习惯"),
    DIGEST("简报"),
    NOTEBOOK("笔记"),
    PLUGIN("插件"),
    COMMITMENT("待办跟进"),
    STATUS_ALERT("状态报信"),
    CHECK_IN("轻聊关怀");

    companion object {
        fun fromWire(raw: String?): ProactiveProposalCategory =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ROUTINE
    }
}

enum class ProactiveProposalUrgency {
    LOW,
    NORMAL,
    HIGH;

    companion object {
        fun fromWire(raw: String?): ProactiveProposalUrgency =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: NORMAL
    }
}

enum class ProactiveDeliveryMode {
    HEADS_UP,
    CARD_ONLY,
    DIGEST_BATCH,
    SUPPRESSED;

    companion object {
        fun fromWire(raw: String?): ProactiveDeliveryMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CARD_ONLY
    }
}

enum class ProactiveProposalStatus {
    PENDING,
    ACCEPTED,
    DISMISSED,
    SNOOZED,
    EXECUTED,
    EXPIRED;

    companion object {
        fun fromWire(raw: String?): ProactiveProposalStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: PENDING
    }
}

@Entity(
    tableName = "proactive_proposals",
    indices = [
        Index(value = ["dedup_key"]),
        Index(value = ["status", "created_at"]),
        Index(value = ["category", "status"]),
        Index(value = ["expires_at"]),
    ],
)
data class ProactiveProposalEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "dedup_key") val dedupKey: String,
    val category: String,
    val urgency: String,
    @ColumnInfo(name = "delivery_mode") val deliveryMode: String,
    val status: String,
    val title: String,
    @ColumnInfo(name = "short_summary") val shortSummary: String,
    @ColumnInfo(name = "source_package") val sourcePackage: String? = null,
    @ColumnInfo(name = "action_type") val actionType: String,
    @ColumnInfo(name = "action_payload_json") val actionPayloadJson: String = "{}",
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "snooze_until") val snoozeUntil: Long? = null,
    @ColumnInfo(name = "expires_at") val expiresAt: Long? = null,
) {
    fun parsedCategory(): ProactiveProposalCategory = ProactiveProposalCategory.fromWire(category)
    fun parsedUrgency(): ProactiveProposalUrgency = ProactiveProposalUrgency.fromWire(urgency)
    fun parsedDeliveryMode(): ProactiveDeliveryMode = ProactiveDeliveryMode.fromWire(deliveryMode)
    fun parsedStatus(): ProactiveProposalStatus = ProactiveProposalStatus.fromWire(status)
}

data class DigestHistoryRow(
    val id: String,
    val title: String,
    val dedupKey: String,
    val summary: String,
    val createdAt: Long,
)

@Dao
interface ProactiveProposalDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ProactiveProposalEntity)

    @Query("SELECT * FROM proactive_proposals WHERE id = :id")
    suspend fun getById(id: String): ProactiveProposalEntity?

    @Query("SELECT * FROM proactive_proposals WHERE dedup_key = :dedupKey ORDER BY created_at DESC LIMIT 1")
    suspend fun latestByDedupKey(dedupKey: String): ProactiveProposalEntity?

    @Query(
        """
        SELECT * FROM proactive_proposals
        WHERE (status = 'PENDING' OR (status = 'SNOOZED' AND (snooze_until IS NULL OR snooze_until <= :now)))
          AND (expires_at IS NULL OR expires_at > :now)
        ORDER BY CASE urgency WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END, created_at DESC
        LIMIT :limit
        """,
    )
    suspend fun activeNow(now: Long, limit: Int = 50): List<ProactiveProposalEntity>

    @Query(
        """
        SELECT * FROM proactive_proposals
        WHERE status IN ('PENDING', 'SNOOZED')
        ORDER BY CASE urgency WHEN 'HIGH' THEN 0 WHEN 'NORMAL' THEN 1 ELSE 2 END, created_at DESC
        LIMIT 50
        """,
    )
    fun observePendingOrSnoozed(): Flow<List<ProactiveProposalEntity>>

    @Query("SELECT * FROM proactive_proposals WHERE action_type = 'OPEN_DIGEST' ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
    fun observeDigestHistory(limit: Int = 100, offset: Int = 0): Flow<List<ProactiveProposalEntity>>

    @Query("""
        SELECT id, title, dedup_key AS dedupKey, substr(short_summary, 1, 180) AS summary, created_at AS createdAt
        FROM proactive_proposals WHERE action_type = 'OPEN_DIGEST' AND id NOT IN (:active)
        ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset
    """)
    fun digestHistoryRows(active: List<String>, limit: Int, offset: Int): Flow<List<DigestHistoryRow>>

    @Query("SELECT COUNT(*) FROM proactive_proposals WHERE action_type = 'OPEN_DIGEST' AND id NOT IN (:active)")
    fun digestHistoryCount(active: List<String>): Flow<Int>

    @Query("SELECT * FROM proactive_proposals ORDER BY created_at DESC LIMIT :limit")
    suspend fun recentAll(limit: Int = 100): List<ProactiveProposalEntity>

    @Query(
        """
        UPDATE proactive_proposals
        SET status = :status, snooze_until = :snoozeUntil
        WHERE id = :id
          AND (status = 'PENDING' OR (status = 'SNOOZED' AND (snooze_until IS NULL OR snooze_until <= :now)))
          AND (expires_at IS NULL OR expires_at > :now)
        """,
    )
    suspend fun transitionActive(id: String, now: Long, status: String, snoozeUntil: Long? = null): Int

    @Query(
        """
        SELECT * FROM proactive_proposals
        WHERE status IN ('PENDING', 'SNOOZED') AND expires_at <= :now
        ORDER BY expires_at, id LIMIT 64
        """,
    )
    suspend fun expiredBatch(now: Long): List<ProactiveProposalEntity>

    @Query(
        """
        UPDATE proactive_proposals SET status = 'EXPIRED'
        WHERE id = :id AND status = :expected AND expires_at <= :now
        """,
    )
    suspend fun expireIfCurrent(id: String, expected: String, now: Long): Int

    @Query(
        """
        SELECT * FROM proactive_proposals WHERE category = 'DIGEST' AND action_type = :action
        ORDER BY created_at DESC, rowid DESC LIMIT 1
        """,
    )
    suspend fun latestDigest(action: String): ProactiveProposalEntity?

    @Query("SELECT COUNT(*) FROM proactive_proposals WHERE category <> 'DIGEST' AND created_at >= :sinceMs")
    suspend fun countNonDigestSince(sinceMs: Long): Int

    @Query("DELETE FROM proactive_proposals")
    suspend fun deleteAll()
}
