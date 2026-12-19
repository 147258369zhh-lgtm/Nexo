package io.github.mangi.nexo.agent.skill

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "skill_experiences")
data class SkillExperience(
    @PrimaryKey val runId: String,
    val scope: String,
    val digest: String,
    val tools: String,
    val createdAt: Long,
    val state: String = "queued",
    val recipeId: String = "",
    val detail: String = "",
)

internal val SkillExperience.awaitingReview: Boolean
    get() = state == "queued" || state == "retry_timeout"

@Entity(tableName = "skill_recipes")
data class SkillRecipe(
    @PrimaryKey val id: String,
    val scope: String,
    val title: String,
    val description: String,
    val body: String,
    val tools: String,
    val state: String = "collecting",
    val version: Int = 0,
    val revision: String = "",
    val updatedAt: Long,
)

@Entity(tableName = "skill_recipe_versions", primaryKeys = ["recipeId", "version"])
data class SkillRecipeVersion(val recipeId: String, val version: Int, val title: String,
    val description: String, val body: String, val tools: String, val createdAt: Long)

@Dao
interface SkillEvolutionDao {
    @Query("SELECT * FROM skill_recipes ORDER BY updatedAt DESC")
    fun observe(): Flow<List<SkillRecipe>>
    @Query("SELECT * FROM skill_recipes WHERE id = :id")
    suspend fun recipe(id: String): SkillRecipe?
    @Query("SELECT * FROM skill_recipes ORDER BY updatedAt DESC") suspend fun recipes(): List<SkillRecipe>
    @Query("UPDATE skill_experiences SET recipeId = :target WHERE recipeId = :source")
    suspend fun moveEvidence(source: String, target: String)
    @Query("SELECT * FROM skill_experiences WHERE state IN ('queued','retry_timeout') ORDER BY createdAt, runId LIMIT 1")
    suspend fun next(): SkillExperience?
    @Query("""SELECT * FROM skill_experiences WHERE state IN ('queued','retry_timeout')
        AND (:afterTime IS NULL OR createdAt > :afterTime OR (createdAt = :afterTime AND runId > :afterId))
        ORDER BY createdAt, runId LIMIT 1""")
    suspend fun nextAfter(afterTime: Long?, afterId: String): SkillExperience?
    @Query("SELECT * FROM skill_experiences WHERE runId = :runId")
    suspend fun experience(runId: String): SkillExperience?
    @Query("SELECT * FROM skill_experiences WHERE recipeId = :id ORDER BY createdAt DESC")
    suspend fun evidence(id: String): List<SkillExperience>
    @Query("SELECT COUNT(*) FROM skill_experiences WHERE state IN ('queued','retry_timeout')")
    suspend fun queued(): Int
    @Query("SELECT COUNT(*) FROM skill_experiences WHERE state IN ('accepted','ignored','failed') AND createdAt >= :after")
    suspend fun reviewedSince(after: Long): Int
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(value: SkillExperience): Long
    @Update suspend fun update(value: SkillExperience)
    @Upsert suspend fun save(value: SkillRecipe)
    @Insert suspend fun version(value: SkillRecipeVersion)
    @Query("SELECT * FROM skill_recipe_versions WHERE recipeId = :id ORDER BY version DESC")
    suspend fun versions(id: String): List<SkillRecipeVersion>
    @Query("SELECT * FROM skill_recipe_versions WHERE recipeId = :id AND version = :version")
    suspend fun versionAt(id: String, version: Int): SkillRecipeVersion?
    @Query("""SELECT DISTINCT r.* FROM skill_recipes r JOIN skill_experiences e
        ON e.recipeId = r.id AND e.digest = 'v:' || r.version AND e.tools = r.revision
        WHERE r.version > 0 AND r.state NOT IN ('paused','locked','conflict','merged','rejected')
        AND e.state = 'used_failure'""")
    suspend fun canaryCandidates(): List<SkillRecipe>
    @Query("""SELECT * FROM skill_experiences WHERE recipeId = :id AND digest = :versionKey
        AND tools = :revision AND state IN ('used_success','used_failure') ORDER BY createdAt, runId LIMIT :limit""")
    suspend fun canaryResults(id: String, versionKey: String, revision: String, limit: Int): List<SkillExperience>
    @Query("SELECT COUNT(*) FROM skill_experiences WHERE recipeId = :id AND digest = :versionKey AND state = 'used_success'")
    suspend fun versionSuccessCount(id: String, versionKey: String): Int
    @Query("SELECT EXISTS(SELECT 1 FROM skill_experiences WHERE recipeId = :id AND digest = :contentKey AND state = 'canary_rejected')")
    suspend fun rejectedPatch(id: String, contentKey: String): Boolean
    @Query("DELETE FROM skill_experiences WHERE createdAt < :before AND recipeId = ''")
    suspend fun prune(before: Long)
}
