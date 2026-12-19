package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI

data class NexoExecutionStep(val title: String, val description: String, val verification: String)
data class NexoExecutionDetail(
    val runId: String,
    val itemId: String,
    val kind: ItemKind,
    val state: RunState?,
    val startedAt: Long,
    val completedAt: Long?,
    val toolName: String?,
    val errorCode: String?,
    val revisionKind: String? = null,
    val revision: Long? = null,
    val planId: String? = null,
    val steps: List<NexoExecutionStep> = emptyList(),
    val text: String? = null,
    val answer: String? = null,
    val contentUnavailable: Boolean = false,
    val effectReview: NexoEffectReview? = null,
    val contentUnavailableReason: String? = null,
)

/** Read-only application entry: a message reference can never approve or restart an old action. */
open class ExecutionItemHistory(
    private val ledger: () -> ExecutionLedger,
    private val revisions: WorkflowRevisionStore,
    private val classify: (String) -> EffectClass,
    private val replayPolicy: (EffectClass) -> ReplayPolicy,
) {

    suspend fun read(itemId: String): NexoExecutionDetail? = withContext(Dispatchers.IO) {
        if (!itemId.matches(Regex("item-[a-f0-9]{64}"))) return@withContext null
        val store = ledger()
        val item = store.item(ItemId(itemId)) ?: return@withContext null
        val events = store.itemEvents(item.runId, item.itemId)
        val event = events.lastOrNull() ?: return@withContext null
        val toolName = events.firstNotNullOfOrNull { it.fact.toolName }
        val unknownCompletion = events.lastOrNull {
            it.fact.type == RunEventType.TOOL_ITEM_COMPLETED && it.fact.success == null
        }
        val reviewResolution = events.lastOrNull { it.fact.type == RunEventType.TOOL_EFFECT_REVIEW_RESOLVED }
        val effectReview = unknownCompletion?.let {
            val name = toolName ?: return@let null
            val effect = classify(name)
            if (effect == EffectClass.READ) null else NexoEffectReview(
                effectClass = effect,
                replayPolicy = replayPolicy(effect),
                decision = EffectReviewDecision.fromReference(reviewResolution?.fact?.payloadRef),
                resolvedAt = reviewResolution?.fact?.createdAt,
            )
        }
        val base = NexoExecutionDetail(item.runId.value, item.itemId.value, item.kind, item.state, item.startedAt,
            item.completedAt, toolName, event.fact.errorCode, effectReview = effectReview)
        val rawRef = item.payloadRef
        if (rawRef?.startsWith("nexus-workflow://") == true) {
            return@withContext base.copy(
                contentUnavailable = true,
                contentUnavailableReason = "旧版工作流引用迁移失败；记录已保留，请从原始 Nexo 数据备份恢复。",
            )
        }
        val ref = rawRef?.takeIf { it.startsWith("nexo-workflow://") } ?: return@withContext base
        val kind = runCatching { URI(ref).path.split('/').filter(String::isNotBlank).firstOrNull() }.getOrNull()
            ?.takeIf { it in setOf("plan", "goal", "notepad", "input") } ?: return@withContext base.copy(contentUnavailable = true)
        val expectedKind = when (item.kind) {
            ItemKind.PLAN_REVISION -> "plan"
            ItemKind.GOAL_UPDATE -> "goal"
            ItemKind.NOTEPAD_REVISION -> "notepad"
            ItemKind.USER_INPUT_REQUEST -> "input"
            ItemKind.TOOL_CALL -> when (event.fact.toolName) {
                "plan_manage" -> "plan"
                "goal_manage" -> "goal"
                "notepad_manage" -> "notepad"
                else -> null
            }
            else -> null
        }
        if (expectedKind != kind) return@withContext base.copy(contentUnavailable = true)
        val body = runCatching { revisions.readCommitted(kind, ref) }.getOrNull()
            ?: return@withContext base.copy(contentUnavailable = true)
        base.withBody(kind, body)
    }

    /** Records an explicit local review. It never repeats the original tool call. */
    suspend fun resolveEffectReview(itemId: String, decision: EffectReviewDecision): Boolean = withContext(Dispatchers.IO) {
        if (!itemId.matches(Regex("item-[a-f0-9]{64}"))) return@withContext false
        ledger().resolveEffectReview(ItemId(itemId), decision, System.currentTimeMillis())
        true
    }

    private fun NexoExecutionDetail.withBody(kind: String, body: JSONObject): NexoExecutionDetail = copy(
        revisionKind = kind,
        revision = if (body.has("revision")) body.optLong("revision") else null,
        planId = body.optString("plan_id").takeIf(String::isNotBlank),
        steps = if (kind == "plan") body.optJSONArray("steps")?.let { array ->
            (0 until minOf(array.length(), 200)).map { index -> array.getJSONObject(index).let {
                NexoExecutionStep(it.optString("title"), it.optString("description"), it.optString("verification"))
            } }
        }.orEmpty() else emptyList(),
        text = when (kind) {
            "goal" -> body.optString("objective")
            "notepad" -> body.optString("content", body.optString("text"))
            "input" -> body.optString("question")
            else -> null
        }?.take(24_000),
        answer = body.optJSONObject("result")?.optString("answer")?.takeIf(String::isNotBlank)?.take(4_000),
    )
}
