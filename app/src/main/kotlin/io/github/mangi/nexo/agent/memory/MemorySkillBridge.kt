package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.MemoryDomain

internal data class SkillRecommendation(
    val memoryId: String,
    val scope: String,
    val topic: String,
    val content: String,
    val evidence: String,
    val accessCount: Int,
    val confidence: Double,
    val suggestedSkillTitle: String,
    val linkedRecipeId: String? = null,
)

/**
 * Hindsight/V2 bridge connecting frequently verified EXPERIENCE memories with SkillEvolution recipes.
 * Never auto-publishes executable skills without explicit user confirmation.
 */
internal object MemorySkillBridge {
    suspend fun recommendations(
        context: Context,
        minAccessCount: Int = 3,
        minConfidence: Double = 0.8,
    ): List<SkillRecommendation> {
        val db = LearningDatabase.get(context)
        val now = System.currentTimeMillis()
        val entries = db.memoryDao().entries().filter { row ->
            row.status == "active" &&
                row.expiresAt?.let { end -> end > now } != false &&
                row.validTo?.let { end -> end > now } != false &&
                row.resolvedDomain() == MemoryDomain.EXPERIENCE &&
                row.accessCount >= minAccessCount &&
                row.confidence >= minConfidence
        }
        if (entries.isEmpty()) return emptyList()
        val recipes = db.skillEvolutionDao().recipes()
        return entries.map { entry ->
            val matchedRecipe = recipes.firstOrNull { r ->
                r.scope == entry.scope &&
                    (r.title.equals(entry.topic, ignoreCase = true) || r.description.contains(entry.topic))
            }
            SkillRecommendation(
                memoryId = entry.id,
                scope = entry.scope,
                topic = entry.topic,
                content = entry.content,
                evidence = entry.evidence,
                accessCount = entry.accessCount,
                confidence = entry.confidence,
                suggestedSkillTitle = entry.topic.take(40),
                linkedRecipeId = matchedRecipe?.id,
            )
        }.sortedByDescending { it.accessCount }
    }
}
