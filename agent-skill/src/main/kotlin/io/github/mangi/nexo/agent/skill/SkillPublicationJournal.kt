package io.github.mangi.nexo.agent.skill

import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
import androidx.room.RoomDatabase
import org.json.JSONObject

/** Bridges the installer transaction and Room commit without overwriting a concurrently edited file. */
class SkillPublicationJournal<DB : RoomDatabase> internal constructor(private val service: SkillEvolutionService<DB>) {
    private fun prefs(context: Context) = context.getSharedPreferences("skill-publication", 0)

    internal fun pendingFor(context: Context, id: String): Boolean {
        val raw = prefs(context).getString("pending", null) ?: return false
        return runCatching { JSONObject(raw).getString("id") == id }.getOrDefault(true)
    }

    fun prepare(context: Context, recipe: SkillRecipe, body: String, installedBody: String,
        next: SkillRecipe = recipe.copy(state = "active"),
        expectedRevision: String? = null,
        enableOnCommit: Boolean = true,
        canaryRejection: SkillExperience? = null,
    ) {
        check(prefs(context).edit().putString("pending", JSONObject().put("id", recipe.id)
            .put("updatedAt", recipe.updatedAt).put("version", recipe.version + 1).put("body", body)
            .put("title", next.title).put("description", next.description).put("tools", next.tools)
            .put("state", next.state).put("publishedAt", next.updatedAt)
            .put("installedBody", installedBody.trim()).put("expectedRevision", expectedRevision)
            .put("enableOnCommit", enableOnCommit)
            .put("rejectedPatch", canaryRejection?.digest).put("rejectionTime", canaryRejection?.createdAt)
            .toString()).commit()) { "无法保存技能提交记录" }
    }

    internal fun clear(context: Context) { check(prefs(context).edit().remove("pending").commit()) }

    suspend fun recover(context: Context) {
        val raw = prefs(context).getString("pending", null) ?: return
        val pending = JSONObject(raw)
        val db = service.database(context)
        val dao = service.daoFor(db)
        val id = pending.getString("id")
        val index = service.indexFor(context)
        val requestedVersion = pending.getInt("version")
        val before = pending.getLong("updatedAt")
        val expectedRevision = pending.optString("expectedRevision")
        // Read from one locked disk snapshot. New journals match the entire installed SKILL.md.
        val (revision, exact) = index.withMutationLock {
            val installed = index.listSkillsForManagement(forceRefresh = true).firstOrNull { it.id == id && it.installed }
            val digest = installed?.let(index::installedSkillRevision)
            val matches = if (expectedRevision.isNotBlank()) digest == expectedRevision else installed?.let {
                // Compatibility with the journal created by an older build.
                val loaded = service.loaderFor(context).load(it, "恢复技能提交")
                loaded?.bodyMarkdown?.trim() == pending.getString("installedBody") &&
                    it.description.trim() == pending.getString("description").trim()
            } == true
            digest to matches
        }
        val committed = db.withTransaction {
            val recipe = dao.recipe(id) ?: return@withTransaction false
            if (revision == null) return@withTransaction false
            val alreadyCommitted = recipe.version == requestedVersion && recipe.revision == revision
            if (exact && (alreadyCommitted || recipe.version + 1 == requestedVersion && recipe.updatedAt == before)) {
                if (!alreadyCommitted) {
                    val next = recipe.copy(body = pending.getString("body"), version = requestedVersion,
                        title = pending.optString("title", recipe.title), description = pending.optString("description", recipe.description),
                        tools = pending.optString("tools", recipe.tools), revision = revision,
                        state = if (pending.optString("state") == "locked") "locked" else "active",
                        updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1, pending.optLong("publishedAt")))
                    dao.version(SkillRecipeVersion(next.id, next.version, next.title, next.description, next.body, next.tools, next.updatedAt))
                    dao.save(next)
                }
                pending.optString("rejectedPatch").takeIf(String::isNotBlank)?.let { rejected ->
                    dao.insert(SkillExperience("canary:$id:${requestedVersion - 1}", recipe.scope, rejected, "",
                        pending.optLong("rejectionTime"), "canary_rejected", id, "试用期多次明确失败，不再自动发布同一补丁"))
                }
                return@withTransaction recipe.state !in setOf("paused", "conflict", "rejected", "merged") || !alreadyCommitted
            }
            // Old revision means the installer never committed; leave the original version unchanged.
            // Do not edit or re-enable an independently changed installation.
            if (revision != recipe.revision && recipe.version <= requestedVersion &&
                (recipe.updatedAt == before || expectedRevision.isNotBlank() && recipe.revision == expectedRevision)) {
                dao.save(recipe.copy(state = "conflict", updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1)))
            }
            false
        }
        if (committed && revision != null && pending.optBoolean("enableOnCommit", true)) {
            index.setEnabledForRevision(id, revision, currentlyEnabled = false, enable = true)
        }
        clear(context)
    }
}
