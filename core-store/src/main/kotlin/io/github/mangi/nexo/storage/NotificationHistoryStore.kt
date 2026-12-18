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
    tableName = "notification_history",
    indices = [
        Index(value = ["posted_at"]),
        Index(value = ["package_name", "posted_at"]),
    ],
)
data class NotificationHistoryEntity(
    @PrimaryKey @ColumnInfo(name = "notification_key") val notificationKey: String,
    @ColumnInfo(name = "package_name") val packageName: String,
    val title: String?,
    val text: String?,
    @ColumnInfo(name = "sub_text") val subText: String?,
    @ColumnInfo(name = "posted_at") val postedAt: Long,
)

@Dao
interface NotificationHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(row: NotificationHistoryEntity)

    @Query("DELETE FROM notification_history WHERE posted_at < :cutoff")
    fun deleteOlderThan(cutoff: Long)

    @Query(
        "DELETE FROM notification_history WHERE notification_key NOT IN (" +
            "SELECT notification_key FROM notification_history ORDER BY posted_at DESC LIMIT :maxRecords" +
            ")",
    )
    fun pruneToLimit(maxRecords: Int)

    @Transaction
    fun recordAndPrune(row: NotificationHistoryEntity, cutoff: Long, maxRecords: Int) {
        upsert(row)
        deleteOlderThan(cutoff)
        pruneToLimit(maxRecords)
    }

    @Query(
        "SELECT * FROM notification_history " +
            "WHERE posted_at >= :minPostedAt " +
            "AND (:packageName = '' OR package_name = :packageName) " +
            "AND (:likePattern = '' OR title LIKE :likePattern ESCAPE '\\' " +
            "OR text LIKE :likePattern ESCAPE '\\' " +
            "OR sub_text LIKE :likePattern ESCAPE '\\') " +
            "ORDER BY posted_at DESC LIMIT :limit",
    )
    fun search(
        minPostedAt: Long,
        packageName: String,
        likePattern: String,
        limit: Int,
    ): List<NotificationHistoryEntity>

    @Query("DELETE FROM notification_history")
    fun clear()
}
