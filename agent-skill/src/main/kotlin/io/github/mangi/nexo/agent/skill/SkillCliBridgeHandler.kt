package io.github.mangi.nexo.agent.skill

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDraftStatus
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import org.json.JSONArray
import org.json.JSONObject

/**
 * `nexo skill <list|drafts|adopt|rollback>` CLI bridge handler backed by [SkillDraftEngine].
 * Registered into `NexoCliBridgeRegistryImpl` from `NexoApp.kt`.
 */
class SkillCliBridgeHandler(context: Context, private val engine: SkillDraftEngine) : CliBridgeHandler {
    private val appContext: Context = context.applicationContext

    override val namespace: String = "skill"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = namespace,
            action = "list",
            summary = "List installed skills, pending diff draft counts, and immutable versions",
            effectClass = EffectClass.READ,
        ),
        CliBridgeCommand(
            namespace = namespace,
            action = "drafts",
            summary = "List evidence-gated Skill evolution Diff drafts",
            effectClass = EffectClass.READ,
        ),
        CliBridgeCommand(
            namespace = namespace,
            action = "adopt",
            summary = "Adopt a pending Skill evolution Diff draft as a new immutable version",
            effectClass = EffectClass.REVERSIBLE_WRITE,
        ),
        CliBridgeCommand(
            namespace = namespace,
            action = "rollback",
            summary = "Roll back a Skill to a SHA-256 verified prior immutable version",
            effectClass = EffectClass.REVERSIBLE_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "list" -> handleList(request)
        "drafts" -> handleDrafts(request)
        "adopt" -> handleAdopt(request)
        "rollback" -> handleRollback(request)
        else -> CliBridgeResponse.error(
            errorCode = "UNKNOWN_ACTION",
            message = "Unsupported skill action: ${request.action}",
            exitCode = CliBridgeResponse.EXIT_NOT_FOUND,
        )
    }

    private suspend fun handleList(request: CliBridgeRequest): CliBridgeResponse {
        val query = request.args["query"]
            ?: request.args["skill"]
            ?: request.args["skill_id"]
            ?: request.args["skillId"]
            ?: request.positional.firstOrNull().orEmpty()
        val items = engine.listTrackedSkills(appContext, query = query)
        val payload = JSONObject()
            .put("query", query)
            .put("count", items.size)
            .put("items", JSONArray().apply {
                items.forEach { item ->
                    put(
                        JSONObject()
                            .put("id", item.skillId)
                            .put("title", item.title)
                            .put("description", item.description)
                            .put("source", item.source)
                            .put("enabled", item.enabled)
                            .put("latest_version", item.latestVersion)
                            .put("pending_drafts", item.pendingDraftCount)
                            .put("versions", JSONArray().apply {
                                item.versions.forEach { put(encodeVersion(it)) }
                            }),
                    )
                }
            })
        return CliBridgeResponse.ok(payload.toString())
    }

    private fun handleDrafts(request: CliBridgeRequest): CliBridgeResponse {
        val skillFilter = request.args["skill"]
            ?: request.args["skill_id"]
            ?: request.args["skillId"]
            ?: request.positional.firstOrNull()?.takeIf { it.isNotBlank() }
        val statusArg = request.args["status"]?.trim()?.lowercase()
        val statusFilter = when (statusArg) {
            null, "", "pending" -> SkillEvolutionDraftStatus.PENDING
            "all" -> null
            else -> SkillEvolutionDraftStatus.fromWireValue(statusArg)
        }
        val drafts = engine.listDrafts(
            context = appContext,
            skillId = skillFilter,
            status = statusFilter,
        )
        val payload = JSONObject()
            .put("skill_id", skillFilter ?: JSONObject.NULL)
            .put("status", statusFilter?.wireValue ?: "all")
            .put("count", drafts.size)
            .put("drafts", JSONArray().apply {
                drafts.forEach { put(encodeDraft(it)) }
            })
        return CliBridgeResponse.ok(payload.toString())
    }

    private suspend fun handleAdopt(request: CliBridgeRequest): CliBridgeResponse {
        val draftId = (
            request.args["draft_id"]
                ?: request.args["draftId"]
                ?: request.args["id"]
                ?: request.positional.firstOrNull()
            )?.trim().orEmpty()
        if (draftId.isBlank()) {
            return CliBridgeResponse.error(
                errorCode = "MISSING_DRAFT_ID",
                message = "Usage: nexo skill adopt <draft-id>",
            )
        }
        val result = engine.adoptDraft(appContext, draftId)
        if (!result.ok) {
            val code = result.errorCode ?: "SKILL_ADOPT_FAILED"
            val exitCode = if (code == "DRAFT_NOT_FOUND" || code == "SKILL_NOT_FOUND") {
                CliBridgeResponse.EXIT_NOT_FOUND
            } else {
                CliBridgeResponse.EXIT_ERROR
            }
            return CliBridgeResponse.error(code, result.message, exitCode = exitCode)
        }
        val payload = JSONObject()
            .put("draft_id", draftId)
            .put("skill_id", result.skillId)
            .put("version", result.version)
            .put("content_sha256", result.contentSha256)
            .put("parent_version", result.archivedVersion?.parentVersion ?: JSONObject.NULL)
            .put("evidence_run_id", result.archivedVersion?.evidenceRunId ?: JSONObject.NULL)
        return CliBridgeResponse.ok(payload.toString(), message = result.message)
    }

    private suspend fun handleRollback(request: CliBridgeRequest): CliBridgeResponse {
        val skillId = (
            request.args["skill_id"]
                ?: request.args["skillId"]
                ?: request.args["skill"]
                ?: request.positional.getOrNull(0)
            )?.trim().orEmpty()
        val rawVersion = (
            request.args["version"]
                ?: request.args["target_version"]
                ?: request.args["to"]
                ?: request.positional.getOrNull(1)
            )?.trim()?.removePrefix("v")?.removePrefix("V")
        val targetVersion = rawVersion?.toIntOrNull()
        if (skillId.isBlank() || targetVersion == null || targetVersion < 1) {
            return CliBridgeResponse.error(
                errorCode = "INVALID_ARGS",
                message = "Usage: nexo skill rollback <skill-id> <version>",
            )
        }
        val result = engine.rollbackToVersion(appContext, skillId, targetVersion)
        if (!result.ok) {
            val code = result.errorCode ?: "SKILL_ROLLBACK_FAILED"
            val exitCode = if (code == "VERSION_NOT_FOUND" || code == "SKILL_NOT_FOUND") {
                CliBridgeResponse.EXIT_NOT_FOUND
            } else {
                CliBridgeResponse.EXIT_ERROR
            }
            return CliBridgeResponse.error(code, result.message, exitCode = exitCode)
        }
        val payload = JSONObject()
            .put("skill_id", result.skillId)
            .put("restored_from_version", targetVersion)
            .put("version", result.version)
            .put("content_sha256", result.contentSha256)
            .put("parent_version", result.archivedVersion?.parentVersion ?: JSONObject.NULL)
        return CliBridgeResponse.ok(payload.toString(), message = result.message)
    }

    private fun encodeDraft(draft: SkillEvolutionDiffDraft): JSONObject = JSONObject()
        .put("draft_id", draft.draftId)
        .put("skill_id", draft.skillId)
        .put("base_version", draft.baseVersion)
        .put("title", draft.title)
        .put("status", draft.status.wireValue)
        .put("trigger_kind", draft.evidence.triggerKind.wireValue)
        .put("evidence_run_id", draft.evidence.runId)
        .put("error_codes", JSONArray(draft.evidence.errorCodes))
        .put("correction_excerpt", draft.evidence.correctionExcerpt)
        .put("verified_tools", JSONArray(draft.evidence.verifiedTools))
        .put("added_lines", draft.addedLines)
        .put("removed_lines", draft.removedLines)
        .put("summary", draft.summary)
        .put("unified_diff", SkillDiffEngine.formatUnifiedDiff(draft.hunks))
        .put("created_at_ms", draft.createdAtMs)

    private fun encodeVersion(v: SkillImmutableVersion): JSONObject = JSONObject()
        .put("version", v.version)
        .put("title", v.title)
        .put("content_sha256", v.contentSha256)
        .put("parent_version", v.parentVersion ?: JSONObject.NULL)
        .put("trigger_kind", v.triggerKind.wireValue)
        .put("evidence_run_id", v.evidenceRunId ?: JSONObject.NULL)
        .put("created_at_ms", v.createdAtMs)
}
