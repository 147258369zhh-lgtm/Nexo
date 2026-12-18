package io.github.mangi.nexo.fork.tasks

import androidx.room.*

@Entity(tableName = "automation_triggers", foreignKeys = [ForeignKey(entity = AgentTaskDefinitionEntity::class,
    parentColumns = ["id"], childColumns = ["definitionId"], onDelete = ForeignKey.CASCADE)], indices = [Index("definitionId")])
data class AutomationTriggerEntity(@PrimaryKey val id: String, val definitionId: String,
    val type: String, val source: String = "", val extension: String = "", val cooldownSeconds: Int = 900,
    val enabled: Boolean = true, val cursor: String = "", val lastFiredAt: Long = 0, val detail: String = "", val matchedAt: Long? = null, val matchedPayload: String? = null)

@Dao
interface AutomationTriggerDao {
    @Query("SELECT * FROM automation_triggers") suspend fun all(): List<AutomationTriggerEntity>
    @Query("SELECT * FROM automation_triggers ORDER BY id") fun observe(): kotlinx.coroutines.flow.Flow<List<AutomationTriggerEntity>>
    @Query("SELECT * FROM automation_triggers WHERE id = :id") suspend fun get(id: String): AutomationTriggerEntity?
    @Query("SELECT * FROM automation_triggers WHERE definitionId = :id ORDER BY id") suspend fun forDefinition(id: String): List<AutomationTriggerEntity>
    @Query("SELECT MAX(t.matchedAt) FROM automation_triggers t JOIN agent_task_definitions d ON d.id = t.definitionId WHERE t.enabled = 1 AND d.enabled = 1 AND t.matchedAt >= :freshSince AND t.matchedAt <= :now")
    suspend fun latestPendingMatch(freshSince: Long, now: Long): Long?
    @Upsert suspend fun save(value: AutomationTriggerEntity)
    @Query("DELETE FROM automation_triggers WHERE definitionId = :id") suspend fun deleteFor(id: String)
}
