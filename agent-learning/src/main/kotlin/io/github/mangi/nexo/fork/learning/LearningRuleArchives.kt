package io.github.mangi.nexo.fork.learning

import org.json.JSONArray
import org.json.JSONException

internal data class RuleArchive(val version: Int, val archivedAt: Long) {
    fun matches(rule: LearningRuleEntity, scope: String): Boolean =
        rule.scope == scope && rule.status == LearningRuleStatus.ARCHIVED.wireValue &&
            rule.currentVersion == version && rule.updatedAt == archivedAt
}

/** Promotions record id@version. Rollbacks record the restored ids and consume those entries. */
internal fun pendingRuleArchives(changes: List<LearningRuleChangeEntity>): Map<String, RuleArchive> {
    val pending = linkedMapOf<String, RuleArchive>()
    for (change in changes) {
        val items = try {
            JSONArray(change.archivedRules)
        } catch (_: JSONException) {
            // A corrupt change might be an intervening rollback. Never reactivate an uncertain rule.
            return emptyMap()
        }
        for (index in 0 until items.length()) {
            val entry = items.opt(index) as? String ?: return emptyMap()
            when (change.changeType) {
                "promote" -> {
                    val id = entry.substringBeforeLast('@', "")
                    val version = entry.substringAfterLast('@', "").toIntOrNull()
                    if (id.isBlank() || version == null || version <= 0) return emptyMap()
                    pending[id] = RuleArchive(version, change.createdAt)
                }
                "rollback" -> pending.remove(entry)
                else -> return emptyMap()
            }
        }
    }
    return pending
}
