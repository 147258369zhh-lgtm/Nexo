package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.memory.sanitizeMemoryForStorage

import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
import androidx.room.RoomDatabase
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.mangi.nexo.agent.model.*
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import io.github.mangi.nexo.fork.learning.LearningKind
import io.github.mangi.nexo.fork.learning.SedimentReviewPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/** All database/DAO pairs are resolved per operation so restore can safely replace the host database. */
abstract class SkillEvolutionService<DB : RoomDatabase>(
    internal val database: (Context) -> DB,
    internal val daoFor: (DB) -> SkillEvolutionDao,
    internal val indexFor: (Context) -> SkillIndexService,
    internal val loaderFor: (Context) -> SkillLoader,
    internal val authoringFor: (Context) -> SkillAuthoringService,
    private val activeRuns: () -> Int,
    private val runStartedAt: suspend (Context, String) -> Long?,
) {
    abstract val drafts: SkillDraftEngine
    abstract fun enqueue(context: Context, immediate: Boolean = false)
    protected abstract fun cancelReviews(context: Context)
    protected abstract suspend fun <T> exclusive(block: suspend () -> T): T

    val journal = SkillPublicationJournal(this)
    val installed = InstalledSkillEvolution(this)

    internal fun recipes(context: Context): SkillEvolutionDao = daoFor(database(context))
    val OWNER_WORKFLOW_SCOPE = "owner-workflow"
    fun captureScope(project: String?, conversation: String, ownerTurn: Boolean): String =
        project ?: if (ownerTurn) OWNER_WORKFLOW_SCOPE else conversation
    fun visibleScope(scope: String, readable: Set<String>, ownerChat: Boolean): Boolean = when (scope) {
        OWNER_WORKFLOW_SCOPE -> ownerChat
        "global" -> true // Explicit global drafts remain global.
        else -> scope in readable
    }

    private val MIN_EVIDENCE = 1

    suspend fun visibleForRun(context: Context, id: String, readable: Set<String>, ownerChat: Boolean,
        onDeviceOnly: Boolean): Boolean {
        val recipe = runtimeRecipe(context, id) ?: return false
        if (!visibleScope(recipe.scope, readable, ownerChat)) return false
        // A local first model can still delegate or fall back to a remote provider.
        return onDeviceOnly || SkillReviewPrivacy.shareableRecipe(recipes(context).evidence(id))
    }
    private val MIN_ROLLBACK_BASELINE_SUCCESSES = 3
    fun observeDrafts(context: Context) = recipes(context).observe().map { recipes ->
        recipes.filter { it.state in setOf("user_draft", "review", "collecting", "butler_approved", "update_collecting", "update_review", "update_butler_approved") }
    }
    fun observePublishedRecipes(context: Context) = recipes(context).observe()
        .map { recipes -> recipes.filter { it.version > 0 } }

    suspend fun publishedVersions(context: Context, id: String): List<SkillRecipeVersion> =
        recipes(context).versions(id)

    fun enabled(context: Context) = context.getSharedPreferences("skill_evolution", 0).getBoolean("enabled", true)
    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences("skill_evolution", 0).edit().putBoolean("enabled", value).apply()
        if (value) enqueue(context) else cancelReviews(context)
    }
    fun autoPublish(context: Context) = context.getSharedPreferences("skill_evolution", 0).getBoolean("liveAutoPublish", true)
    fun setAutoPublish(context: Context, value: Boolean) {
        check(context.getSharedPreferences("skill_evolution", 0).edit().putBoolean("liveAutoPublish", value).commit()) {
            "SKILL_AUTO_PUBLISH_SETTING_UNAVAILABLE"
        }
    }
    fun notice(context: Context): String? = context.getSharedPreferences("skill_evolution", 0)
        .getString("notice", null)?.takeIf(String::isNotBlank)
    fun dismissNotice(context: Context) {
        context.getSharedPreferences("skill_evolution", 0).edit().remove("notice").apply()
    }
    private fun recordNotice(context: Context, message: String) {
        context.getSharedPreferences("skill_evolution", 0).edit()
            .putString("notice", message.take(500)).putLong("noticeAt", System.currentTimeMillis()).apply()
    }
    private val explicitRequest = Regex("""^(?:生成|创建)\s*(?:一[个份])?\s*(?:skill|技能)(?![A-Za-z])""", RegexOption.IGNORE_CASE)

    private val workflowCorrection = Regex("""(?i)(以后|今后|下次|流程改|步骤改|以后不要|以后先|from now on|next time|going forward|change the workflow)""")
    private val singleUseScenario = Regex(
        """(?:仅限|[仅只]适用于)本次(?:任务|请求|运行)|不适用于(?:长期)?重复(?:任务|使用)|\bonly for (?:this|the current) (?:run|request|task)\b|\bnot (?:intended|suitable) for (?:repeated|recurring) use\b""",
        RegexOption.IGNORE_CASE,
    )

    private val draftCommand = Regex("""^(全局)?(?:生成|创建)\s*(?:一[个份])?\s*(?:skill|技能)\s*[:：]\s*(.+)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val USER_DRAFT = "user_requested_guidance"
    fun isUserDraft(source: SkillExperience) = source.detail == USER_DRAFT

    private fun explicitlyRequested(prompt: String) = explicitRequest.containsMatchIn(prompt.trimStart())
    fun isDraftCommand(prompt: String) = draftCommand.matches(prompt.trim())

    suspend fun requestDraft(context: Context, runId: String, scope: String, prompt: String): String {
        val command = requireNotNull(draftCommand.matchEntire(prompt.trim()))
        val request = command.groupValues[2].trim()
        if (!enabled(context)) return "Skill 进化已关闭，未创建草稿。请在能力中心启用后重试。"
        if (request.length !in 4..2400 || !MemoryAutomationPolicy.allowed(request) || MemoryAutomationPolicy.sensitive(request)) {
            return "未创建草稿。请填写 4–2400 字的可复用做法，并去掉凭据、密码等敏感内容。"
        }
        val owner = if (command.groupValues[1].isEmpty()) scope else "global"
        val dao = recipes(context)
        val queued = exclusive {
            if (dao.experience(runId) != null) true
            else {
                val digest = JSONObject().put("task", sanitizeMemoryForStorage(request, 2400))
                    .put("on_device_only", true).put("awaiting_run_privacy", true).toString()
                dao.insert(SkillExperience(runId, owner, digest, "", System.currentTimeMillis(), detail = USER_DRAFT))
                true
            }
        }
        if (!queued) return "Skill 整理队列已满，未创建草稿。请稍后重试。"
        enqueue(context, immediate = true)
        return "正在整理 Skill（${if (owner == "global") "全局" else "当前会话"}）。完成后可在「自学 Skill」查看；未实测的文字指引不会被标为已验证流程。"
    }

    // Draft creation precedes settlement. Until the final policy arrives even a recovered job stays local.
    suspend fun finishDraft(context: Context, runId: String, onDeviceOnly: Boolean) {
        val db = database(context)
        db.withTransaction {
            val dao = daoFor(db)
            val source = dao.experience(runId)?.takeIf { isUserDraft(it) && it.awaitingReview } ?: return@withTransaction
            val digest = JSONObject(source.digest)
            if (digest.remove("awaiting_run_privacy") != true) return@withTransaction
            digest.put("on_device_only", onDeviceOnly || LongMessagePromptOptimization.requiresLocalProcessing(digest.optString("task")))
            dao.update(source.copy(digest = digest.toString()))
        }
    }

    fun evidenceRequired(recipe: SkillRecipe): Int = if (recipe.state == "user_draft") 1 else MIN_EVIDENCE

    suspend fun capture(context: Context, runId: String, scope: String, prompt: String, events: List<AgentEvent>, readSkills: List<String> = emptyList(),
        trustedUserTurn: Boolean = false, onDeviceOnly: Boolean = false) {
        if (!enabled(context) || !MemoryAutomationPolicy.allowed(prompt) || MemoryAutomationPolicy.sensitive(prompt)) return
        val verified = verifiedToolResults(events) ?: return
        val correction = trustedUserTurn && readSkills.isNotEmpty() && workflowCorrection.containsMatchIn(prompt)
        // A direct user correction can refine a loaded skill without pretending a tool ran.
        val correctionTarget = if (correction) readSkills.distinct().singleOrNull()?.let {
            runtimeRecipe(context, it)?.takeIf { active ->
                active.scope == scope && active.tools.isNotBlank() &&
                    indexFor(context).enabledAtRevision(active.id, active.revision)
            }
        } else null
        val dao = recipes(context)
        val classification = drafts.classifyTrigger(events, prompt, trustedUserTurn, readSkills)
        val installedTarget = if (correctionTarget == null) {
            installed.resolveCaptureTarget(context, readSkills, classification.triggerKind, dao)
        } else null
        // Discovery/Skill lookup enable a workflow but do not verify its steps.
        val workflowResults = verified.filterNot { receipt ->
            val name = receipt.finish.name
            name in NexoToolDiscoveryCatalog.NAMES || name.startsWith("memory_") ||
                name.startsWith("learning_") || name.startsWith("skills_")
        }
        val minResults = when {
            correctionTarget != null -> 0
            installedTarget != null && classification.triggerKind == SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION -> 0
            installedTarget != null && classification.triggerKind == SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR -> 1
            explicitlyRequested(prompt) -> 1
            else -> 2
        }
        if (workflowResults.size < minResults) return
        val tools = (workflowResults.map { it.finish.name } +
            correctionTarget?.let { SkillEvolutionPatch.tools(it.tools) }.orEmpty() +
            installedTarget?.allowedTools.orEmpty()).distinct()
        if (tools.isEmpty() && installedTarget == null) return
        val safeEvents = workflowResults.takeLast(24).map { receipt ->
            val name = receipt.finish.name
            val sensitive = AgentSensitiveToolPolicy.isSensitive(name) || name in setOf("observe_screen", "tap", "tap_element")
            JSONObject().put("tool", name)
                .put("arguments", if (sensitive) "" else sanitizeMemoryForStorage(receipt.start.argsPreview, 500))
                .put("result", if (sensitive) "" else sanitizeMemoryForStorage(receipt.finish.resultSummary, 400))
                // Store only the allowlisted code, never the failed call's raw text or identifiers.
                .also { item -> receipt.priorReadFailure?.let { item.put("prior_read_failure", it) }
                    if (name == "read_file" && receipt.finish.verifiedCsvTotals) item.put("verified_csv_totals", true)
                    if (receipt.verifiedGuiRecovery) item.put("verified_gui_recovery", "STALE_CONTENT_REFRESH_SAME_DISPLAY_THEN_WINDOW_CHANGE") }
        }
        val restricted = onDeviceOnly || LongMessagePromptOptimization.requiresLocalProcessing(
            AgentFileReferencePromptCodec.parse(prompt).request) ||
            readSkills.distinct().any { it.startsWith("auto-") && !SkillReviewPrivacy.shareableRecipe(dao.evidence(it)) }
        val digest = JSONObject().put("task", sanitizeMemoryForStorage(prompt, 1800))
            .put("on_device_only", restricted)
            .put("verified_tool_results", JSONArray(safeEvents))
            .put("read_skills", JSONArray(readSkills.distinct().take(20)))
            .put("evolution_trigger", classification.triggerKind.wireValue)
            .put("evolution_error_codes", JSONArray(classification.errorCodes))
            .put("evolution_correction_excerpt", classification.correctionExcerpt)
            .apply {
                correctionTarget?.let {
                    put("user_workflow_correction_target", it.id)
                    put("correction_version", it.version)
                    put("correction_revision", it.revision)
                }
                installedTarget?.let {
                    put(installed.DIGEST_TARGET_KEY, it.id)
                    put(installed.DIGEST_REVISION_KEY, it.revision)
                    if (classification.triggerKind == SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION) {
                        put(installed.DIGEST_USER_CORRECTION_KEY, true)
                    }
                }
            }.toString()
        dao.insert(SkillExperience(runId, scope, digest, tools.joinToString("\n"), System.currentTimeMillis()))
        enqueue(context)
    }

    // Preserve the caller's API, but do not attribute an unrelated or overlapping run to a new patch.
    suspend fun recordUse(context: Context, runId: String, ids: List<String>, successful: Boolean?) {
        val usedIds = ids.distinct().filter(String::isNotBlank)
        if (usedIds.isEmpty()) return
        val startedAt = runStartedAt(context, runId)
        val onlySkill = usedIds.size == 1
        val db = database(context)
        val dao = daoFor(db)
        val index = indexFor(context)
        val installedEntries = index.listSkillsForManagement()
        val needsReview = db.withTransaction {
            var review = false
            for (id in usedIds) {
                val recipe = dao.recipe(id)?.takeIf { it.version > 0 }
                if (recipe == null) {
                    installed.recordInstalledUse(installedEntries, index, dao, runId, id, successful, onlySkill, startedAt)
                    continue
                }
                val published = dao.versionAt(id, recipe.version) ?: continue
                val attributed = successful.takeIf {
                    onlySkill && startedAt != null && startedAt > published.createdAt &&
                        recipe.state !in setOf("paused", "conflict", "rejected", "merged") &&
                        index.enabledAtRevision(recipe.id, recipe.revision)
                }
                val inserted = dao.insert(SkillExperience("usage:$runId:$id", recipe.scope,
                    "v:${recipe.version}", recipe.revision, System.currentTimeMillis(), when (attributed) {
                        true -> "used_success"; false -> "used_failure"; null -> "used_unconfirmed"
                    }, id, when (attributed) {
                        true -> "使用后运行完成"
                        false -> "流程明确失败，需核查适用性"
                        null -> "运行、版本或结果未确认，不作为失效依据"
                    }))
                if (inserted != -1L && attributed == false) review = true
            }
            review
        }
        if (needsReview) enqueue(context)
    }

    /** Runtime always consumes the last published body and tool boundary, never a pending draft. */
    suspend fun runtimeRecipe(context: Context, id: String): SkillRecipe? {
        if (journal.pendingFor(context, id)) return null
        val dao = recipes(context)
        val current = dao.recipe(id)?.takeIf { it.version > 0 && it.state !in setOf("paused", "rejected", "conflict", "merged") } ?: return null
        val published = dao.versionAt(id, current.version) ?: return null
        if (journal.pendingFor(context, id)) return null
        return current.copy(title = published.title, description = published.description, body = published.body,
            tools = published.tools, state = "active")
    }

    suspend fun evidenceForDraft(context: Context, recipe: SkillRecipe): List<SkillExperience> =
        evidenceForDraft(recipes(context), recipe)

    private suspend fun evidenceForDraft(dao: SkillEvolutionDao, recipe: SkillRecipe): List<SkillExperience> {
        val publishedAt = if (recipe.version == 0) null else dao.versionAt(recipe.id, recipe.version)?.createdAt
        if (recipe.version > 0 && publishedAt == null) return emptyList()
        val required = recipe.tools.lines().filter(String::isNotBlank).toSet()
        return dao.evidence(recipe.id).filter {
            if (recipe.state == "user_draft") it.state == "accepted" && isUserDraft(it)
            else it.state == "accepted" && !isUserDraft(it) && (publishedAt == null || it.createdAt > publishedAt) &&
                it.tools.lines().toSet().containsAll(required)
        }.distinctBy { it.runId }
    }

    suspend fun recordReviewTimeout(context: Context, source: SkillExperience): Boolean {
        val db = database(context)
        val dao = daoFor(db)
        return db.withTransaction {
            if (!source.awaitingReview || dao.experience(source.runId) != source) return@withTransaction false
            val retry = source.state == "queued"
            dao.update(if (retry) source.copy(state = "retry_timeout")
                else source.copy(state = "failed", digest = "", detail = "复盘超时，未更新 Skill"))
            retry
        }
    }

    suspend fun acceptProposal(context: Context, source: SkillExperience, proposal: SkillRecipe?) {
        val db = database(context); val dao = daoFor(db)
        if (source.digest.contains("user_workflow_correction_target")) {
            indexFor(context).listSkillsForManagement()
        }
        if (proposal != null && proposal.state == installed.INSTALLED_USER_STATE) {
            installed.acceptInstalledProposal(context, db, source, proposal)
            return
        }
        var draftParams: Triple<SkillRecipe?, String?, SkillRecipe>? = null
        var draftMetadata: JSONObject? = null
        var draftCorrectionTarget = ""
        db.withTransaction {
            // A restore, cancellation or another reviewer may have removed/replaced the source.
            if (dao.experience(source.runId) != source || !source.awaitingReview) return@withTransaction
            if (proposal == null) { dao.update(source.copy(digest = "", state = "ignored", detail = "一次性或证据不足")); return@withTransaction }
            require(proposal.scope == source.scope && SkillEvolutionPatch.tools(source.tools).containsAll(SkillEvolutionPatch.tools(proposal.tools)))
            SkillEvolutionPatch.validate(proposal, learned = !isUserDraft(source))
            val found = dao.recipe(proposal.id) ?: if (isUserDraft(source)) null else dao.recipes().firstOrNull {
                it.scope == proposal.scope && it.tools == proposal.tools && MemoryAutomationPolicy.equivalent(it.description, proposal.description)
            }
            val existing = if (found?.state == "merged") dao.recipe(found.revision) else found
            val metadata = runCatching { JSONObject(source.digest) }.getOrElse { JSONObject() }
            val correctionTarget = metadata.optString("user_workflow_correction_target")
            if (correctionTarget.isNotBlank()) {
                val published = existing?.let { dao.versionAt(it.id, it.version) }
                if (!matchesCorrectionBase(metadata, existing) || proposal.id != correctionTarget ||
                    published == null || !SkillEvolutionPatch.tools(published.tools).containsAll(SkillEvolutionPatch.tools(proposal.tools)) ||
                    !indexFor(context).enabledAtRevision(correctionTarget, existing!!.revision)) {
                    dao.update(source.copy(digest = "", state = "ignored", detail = "版本或工具范围已变更"))
                    return@withTransaction
                }
            }
            if (proposal.version > 0 || proposal.updatedAt == existing?.updatedAt) {
                if (existing?.updatedAt != proposal.updatedAt || existing.revision != proposal.revision) return@withTransaction
            }
            if (isUserDraft(source)) require(proposal.tools.isBlank())
            if (existing != null && (existing.scope != source.scope || existing.state == "locked" || isUserDraft(source))) {
                dao.update(source.copy(digest = "", state = "ignored", detail = "版本已锁定、范围冲突或来源重复"))
                return@withTransaction
            }
            if (existing?.state in setOf("rejected", "conflict", "paused")) {
                dao.update(source.copy(digest = "", state = "ignored", detail = "该能力已拒绝或存在冲突")); return@withTransaction
            }
            val id = existing?.id ?: proposal.id
            val candidate = proposal.copy(id = id, version = existing?.version ?: 0, revision = existing?.revision.orEmpty(),
                updatedAt = maxOf(System.currentTimeMillis(), (existing?.updatedAt ?: 0) + 1))
            val patchDigest = metadata.put("candidate_patch", SkillEvolutionPatch.proofKey(candidate)).toString()
            dao.update(source.copy(state = "accepted", recipeId = id, digest = patchDigest,
                detail = if (isUserDraft(source)) USER_DRAFT else if (correctionTarget.isNotBlank()) "用户纠正既有 Skill 流程" else "已验证工具：${source.tools.lines().joinToString(", ")}"))
            val evidence = evidenceForDraft(dao, candidate)
            val state = when {
                existing?.state == "paused" -> "paused"
                isUserDraft(source) -> "user_draft"
                exactPatchEvidence(candidate, evidence).size < MIN_EVIDENCE -> if (candidate.version > 0) "update_collecting" else "collecting"
                else -> reviewRecipe(candidate, evidence).let { if (candidate.version > 0) "update_$it" else it }
            }
            dao.save(candidate.copy(state = state))
            val publishedBody = if (existing != null && existing.version > 0) dao.versionAt(existing.id, existing.version)?.body else null
            draftParams = Triple(existing, publishedBody, candidate)
            draftMetadata = metadata
            draftCorrectionTarget = correctionTarget
        }
        val params = draftParams
        val meta = draftMetadata
        if (params != null && meta != null) {
            installed.proposeEvolutionDrafts(
                context, dao, source, meta, params.first, params.second, params.third, draftCorrectionTarget,
            )
        }
    }

    suspend fun pause(context: Context, id: String, expectedUpdatedAt: Long) {
        exclusive {
            val dao = recipes(context)
            val recipe = checkNotNull(dao.recipe(id)); check(recipe.updatedAt == expectedUpdatedAt) { "候选已更新，请重新查看" }
            if (recipe.version > 0) indexFor(context).setSkillEnabled(id, false)
            dao.save(recipe.copy(state = "paused", updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1)))
        }
    }

    suspend fun reject(context: Context, id: String, expectedUpdatedAt: Long) {
        val db = database(context); val dao = daoFor(db)
        db.withTransaction {
            val recipe = checkNotNull(dao.recipe(id)); check(recipe.updatedAt == expectedUpdatedAt) { "候选已更新，请重新查看" }
            require(recipe.version == 0) { "已发布的技能请先暂停" }
            dao.save(recipe.copy(state = "rejected", updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1)))
        }
    }

    suspend fun merge(context: Context, sourceId: String, targetId: String, expectedUpdatedAt: Long) {
        val db = database(context); val dao = daoFor(db)
        db.withTransaction {
            val source = checkNotNull(dao.recipe(sourceId)); val target = checkNotNull(dao.recipe(targetId))
            require(source.id != target.id && source.version == 0 && source.updatedAt == expectedUpdatedAt)
            require(source.state != "user_draft" && target.state != "user_draft") { "手动草稿不能合并为执行证据" }
            require(source.scope == target.scope && source.tools.lines().toSet() == target.tools.lines().toSet()) { "仅可合并同作用域、同工具范围的候选" }
            require(target.state !in setOf("rejected", "merged", "conflict", "locked"))
            dao.moveEvidence(source.id, target.id)
            val evidence = evidenceForDraft(dao, target)
            val enough = evidence.size >= MIN_EVIDENCE
            dao.save(target.copy(
                state = if (target.state == "paused") "paused" else (if (enough) reviewRecipe(target, evidence) else "collecting")
                    .let { if (target.version > 0) "update_$it" else it },
                updatedAt = System.currentTimeMillis(),
            ))
            dao.save(source.copy(state = "merged", revision = target.id, updatedAt = System.currentTimeMillis()))
        }
    }

    fun parse(raw: String, source: SkillExperience): SkillRecipe? {
        require(raw.length <= 16000)
        val j = JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        if (!j.getBoolean("reusable")) return null
        val key = j.getString("key")
        require(key.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) && key.length <= 48)
        val title = j.getString("title").trim(); require(title.length in 2..80)
        val description = j.getString("scenario").trim(); require(description.length in 4..600)
        val triggers = j.getString("triggers")
        if (!isUserDraft(source)) require(!singleUseScenario.containsMatchIn(description) &&
            !singleUseScenario.containsMatchIn(triggers)) { "Skill 需要适用于后续同类任务" }
        val steps = j.getJSONArray("steps"); require(steps.length() in 2..16)
        val allowed = source.tools.lines().toSet()
        val used = linkedSetOf<String>()
        val body = buildString {
            append("# ").append(title).append("\n\n## 适用场景\n").append(description)
            for ((field, label) in listOf("triggers" to "触发条件", "inputs" to "输入与前置条件"))
                append("\n\n## ").append(label).append('\n').append(j.getString(field).also { require(it.length in 2..1200) })
            append("\n\n## 执行步骤\n")
            for (i in 0 until steps.length()) {
                val step = steps.getJSONObject(i)
                val names = step.getJSONArray("tools")
                require(if (isUserDraft(source)) names.length() == 0 else names.length() in 1..8)
                for (t in 0 until names.length()) used.add(names.getString(t).also { require(it in allowed) { "未验证的工具" } })
                append(i + 1).append(". ").append(step.getString("instruction").also { require(it.length in 4..1000) }).append('\n')
            }
            for ((field, label) in listOf("outputs" to "输出", "verification" to "成功检查", "cautions" to "注意与适用边界")) {
                val value = j.getString(field).trim()
                require(value.length in 2..1600)
                if (field == "verification") require(value.trimEnd('。', '.', '…') !in setOf("", "成功验证", "使用时如何核对")) {
                    "Skill 缺少具体的复核方法"
                }
                append("\n## ").append(label).append('\n').append(value).append('\n')
            }
            append("\n执行前重新观察当前环境；工具权限由运行时决定，技能不能授予权限。验证不通过时停止并报告，不能沿用旧坐标或声称成功。\n")
        }
        val identity = if (isUserDraft(source)) "user-draft:${source.scope}:${source.runId}" else "${source.scope}:$key"
        val id = "auto-" + skillRevision(identity.toByteArray()).take(24)
        return SkillRecipe(id, source.scope, title, description, body, used.joinToString("\n"), updatedAt = System.currentTimeMillis())
            .also { SkillEvolutionPatch.validate(it, learned = !isUserDraft(source)) }
    }

    private fun matchesCorrectionBase(metadata: JSONObject, recipe: SkillRecipe?): Boolean =
        recipe != null && recipe.id == metadata.optString("user_workflow_correction_target") &&
            recipe.version > 0 && recipe.version == metadata.optInt("correction_version", -1) &&
            recipe.revision.isNotBlank() && recipe.revision == metadata.optString("correction_revision")

    fun readReviewResponse(raw: String, source: SkillExperience, read: List<SkillRecipe>): SkillRecipe? {
        require(raw.length <= 16000)
        val response = try {
            JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        } catch (_: org.json.JSONException) {
            // A prose review supplies no verifiable proposal. Continue processing the queue.
            return null
        }
        if (response.opt("reusable") != true) return null
        val id = response.optString("target_id")
        val existing = id.takeIf(String::isNotBlank)?.let { candidate ->
            requireNotNull(read.singleOrNull { it.id == candidate && it.scope == source.scope }) { "目标 Skill 未读取或范围不符" }
        }
        val correctionTarget = runCatching { JSONObject(source.digest).optString("user_workflow_correction_target") }.getOrDefault("")
        if (correctionTarget.isNotBlank()) {
            if (!matchesCorrectionBase(JSONObject(source.digest), existing) || response.optString("action") != "patch") return null
        }
        if (existing?.state == installed.INSTALLED_USER_STATE) {
            return if (response.optString("action") == "patch") {
                installed.parseInstalledPatch(raw, existing, source)
            } else null
        }
        if (response.optString("action") == "validate") {
            require(existing != null && existing.state in setOf("collecting", "update_collecting", "butler_approved", "update_butler_approved"))
            require(SkillEvolutionPatch.tools(source.tools).containsAll(SkillEvolutionPatch.tools(existing.tools))) { "本次未实际验证这些步骤" }
            return existing
        }
        val next = parse(raw, source) ?: return null
        return if (existing == null) next else {
            require(existing.state !in setOf("paused", "locked", "rejected", "merged", "conflict", "user_draft"))
            if (correctionTarget.isNotBlank() &&
                !SkillEvolutionPatch.tools(existing.tools).containsAll(SkillEvolutionPatch.tools(next.tools))) return null
            next.copy(id = existing.id, version = existing.version, revision = existing.revision, updatedAt = existing.updatedAt)
        }
    }

    suspend fun publish(context: Context, id: String, expectedUpdatedAt: Long, body: String): String = withContext(Dispatchers.IO) {
        exclusive {
            publishLocked(context, id, expectedUpdatedAt, body)
        }
    }

    /** Caller must hold NexoBackupOperations.exclusive and be on an I/O dispatcher. */
    suspend fun autoPublishApprovedLocked(
        context: Context,
        dao: SkillEvolutionDao,
    ) {
        if (!enabled(context) || !autoPublish(context)) return
        val candidates = dao.recipes().filter { it.state in setOf("butler_approved", "update_butler_approved", "user_draft") }
        for (candidate in candidates) {
            if (activeRuns() > 0 || !enabled(context) || !autoPublish(context)) break
            val sources = evidenceForDraft(dao, candidate)
            val ready = if (candidate.state == "user_draft") sources.any(::isUserDraft) else
                exactPatchEvidence(candidate, sources).size >= MIN_EVIDENCE
            if (!ready || !mayAutoPublish(dao, candidate)) continue
            try {
                val result = publishLocked(context, candidate.id, candidate.updatedAt, candidate.body, automatic = true)
                recordNotice(context, "已自动发布《${candidate.title}》· $result")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                recordNotice(context, "《${candidate.title}》已验证，但自动发布未完成：${failure.message ?: "未知错误"}")
            }
        }
    }

    private fun exactPatchEvidence(recipe: SkillRecipe, evidence: List<SkillExperience>): List<SkillExperience> {
        val proof = SkillEvolutionPatch.proofKey(recipe)
        return evidence.filter { runCatching { JSONObject(it.digest).optString("candidate_patch") == proof }.getOrDefault(false) }
    }

    private suspend fun mayAutoPublish(dao: SkillEvolutionDao, recipe: SkillRecipe): Boolean {
        if (dao.rejectedPatch(recipe.id, SkillEvolutionPatch.contentKey(recipe))) return false
        if (recipe.version == 0) return true
        val active = dao.versionAt(recipe.id, recipe.version) ?: return false
        val old = recipe.copy(title = active.title, description = active.description, body = active.body, tools = active.tools)
        return SkillEvolutionPatch.contentKey(old) != SkillEvolutionPatch.contentKey(recipe) &&
            SkillEvolutionPatch.tools(active.tools).containsAll(SkillEvolutionPatch.tools(recipe.tools))
    }

    /** Passive canary review runs off the foreground path. It never executes or replays the Skill. */
    suspend fun reviewCanariesLocked(context: Context, dao: SkillEvolutionDao) {
        if (!enabled(context) || activeRuns() > 0) return
        for (recipe in dao.canaryCandidates()) {
            if (!enabled(context) || activeRuns() > 0) return
            val receipts = dao.canaryResults(recipe.id, "v:${recipe.version}", recipe.revision, SkillCanaryPolicy.SAMPLE_SIZE)
            // A success breaks the early failure streak; partial/cancelled runs never become samples.
            if (!SkillCanaryPolicy.regressed(receipts.map { it.state == "used_success" })) continue
            val current = dao.versionAt(recipe.id, recipe.version) ?: continue
            val prior = dao.versionAt(recipe.id, recipe.version - 1)?.takeIf { old ->
                SkillEvolutionPatch.tools(current.tools).containsAll(SkillEvolutionPatch.tools(old.tools)) &&
                    dao.versionSuccessCount(recipe.id, "v:${old.version}") >= MIN_ROLLBACK_BASELINE_SUCCESSES &&
                    !dao.rejectedPatch(recipe.id, SkillEvolutionPatch.contentKey(recipe.copy(title = old.title,
                        description = old.description, body = old.body, tools = old.tools)))
            }
            val failedPatch = SkillEvolutionPatch.contentKey(recipe.copy(title = current.title,
                description = current.description, body = current.body, tools = current.tools))
            val rejection = SkillExperience("canary:${recipe.id}:${recipe.version}", recipe.scope, failedPatch, "",
                System.currentTimeMillis(), "canary_rejected", recipe.id, "试用期多次明确失败，不再自动发布同一补丁")
            try {
                if (prior != null) {
                    publishLocked(context, recipe.id, recipe.updatedAt, "", prior.version,
                        automatic = true, canaryRejection = rejection)
                    recordNotice(context, "《${current.title}》试用多次失败，已恢复可用版本 v${prior.version}")
                } else {
                    val db = database(context)
                    val index = indexFor(context)
                    val paused = if (enabled(context) && activeRuns() == 0 &&
                        dao.recipe(recipe.id) == recipe &&
                        index.setEnabledForRevision(recipe.id, recipe.revision, true, false)
                    ) {
                        db.withTransaction {
                            if (dao.recipe(recipe.id) != recipe) return@withTransaction false
                            dao.insert(rejection)
                            dao.save(recipe.copy(state = "paused", updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1)))
                            true
                        }
                    } else false
                    if (paused) recordNotice(context, "《${current.title}》试用多次失败，且没有可安全恢复的版本，已暂停")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // Revision conflicts and pending installs must leave the owner's copy intact.
                android.util.Log.w("SkillEvolution", "Canary review deferred: " + failure.javaClass.simpleName)
            }
        }
    }

    suspend fun setLocked(context: Context, id: String, expectedUpdatedAt: Long, locked: Boolean): String =
        withContext(Dispatchers.IO) {
            exclusive {
                journal.recover(context)
                val db = database(context)
                val dao = daoFor(db)
                db.withTransaction {
                    val recipe = checkNotNull(dao.recipe(id))
                    require(recipe.updatedAt == expectedUpdatedAt && recipe.state in setOf("active", "locked")) { "版本已变化，请重新打开" }
                    dao.save(recipe.copy(state = if (locked) "locked" else "active",
                        updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1)))
                    if (locked) "已锁定当前版本" else "已解锁，可继续积累更新证据"
                }
            }
        }

    suspend fun restoreVersion(context: Context, id: String, expectedUpdatedAt: Long, version: Int): String =
        withContext(Dispatchers.IO) {
            exclusive {
                publishLocked(context, id, expectedUpdatedAt, "", version)
            }
        }

    fun canEditPublishedBody(recipe: SkillRecipe): Boolean = recipe.version > 0 && recipe.state in setOf(
        "active", "locked", "update_collecting", "update_review", "update_butler_approved", "update_rejected",
    )

    /** Explicit owner edits use the current published metadata and keep the existing tool boundary. */
    suspend fun editPublishedBody(context: Context, id: String, expectedUpdatedAt: Long, body: String): String =
        withContext(Dispatchers.IO) {
            exclusive {
                publishLocked(context, id, expectedUpdatedAt, body, ownerEdit = true)
            }
        }

    private suspend fun publishLocked(context: Context, id: String, expectedUpdatedAt: Long, body: String,
        restoreVersion: Int? = null,
        automatic: Boolean = false,
        canaryRejection: SkillExperience? = null,
        ownerEdit: Boolean = false,
    ): String {
        journal.recover(context)
        val db = database(context); val dao = daoFor(db)
        val recipe = checkNotNull(dao.recipe(id))
        require(recipe.updatedAt == expectedUpdatedAt) { "候选已更新，请重新查看" }
        require(recipe.state !in setOf("rejected", "merged", "conflict")) { "当前状态不允许发布" }
        val target = restoreVersion?.let { requested ->
            require(requested in 1 until recipe.version && recipe.state != "paused") { "只能恢复已发布的较早版本" }
            checkNotNull(dao.versionAt(id, requested)) { "旧版本不存在" }
        }
        if (automatic) {
            require(enabled(context) && activeRuns() == 0 && recipe.state !in setOf("paused", "locked"))
            if (target == null) require(autoPublish(context) && mayAutoPublish(dao, recipe)) { "当前不满足自动发布条件" }
            else {
                val current = checkNotNull(dao.versionAt(id, recipe.version))
                require(canaryRejection != null && target.version == current.version - 1 &&
                    SkillEvolutionPatch.tools(current.tools).containsAll(SkillEvolutionPatch.tools(target.tools)))
            }
        }
        val published = if (ownerEdit) {
            require(canEditPublishedBody(recipe)) { "当前版本不可编辑" }
            checkNotNull(dao.versionAt(id, recipe.version)) { "未找到已发布版本" }
        } else null
        val baseline = target ?: published
        val nextBody = target?.body ?: body
        val candidate = recipe.copy(body = nextBody, title = baseline?.title ?: recipe.title,
            description = baseline?.description ?: recipe.description, tools = baseline?.tools ?: recipe.tools)
        SkillEvolutionPatch.validate(candidate, learned = if (baseline != null) baseline.tools.isNotBlank() else recipe.state != "user_draft")
        var evidence = if (target == null && !ownerEdit) evidenceForDraft(dao, recipe) else emptyList()
        if (target == null && !ownerEdit) {
            if (automatic && recipe.state != "user_draft") {
                SkillEvolutionPatch.validateAutomatic(candidate)
                evidence = exactPatchEvidence(candidate, evidence)
            }
            require(recipe.state != "locked" && evidence.size >= evidenceRequired(recipe)) { "Skill 已锁定或缺少符合条件的来源" }
            require(reviewRecipe(candidate, evidence) == "butler_approved") { "Skill 未通过发布检查" }
        }
        val next = candidate.copy(state = if (ownerEdit || recipe.state == "locked") "locked" else "active",
            version = recipe.version + 1, updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1,
                evidence.maxOfOrNull { it.createdAt + 1 } ?: 0))
        val origin = when {
            canaryRejection != null && target != null -> "试用回滚到已验证版本 v${target.version}"
            target != null -> "用户恢复已发布版本 v${target.version}"
            ownerEdit -> "用户手动编辑，已锁定"
            recipe.state == "user_draft" -> "用户要求生成，未验证工具"
            else -> "独立任务证据：${evidence.size}"
        }
        val args = JSONObject().put("action", if (recipe.version == 0) "create" else "update")
            .put("skillId", id).put("description", next.description).put("bodyMarkdown",
                "${next.body}\n\n## 来源\n作用域：${recipe.scope}\n$origin；版本：${next.version}\n" +
                    evidence.take(20).joinToString("\n") { "- run:${it.runId}" })
        if (recipe.version > 0) args.put("expectedRevision", recipe.revision)
        // Run filesystem/SkillRegistryStore authoring outside NexoCoreDatabase.withTransaction to avoid
        // re-entering Room's single-threaded TransactionExecutor via SkillRegistryStore.write().
        val result = authoringFor(context).manage(args, requireEnabledOnUpdate = automatic, markdownOnly = automatic, beforeInstall = { revision ->
            // An exact expected digest prevents crash recovery from adopting a hand-edited file
            // with matching body but different metadata/tool declarations.
            journal.prepare(context, recipe, next.body, args.getString("bodyMarkdown"), next,
                expectedRevision = revision, enableOnCommit = target == null && !ownerEdit, canaryRejection = canaryRejection)
        }, isCancelled = {
            automatic && (!enabled(context) || activeRuns() > 0 || target == null && !autoPublish(context))
        })
        if (!result.optBoolean("ok")) {
            if (!result.optBoolean("recoveryRequired")) journal.clear(context)
            error(result.optString("message", "提交失败"))
        }
        val publishedAt = maxOf(next.updatedAt, System.currentTimeMillis())
        val committed = next.copy(revision = result.getString("revision"), updatedAt = publishedAt)
        val summary = db.withTransaction {
            dao.version(SkillRecipeVersion(id, next.version, next.title, next.description, next.body, next.tools, publishedAt))
            dao.save(committed)
            if (canaryRejection != null) dao.insert(canaryRejection)
            when {
                target != null -> "已恢复 v${target.version}，保存为 v${next.version}"
                ownerEdit -> "已保存 v${next.version}，并锁定自动更新"
                else -> "已启用 v${next.version}，下次任务可调用"
            }
        }
        drafts.recordPublishedRecipeSnapshot(
            context = context,
            recipe = committed,
            evidenceRunId = target?.let { "rollback:v${it.version}" } ?: evidence.firstOrNull()?.runId,
        )
        journal.recover(context)
        return summary
    }

    internal suspend fun applyEvolutionBody(context: Context, id: String, body: String, originNote: String, expected: SkillRecipe): SkillRecipe =
        withContext(Dispatchers.IO) {
            exclusive {
                journal.recover(context)
                val db = database(context); val dao = daoFor(db)
                val recipe = checkNotNull(dao.recipe(id)) { "未找到目标自学 Skill" }
                require(recipe == expected) { "候选已更新，请重新查看" }
                require(recipe.version > 0 && recipe.state !in setOf("rejected", "merged", "conflict")) { "当前状态不允许更新" }
                val baseline = dao.versionAt(id, recipe.version)
                val next = recipe.copy(
                    body = body.trim(),
                    title = baseline?.title ?: recipe.title,
                    description = baseline?.description ?: recipe.description,
                    tools = baseline?.tools ?: recipe.tools,
                    version = recipe.version + 1,
                    updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1),
                )
                SkillEvolutionPatch.validate(next, learned = next.tools.isNotBlank())
                val args = JSONObject().put("action", "update").put("skillId", id)
                    .put("description", next.description)
                    .put("bodyMarkdown", "${next.body}\n\n## 来源\n作用域：${recipe.scope}\n$originNote；版本：${next.version}")
                    .put("expectedRevision", recipe.revision)
                val result = authoringFor(context).manage(args, markdownOnly = true, beforeInstall = { rev ->
                    journal.prepare(context, recipe, next.body, args.getString("bodyMarkdown"), next,
                        expectedRevision = rev, enableOnCommit = false)
                })
                if (!result.optBoolean("ok")) {
                    if (!result.optBoolean("recoveryRequired")) journal.clear(context)
                    error(result.optString("message", "提交失败"))
                }
                val publishedAt = maxOf(next.updatedAt, System.currentTimeMillis())
                val committed = next.copy(revision = result.getString("revision"), updatedAt = publishedAt)
                db.withTransaction {
                    dao.version(SkillRecipeVersion(id, committed.version, committed.title, committed.description, committed.body, committed.tools, publishedAt))
                    dao.save(committed)
                }
                journal.recover(context)
                committed
            }
        }

    internal suspend fun applyUnpublishedRecipeBody(context: Context, id: String, body: String, expected: SkillRecipe): SkillRecipe =
        withContext(Dispatchers.IO) {
            val db = database(context); val dao = daoFor(db)
            db.withTransaction {
                val recipe = checkNotNull(dao.recipe(id)) { "未找到目标草稿" }
                require(recipe == expected && recipe.version == 0) { "候选已更新，请重新查看" }
                val updated = recipe.copy(body = body.trim(), updatedAt = maxOf(System.currentTimeMillis(), recipe.updatedAt + 1))
                dao.save(updated)
                updated
            }
        }

    fun pendingDiffDrafts(context: Context, skillId: String? = null): List<SkillEvolutionDiffDraft> =
        drafts.listPendingDrafts(context, skillId)

    suspend fun immutableVersions(context: Context, skillId: String): List<SkillImmutableVersion> =
        drafts.listVersions(context, skillId)

    suspend fun adoptDiffDraft(context: Context, draftId: String): SkillEvolutionMutationResult =
        drafts.adoptDraft(context, draftId)

    fun dismissDiffDraft(context: Context, draftId: String): SkillEvolutionMutationResult =
        drafts.dismissDraft(context, draftId)

    suspend fun rollbackImmutableVersion(context: Context, skillId: String, targetVersion: Int): SkillEvolutionMutationResult =
        drafts.rollbackToVersion(context, skillId, targetVersion)

}

private fun SkillEvolutionService<*>.reviewRecipe(recipe: SkillRecipe, evidence: List<SkillExperience>): String {
    val summary = evidence.take(20).joinToString("\n") {
        if (isUserDraft(it)) "用户明确要求整理此用途为文字指引" else it.detail.ifBlank { it.state }
    }
    val decision = SedimentReviewPolicy.reviewLearning(
        kind = LearningKind.PROCEDURE,
        title = recipe.title,
        content = recipe.body,
        evidence = summary,
        sourceRef = "run:${recipe.id}",
        confidence = 0.86,
        hasConflict = false,
    )
    return if (decision.approved) "butler_approved" else "rejected"
}
