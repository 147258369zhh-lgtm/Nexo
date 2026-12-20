package io.github.mangi.nexo.agent.skill

import android.content.Context
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.memory.sanitizeMemoryForStorage
import io.github.mangi.nexo.agent.runtime.AgentEvent
import kotlinx.coroutines.CancellationException
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDraftStatus
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionEvidence
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class SkillEvolutionClassification(
    val triggerKind: SkillEvolutionTriggerKind,
    val errorCodes: List<String> = emptyList(),
    val correctionExcerpt: String = "",
    val verifiedTools: List<String> = emptyList(),
)

data class SkillEvolutionMutationResult(
    val ok: Boolean,
    val skillId: String = "",
    val version: Int = 0,
    val contentSha256: String = "",
    val message: String = "",
    val errorCode: String? = null,
    val archivedVersion: SkillImmutableVersion? = null,
)

data class SkillEvolutionOverviewItem(
    val skillId: String,
    val title: String,
    val description: String,
    val source: String,
    val enabled: Boolean,
    val latestVersion: Int,
    val pendingDraftCount: Int,
    val versions: List<SkillImmutableVersion>,
)

/**
 * Evidence-gated Skill self-evolution and immutable-history rollback engine.
 * Smooth first-try runs return [SkillEvolutionTriggerKind.NONE] (zero speculative drafts);
 * proposals await explicit one-tap adoption and every mutation preserves a SHA-256 immutable chain.
 */
open class SkillDraftEngine(private val service: SkillEvolutionService<*>) {
    private enum class RecoveryDomain { FILE_READ, TERMINAL, BROWSER, PLUGIN, GUI_STALE }

    private enum class TargetKind { PUBLISHED_RECIPE, INSTALLED_USER_SKILL, DRAFT_RECIPE }

    private data class LiveSkillTarget(
        val kind: TargetKind,
        val skillId: String,
        val title: String,
        val description: String,
        val body: String,
        val tools: List<String>,
        val writable: Boolean = true,
        val installedRevision: String = "",
        val recipe: SkillRecipe? = null,
    )

    private val fileReadTools = setOf("read_file", "stat_file", "list_directory", "glob_files", "grep_files")
    private val guiActionTools = setOf("tap", "tap_area", "tap_element", "long_press", "long_press_element", "scroll_element")
    private val blockedFailureCodes = setOf(
        "PERMISSION_DENIED", "POLICY_DENIED", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY",
        "WAITING_FOR_APPROVAL", "CANCELLED", "USER_CANCELLED",
        "ACCESSIBILITY_DISCONNECTED", "MODEL_TIMEOUT", "RUN_BUDGET_EXCEEDED_DURATION", "BACKUP_IN_PROGRESS",
    )
    private val correctionSignal = Regex(
        """(?i)(以后|今后|下次|流程改|步骤改|以后不要|以后先|下次记得|改为|改成|应该先|纠正|修正技能|修改技能|更新技能|from now on|next time|going forward|change the workflow|update the skill|fix the skill|correct the skill|instead of|always check)""",
    )
    private val envelopePattern = Regex(
        """(?i)</?(?:selected_skill|skill_instructions)(?:\s[^<>]*)?>|\[/?INST]|<\|[^\r\n]{1,64}\|>""",
    )

    /**
     * Strict Evidence Gate:
     * - [SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION]: trusted user turn correcting an active skill.
     * - [SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR]: tool failed across `read_file`/`terminal`/
     *   `browser_use`/`plugin`/GUI `STALE_CONTENT` and later recovered cleanly with no unresolved failures.
     * - [SkillEvolutionTriggerKind.NONE]: smooth first-try runs, unrecovered failures, or ambiguous runs.
     */
    fun classifyTrigger(
        events: List<AgentEvent>,
        prompt: String = "",
        trustedUserTurn: Boolean = false,
        activeSkillIds: List<String> = emptyList(),
    ): SkillEvolutionClassification {
        val inFlight = mutableMapOf<Pair<Int, String>, AgentEvent.ToolStarted>()
        val seen = mutableSetOf<Pair<Int, String>>()
        val failedDomains = linkedMapOf<RecoveryDomain, MutableList<String>>()
        val failedRounds = mutableMapOf<RecoveryDomain, Int>()
        val recoveredCodes = linkedSetOf<String>()
        val verifiedTools = linkedSetOf<String>()
        var pendingGuiDisplay: Int? = null
        var guiObservationRound: Int? = null
        var hasUnrecoverable = false
        var hasAmbiguous = false

        for (event in events) {
            when (event) {
                is AgentEvent.ToolStarted -> {
                    val key = event.round to event.toolCallId
                    if (!seen.add(key)) hasAmbiguous = true
                    inFlight[key] = event
                }
                is AgentEvent.ToolFinished -> {
                    val started = inFlight.remove(event.round to event.toolCallId)
                    if (started?.name != event.name || event.effectUnknown || event.success == null) {
                        hasAmbiguous = true
                        continue
                    }
                    val tool = event.name
                    if (event.success == true) {
                        if (!isControlOrMetaTool(tool)) verifiedTools.add(tool)
                        if (RecoveryDomain.GUI_STALE in failedDomains) {
                            val sameDisplay = pendingGuiDisplay != null &&
                                event.verifiedGuiDisplay == pendingGuiDisplay
                            if (tool == "observe_screen" && sameDisplay &&
                                event.round > failedRounds.getValue(RecoveryDomain.GUI_STALE)) {
                                guiObservationRound = event.round
                            } else if (tool in guiActionTools && sameDisplay &&
                                event.round > (guiObservationRound ?: Int.MAX_VALUE)) {
                                failedDomains.remove(RecoveryDomain.GUI_STALE)?.let(recoveredCodes::addAll)
                                pendingGuiDisplay = null
                                guiObservationRound = null
                            }
                        }
                        val domain = recoveryDomainForSuccess(tool)
                        if (domain != null && domain in failedDomains) {
                            val failRound = failedRounds[domain] ?: 0
                            if (event.round > failRound) {
                                failedDomains.remove(domain)?.let(recoveredCodes::addAll)
                            }
                        }
                    } else {
                        val code = event.failureCode?.trim().orEmpty()
                        val domain = if (code in blockedFailureCodes) null else recoveryDomainForFailure(tool, code)
                        if (domain == null) {
                            hasUnrecoverable = true
                            continue
                        }
                        failedDomains.getOrPut(domain) { mutableListOf() }.add(code.ifBlank { "${domain.name}_ERROR" })
                        failedRounds[domain] = event.round
                        if (domain == RecoveryDomain.GUI_STALE) {
                            pendingGuiDisplay = event.verifiedGuiDisplay
                            guiObservationRound = null
                        }
                    }
                }
                else -> Unit
            }
        }

        val cleanPrompt = prompt.trim()
        if (
            trustedUserTurn &&
            activeSkillIds.any(String::isNotBlank) &&
            cleanPrompt.isNotEmpty() &&
            correctionSignal.containsMatchIn(cleanPrompt) &&
            MemoryAutomationPolicy.allowed(cleanPrompt) &&
            !MemoryAutomationPolicy.sensitive(cleanPrompt)
        ) {
            val excerpt = sanitizeMemoryForStorage(cleanPrompt, 240).ifBlank { "用户明确要求修正技能步骤" }
            return SkillEvolutionClassification(
                triggerKind = SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION,
                errorCodes = recoveredCodes.toList(),
                correctionExcerpt = excerpt,
                verifiedTools = verifiedTools.toList(),
            )
        }
        if (!hasUnrecoverable && !hasAmbiguous && inFlight.isEmpty() && failedDomains.isEmpty() && recoveredCodes.isNotEmpty()) {
            return SkillEvolutionClassification(
                triggerKind = SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR,
                errorCodes = recoveredCodes.toList(),
                verifiedTools = verifiedTools.toList(),
            )
        }
        return SkillEvolutionClassification(SkillEvolutionTriggerKind.NONE, verifiedTools = verifiedTools.toList())
    }

    fun proposeDiffDraftFromRun(
        context: Context, runId: String, skillId: String, title: String, oldBody: String, proposedBody: String,
        events: List<AgentEvent>, prompt: String = "", trustedUserTurn: Boolean = false,
        activeSkillIds: List<String> = listOf(skillId), summary: String = "", baseVersion: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SkillEvolutionDiffDraft? {
        val c = classifyTrigger(events, prompt, trustedUserTurn, activeSkillIds)
        if (!c.triggerKind.allowsEvolution) return null
        val evidence = SkillEvolutionEvidence(
            runId, skillId, c.triggerKind, c.errorCodes, c.correctionExcerpt, c.verifiedTools, nowMs.coerceAtLeast(0L),
        )
        return proposeDiffDraft(context, skillId, title, oldBody, proposedBody, evidence, summary, baseVersion, nowMs)
    }

    /** Builds and saves a verified [SkillEvolutionDiffDraft] when `triggerKind != NONE` and diff is non-empty. */
    fun proposeDiffDraft(
        context: Context, skillId: String, title: String, oldBody: String, proposedBody: String,
        evidence: SkillEvolutionEvidence, summary: String = "", baseVersion: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SkillEvolutionDiffDraft? {
        if (!evidence.triggerKind.allowsEvolution || skillId.isBlank() || evidence.skillId != skillId) return null
        val cleanOld = oldBody.trim()
        val cleanProposed = proposedBody.trim()
        if (!isSafeSkillBody(cleanProposed)) return null
        val diff = SkillDiffEngine.diff(cleanOld, cleanProposed) ?: return null
        val store = SkillEvolutionHistoryStore(context)
        val resolvedBase = (baseVersion ?: store.latestVersion(skillId)?.version ?: 1).coerceAtLeast(0)
        return store.saveDraft(
            SkillEvolutionDiffDraft(
                draftId = "draft-" + UUID.randomUUID().toString().lowercase().take(12),
                skillId = skillId, baseVersion = resolvedBase, title = title.trim().ifBlank { skillId },
                evidence = evidence, oldBody = cleanOld, proposedBody = cleanProposed,
                hunks = diff.hunks, addedLines = diff.addedLines, removedLines = diff.removedLines,
                summary = summary.trim().ifBlank { defaultSummary(evidence, diff.addedLines, diff.removedLines) },
                createdAtMs = nowMs.coerceAtLeast(0L), status = SkillEvolutionDraftStatus.PENDING,
            ),
        )
    }

    /** One-tap adoption: archives current body if missing, atomically writes v+1, records SHA-256 chain. */
    suspend fun adoptDraft(context: Context, draftId: String): SkillEvolutionMutationResult = withContext(Dispatchers.IO) {
        val store = SkillEvolutionHistoryStore(context)
        val draft = store.getDraft(draftId) ?: return@withContext fail("DRAFT_NOT_FOUND", "未找到变更草稿：$draftId")
        if (draft.status != SkillEvolutionDraftStatus.PENDING) {
            return@withContext fail("DRAFT_NOT_PENDING", "该变更草稿已处理（${draft.status.wireValue}）", draft.skillId)
        }
        val proposedBody = draft.proposedBody.trim()
        if (!isSafeSkillBody(proposedBody)) return@withContext fail("UNSAFE_BODY", "变更正文包含不允许的标记或敏感信息，已拒绝采纳", draft.skillId)

        ensureRecipeHistorySeeded(context, store, draft.skillId)
        val target = resolveLiveSkillTarget(context, draft.skillId)
            ?: return@withContext fail("SKILL_NOT_FOUND", "未找到目标 Skill：${draft.skillId}", draft.skillId)
        if (!target.writable) return@withContext fail("SKILL_NOT_WRITABLE", "内置技能不允许直接覆盖", draft.skillId)
        val liveBody = target.body.trim()
        if (SkillDiffEngine.normalizeNewlines(liveBody) == SkillDiffEngine.normalizeNewlines(proposedBody)) {
            return@withContext fail("NO_OP_DIFF", "目标 Skill 已与提案内容一致，无需重复写入", draft.skillId)
        }
        if (SkillDiffEngine.normalizeNewlines(liveBody) != SkillDiffEngine.normalizeNewlines(draft.oldBody.trim())) {
            return@withContext fail("SKILL_REVISION_CONFLICT", "技能已变化，请重新 skills_read", draft.skillId)
        }
        val baseline = ensureLiveBaselineArchived(store, target, liveBody)
        val originNote = when (draft.evidence.triggerKind) {
            SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR -> "错误恢复后一键采纳（${draft.evidence.errorCodes.joinToString(",")} · run:${draft.evidence.runId}）"
            SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION -> "用户明确纠正后一键采纳（run:${draft.evidence.runId}）"
            SkillEvolutionTriggerKind.NONE -> "一键采纳变更"
        }
        writeTargetBody(context, target, proposedBody, originNote)?.let { return@withContext it }
        val archived = store.appendVersion(
            skillId = draft.skillId, title = draft.title.ifBlank { target.title }, description = target.description,
            body = proposedBody, tools = (target.tools + draft.evidence.verifiedTools).distinct(),
            parentVersion = baseline.version, triggerKind = draft.evidence.triggerKind, evidenceRunId = draft.evidence.runId,
        )
        store.updateDraftStatus(draft.draftId, SkillEvolutionDraftStatus.ADOPTED)
        SkillEvolutionMutationResult(true, draft.skillId, archived.version, archived.contentSha256, "已采纳变更，保存为 v${archived.version}", archivedVersion = archived)
    }

    /** Marks a pending Diff draft as [SkillEvolutionDraftStatus.DISMISSED]. */
    fun dismissDraft(context: Context, draftId: String): SkillEvolutionMutationResult {
        val store = SkillEvolutionHistoryStore(context)
        val draft = store.getDraft(draftId) ?: return fail("DRAFT_NOT_FOUND", "未找到变更草稿：$draftId")
        if (draft.status != SkillEvolutionDraftStatus.PENDING) {
            return fail("DRAFT_NOT_PENDING", "草稿已处于 ${draft.status.wireValue} 状态", draft.skillId)
        }
        store.updateDraftStatus(draftId, SkillEvolutionDraftStatus.DISMISSED)
        return SkillEvolutionMutationResult(ok = true, skillId = draft.skillId, message = "已忽略该变更提案")
    }

    /** One-tap rollback to ANY SHA-256 verified prior immutable version, saved as a new monotonic version. */
    suspend fun rollbackToVersion(context: Context, skillId: String, targetVersion: Int): SkillEvolutionMutationResult = withContext(Dispatchers.IO) {
        if (skillId.isBlank() || targetVersion < 1) return@withContext fail("INVALID_ARGUMENT", "请指定有效的 Skill ID 与目标版本号", skillId)
        val store = SkillEvolutionHistoryStore(context)
        ensureRecipeHistorySeeded(context, store, skillId)
        val snapshot = try {
            store.getVerifiedVersion(skillId, targetVersion)
        } catch (integrity: IllegalStateException) {
            return@withContext fail("VERSION_CHECKSUM_MISMATCH", integrity.message ?: "历史版本校验失败", skillId)
        } ?: return@withContext fail("VERSION_NOT_FOUND", "未找到 $skillId 的不可变历史版本 v$targetVersion", skillId)

        val target = resolveLiveSkillTarget(context, skillId)
            ?: return@withContext fail("SKILL_NOT_FOUND", "未找到目标 Skill：$skillId", skillId)
        if (!target.writable) return@withContext fail("SKILL_NOT_WRITABLE", "内置技能不允许直接覆盖", skillId)

        val parent = ensureLiveBaselineArchived(store, target, target.body.trim())
        writeTargetBody(context, target, snapshot.body, "一键回滚至不可变版本 v${snapshot.version}")?.let { return@withContext it }
        val restored = store.appendVersion(
            skillId = skillId, title = snapshot.title, description = snapshot.description.ifBlank { target.description },
            body = snapshot.body, tools = snapshot.tools.ifEmpty { target.tools }, parentVersion = parent.version,
            triggerKind = SkillEvolutionTriggerKind.NONE, evidenceRunId = "rollback:v${snapshot.version}",
        )
        SkillEvolutionMutationResult(true, skillId, restored.version, restored.contentSha256, "已一键回滚至 v${snapshot.version}，保存为 v${restored.version}", archivedVersion = restored)
    }

    fun listPendingDrafts(context: Context, skillId: String? = null): List<SkillEvolutionDiffDraft> =
        SkillEvolutionHistoryStore(context).listDrafts(skillId = skillId, status = SkillEvolutionDraftStatus.PENDING)

    fun listDrafts(context: Context, skillId: String? = null, status: SkillEvolutionDraftStatus? = null): List<SkillEvolutionDiffDraft> =
        SkillEvolutionHistoryStore(context).listDrafts(skillId = skillId, status = status)

    suspend fun listVersions(context: Context, skillId: String): List<SkillImmutableVersion> = withContext(Dispatchers.IO) {
        val store = SkillEvolutionHistoryStore(context)
        ensureRecipeHistorySeeded(context, store, skillId)
        store.listVersions(skillId)
    }

    fun listVersionsBlocking(context: Context, skillId: String): List<SkillImmutableVersion> =
        SkillEvolutionHistoryStore(context).listVersions(skillId)

    internal fun recordPublishedRecipeSnapshot(
        context: Context, recipe: SkillRecipe,
        triggerKind: SkillEvolutionTriggerKind = SkillEvolutionTriggerKind.NONE,
        evidenceRunId: String? = null,
    ) {
        val store = SkillEvolutionHistoryStore(context)
        val cleanBody = recipe.body.trim()
        val latest = store.latestVersion(recipe.id)
        if (latest != null && latest.contentSha256 == store.computeContentSha256(cleanBody) && latest.version >= recipe.version) return
        runCatching {
            store.appendVersion(
                skillId = recipe.id, title = recipe.title, description = recipe.description, body = cleanBody,
                tools = SkillEvolutionPatch.tools(recipe.tools).sorted(), parentVersion = latest?.version,
                triggerKind = triggerKind, evidenceRunId = evidenceRunId, createdAtMs = recipe.updatedAt.coerceAtLeast(0L),
            )
        }
    }

    suspend fun listTrackedSkills(context: Context, query: String = ""): List<SkillEvolutionOverviewItem> =
        withContext(Dispatchers.IO) {
            val store = SkillEvolutionHistoryStore(context)
            val installed = runCatching { service.indexFor(context).listSkillsForManagement().filter { it.installed } }
                .getOrDefault(emptyList())
            val recipes = service.recipes(context).recipes()
            val pendingBySkill = store.listDrafts(status = SkillEvolutionDraftStatus.PENDING).groupBy { it.skillId }
            val byId = linkedMapOf<String, SkillEvolutionOverviewItem>()

            installed.forEach { e ->
                val versions = store.listVersions(e.id)
                byId[e.id] = SkillEvolutionOverviewItem(
                    e.id, e.name, e.description, e.source, e.enabled,
                    versions.firstOrNull()?.version ?: 0, pendingBySkill[e.id]?.size ?: 0, versions,
                )
            }
            recipes.forEach { r ->
                ensureRecipeHistorySeeded(context, store, r.id)
                val versions = store.listVersions(r.id)
                val prev = byId[r.id]
                byId[r.id] = SkillEvolutionOverviewItem(
                    r.id, r.title.ifBlank { prev?.title ?: r.id }, r.description.ifBlank { prev?.description.orEmpty() },
                    prev?.source ?: "recipe", prev?.enabled ?: (r.state == "active" || r.state == "locked"),
                    maxOf(versions.firstOrNull()?.version ?: 0, r.version), pendingBySkill[r.id]?.size ?: 0, versions,
                )
            }
            store.listVersionedSkillIds().filterNot(byId::containsKey).forEach { id ->
                val versions = store.listVersions(id)
                val head = versions.firstOrNull() ?: return@forEach
                byId[id] = SkillEvolutionOverviewItem(
                    id, head.title, head.description, "archive", false,
                    head.version, pendingBySkill[id]?.size ?: 0, versions,
                )
            }
            val needle = query.trim().lowercase()
            byId.values
                .filter { needle.isBlank() || it.skillId.lowercase().contains(needle) || it.title.lowercase().contains(needle) || it.description.lowercase().contains(needle) }
                .sortedWith(compareByDescending<SkillEvolutionOverviewItem> { it.pendingDraftCount }.thenBy { it.skillId })
        }

    private suspend fun ensureRecipeHistorySeeded(context: Context, store: SkillEvolutionHistoryStore, skillId: String) {
        if (store.hasVersions(skillId)) return
        val versions = service.recipes(context).versions(skillId).sortedBy { it.version }
        var parent: Int? = null
        for (v in versions) {
            parent = store.appendVersion(
                skillId = skillId, title = v.title, description = v.description, body = v.body.trim(),
                tools = SkillEvolutionPatch.tools(v.tools).sorted(), parentVersion = parent,
                triggerKind = SkillEvolutionTriggerKind.NONE, evidenceRunId = "recipe-v${v.version}",
                createdAtMs = v.createdAt.coerceAtLeast(0L),
            ).version
        }
    }

    private suspend fun resolveLiveSkillTarget(context: Context, skillId: String): LiveSkillTarget? {
        // A failed recipe lookup must never send a managed skill down the ordinary install path.
        val recipe = service.recipes(context).recipe(skillId)
        if (recipe != null && recipe.version > 0) {
            val published = service.runtimeRecipe(context, skillId) ?: return null
            return LiveSkillTarget(
                TargetKind.PUBLISHED_RECIPE, published.id, published.title, published.description, published.body,
                SkillEvolutionPatch.tools(published.tools).sorted(), recipe = recipe,
            )
        }
        val index = service.indexFor(context)
        return index.withMutationLock {
            val installed = index.listSkillsForManagement(forceRefresh = true)
                .firstOrNull { it.id == skillId && it.installed }
            if (installed != null) {
                val body = service.loaderFor(context).load(installed, "skill-evolution-snapshot")?.bodyMarkdown
                    ?: return@withMutationLock null
                val revision = index.installedSkillRevision(installed).orEmpty()
                LiveSkillTarget(
                    TargetKind.INSTALLED_USER_SKILL, installed.id, installed.name, installed.description, body,
                    installed.declaration.allowedTools, writable = installed.source == USER_SKILL_SOURCE && revision.isNotEmpty(),
                    installedRevision = revision,
                )
            } else recipe?.let {
                LiveSkillTarget(
                    TargetKind.DRAFT_RECIPE, it.id, it.title, it.description, it.body,
                    SkillEvolutionPatch.tools(it.tools).sorted(), recipe = it,
                )
            }
        }
    }

    private fun ensureLiveBaselineArchived(
        store: SkillEvolutionHistoryStore,
        target: LiveSkillTarget,
        liveBody: String,
    ): SkillImmutableVersion {
        val latest = store.latestVersion(target.skillId)
        if (latest != null && latest.contentSha256 == store.computeContentSha256(liveBody)) return latest
        return store.appendVersion(
            skillId = target.skillId, title = target.title, description = target.description,
            body = liveBody, tools = target.tools, parentVersion = latest?.version,
            triggerKind = SkillEvolutionTriggerKind.NONE,
            evidenceRunId = if (latest == null) "baseline" else "live-snapshot",
        )
    }

    private suspend fun writeTargetBody(
        context: Context,
        target: LiveSkillTarget,
        body: String,
        originNote: String,
    ): SkillEvolutionMutationResult? = when (target.kind) {
        TargetKind.PUBLISHED_RECIPE -> runCatching {
            service.applyEvolutionBody(context, target.skillId, body, originNote, checkNotNull(target.recipe))
        }.onFailure { if (it is CancellationException) throw it }.fold(
            onSuccess = { null },
            onFailure = { fail("RECIPE_UPDATE_FAILED", it.message ?: "更新自学 Skill 失败", target.skillId) },
        )
        TargetKind.DRAFT_RECIPE -> runCatching {
            service.applyUnpublishedRecipeBody(context, target.skillId, body, checkNotNull(target.recipe))
        }.onFailure { if (it is CancellationException) throw it }.fold(
            onSuccess = { null },
            onFailure = { fail("RECIPE_DRAFT_UPDATE_FAILED", it.message ?: "更新 Skill 草稿失败", target.skillId) },
        )
        TargetKind.INSTALLED_USER_SKILL -> {
            val desc = target.description.trim().ifBlank { target.title.trim().ifBlank { target.skillId } }.take(1000)
            val args = JSONObject().put("action", "update").put("skillId", target.skillId)
                .put("description", desc).put("bodyMarkdown", body).put("expectedRevision", target.installedRevision)
            val res = service.authoringFor(context).manage(args, markdownOnly = true)
            if (res.optBoolean("ok")) null
            else fail(res.optString("code", "SKILL_UPDATE_FAILED"), res.optString("message", "更新已安装 Skill 失败"), target.skillId)
        }
    }

    private fun fail(code: String, message: String, skillId: String = ""): SkillEvolutionMutationResult =
        SkillEvolutionMutationResult(ok = false, skillId = skillId, errorCode = code, message = message)

    private fun recoveryDomainForFailure(tool: String, code: String): RecoveryDomain? =
        if (tool in guiActionTools && code == "STALE_CONTENT") RecoveryDomain.GUI_STALE else recoveryDomainForSuccess(tool)

    private fun recoveryDomainForSuccess(tool: String): RecoveryDomain? = when {
        tool in fileReadTools -> RecoveryDomain.FILE_READ
        tool in setOf("terminal", "run_terminal", "terminal_exec", "linux_exec", "shell_exec") ||
            tool.startsWith("terminal_") || tool.endsWith("_terminal") -> RecoveryDomain.TERMINAL
        tool in setOf("browser_use", "fetch_url", "web_search") || tool.startsWith("browser_") -> RecoveryDomain.BROWSER
        tool == "plugin" || tool.startsWith("plugin_") || tool.startsWith("plugin2_") || tool.startsWith("plugin.") -> RecoveryDomain.PLUGIN
        else -> null
    }

    private fun isControlOrMetaTool(name: String): Boolean =
        name in NexoToolDiscoveryCatalog.NAMES || name.startsWith("skills_") ||
            name.startsWith("memory_") || name.startsWith("learning_")

    private fun isSafeSkillBody(body: String): Boolean {
        if (body.isBlank() || body.length > 64_000 || '\u0000' in body) return false
        val unsafeCtrl = body.any { (it.isISOControl() && it !in "\t\r\n") || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
        return !unsafeCtrl && !envelopePattern.containsMatchIn(body) && !MemoryAutomationPolicy.sensitive(body)
    }

    private fun defaultSummary(evidence: SkillEvolutionEvidence, added: Int, removed: Int): String = when (evidence.triggerKind) {
        SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR ->
            "错误恢复（${evidence.errorCodes.take(3).joinToString(" / ")}）后提炼的变更（+$added/-$removed）"
        SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION ->
            "用户纠正：${evidence.correctionExcerpt.take(80)}（+$added/-$removed）"
        SkillEvolutionTriggerKind.NONE -> "变更（+$added/-$removed）"
    }
}
