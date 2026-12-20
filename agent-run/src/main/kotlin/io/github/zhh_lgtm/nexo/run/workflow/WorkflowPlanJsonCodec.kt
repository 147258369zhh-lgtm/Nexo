package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import org.json.JSONArray

object WorkflowPlanJsonCodec {
    fun parsePlanSteps(array: JSONArray): List<PlanStep> = buildList {
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: array.optString(index).trim().takeIf(String::isNotBlank)
                ?.let { org.json.JSONObject().put("title", it) }
                ?: continue
            val parsedEffect = runCatching {
                EffectClass.valueOf(
                    item.optString("effect").trim().uppercase(java.util.Locale.ROOT).ifBlank { EffectClass.READ.name },
                )
            }.getOrDefault(EffectClass.HIGH_RISK)
            val explicitReversible = if (item.has("reversible") && !item.isNull("reversible")) {
                item.optBoolean("reversible")
            } else null
            val reversible = explicitReversible ?: (
                parsedEffect in setOf(EffectClass.READ, EffectClass.REVERSIBLE_WRITE, EffectClass.IDEMPOTENT_WRITE)
            )
            val effectClass = if (!reversible && parsedEffect != EffectClass.READ && parsedEffect != EffectClass.HIGH_RISK) {
                EffectClass.HIGH_RISK
            } else {
                parsedEffect
            }
            add(PlanStep(
                id = item.optString("id").trim().ifBlank { "s${index + 1}" },
                title = item.getString("title"),
                description = item.optString("description"),
                dependsOn = item.optJSONArray("depends_on").stringList().toSet(),
                requiredCapabilities = item.optJSONArray("required_capabilities").stringList().toSet(),
                effectClass = effectClass,
                estimatedCost = item.optString("estimated_cost").takeIf(String::isNotBlank),
                verification = item.optString("verification").trim().ifBlank { "核对执行结果" },
                reversible = reversible,
            ))
        }
    }

    fun parseInlineStepProgress(array: JSONArray, steps: List<PlanStep>): Map<String, PlanStepProgress> = buildMap {
        for (index in 0 until minOf(array.length(), steps.size)) {
            val item = array.optJSONObject(index) ?: continue
            val rawStatus = item.optString("status").trim().lowercase()
            val detail = item.optString("detail").trim().take(1000)
            if (rawStatus.isEmpty() && detail.isEmpty()) continue
            val state = when (rawStatus) {
                "done", "completed" -> PlanStepState.DONE
                "running", "in_progress" -> PlanStepState.RUNNING
                "blocked", "failed" -> PlanStepState.BLOCKED
                "pending", "" -> PlanStepState.PENDING
                else -> continue
            }
            put(steps[index].id, PlanStepProgress(state, detail))
        }
    }
}

private fun JSONArray?.stringList(): List<String> = buildList {
    if (this@stringList == null) return@buildList
    for (index in 0 until length()) optString(index).trim().takeIf(String::isNotBlank)?.let(::add)
}
