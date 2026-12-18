package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import java.security.MessageDigest

/** One run's verified tool results. Never persist arguments or use a result from another objective. */
class WorkflowEvidence {
    private data class Version(val id: GoalId, val revision: Long)
    private fun GoalSpec.version() = Version(goalId, revision)

    private data class Receipt(
        val label: String,
        val item: String,
        val goal: Version?,
        val step: String?,
        val verifying: Boolean,
        val signature: String,
    )

    private val receipts = linkedMapOf<String, Receipt>()
    private var sequence = 0
    private var lastNudge = -1

    @Synchronized
    fun record(call: String, item: String, tool: String, arguments: String, goal: GoalSpec?, plan: PlanDocument?) {
        if (receipts.containsKey(call)) return
        val step = plan?.progress?.entries?.firstOrNull { it.value.state == PlanStepState.RUNNING }?.key
        val signature = if (arguments.isBlank()) item else {
            val digest = MessageDigest.getInstance("SHA-256").digest(arguments.toByteArray())
            tool + ":" + java.util.Base64.getEncoder().encodeToString(digest)
        }
        receipts[call] = Receipt("e" + ++sequence, item, goal?.version(), step,
            goal?.state == GoalState.VERIFYING, signature)
    }

    @Synchronized
    fun nudge(): Boolean {
        if (lastNudge == sequence) return false
        lastNudge = sequence
        return true
    }

    @Synchronized
    fun label(call: String): String? = receipts[call]?.label

    @Synchronized
    fun forget(step: String) {
        receipts.values.removeAll { it.step == step }
    }

    @Synchronized
    fun reference(id: String, step: String, goal: GoalSpec?): String? =
        receipts.values.lastOrNull {
            it.goal == goal?.version() && it.step == step && (id.isBlank() || id == it.label || id == it.item)
        }?.item

    @Synchronized
    fun completion(goal: GoalSpec, ids: List<String>): List<String>? {
        val matching = receipts.values.filter {
            it.goal == goal.version() && (goal.state != GoalState.VERIFYING || it.verifying)
        }
        if (ids.isEmpty()) return matching.distinctBy { it.signature }.takeLast(20).map { it.item }
        val selected = ids.map { id -> matching.firstOrNull { id == it.label || id == it.item } ?: return null }
        if (selected.distinctBy { it.signature }.size != selected.size) return null
        return selected.map { it.item }
    }
}
