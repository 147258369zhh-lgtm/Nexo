package io.github.mangi.nexo.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Entity(tableName = "migrated_preferences", primaryKeys = ["namespace", "key"])
data class LegacyPreferenceEntity(
    val namespace: String,
    val key: String,
    val type: String,
    val value: String,
)

@Dao
interface LegacyPreferenceDao {
    @Query("SELECT * FROM migrated_preferences WHERE namespace = :namespace")
    fun rows(namespace: String): List<LegacyPreferenceEntity>

    @Query("SELECT * FROM migrated_preferences WHERE namespace = :namespace AND `key` = :key")
    fun row(namespace: String, key: String): LegacyPreferenceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(row: LegacyPreferenceEntity)

    @Query("DELETE FROM migrated_preferences WHERE namespace = :namespace AND `key` = :key")
    fun remove(namespace: String, key: String)

    @Query("DELETE FROM migrated_preferences WHERE namespace = :namespace")
    fun clear(namespace: String)
}
