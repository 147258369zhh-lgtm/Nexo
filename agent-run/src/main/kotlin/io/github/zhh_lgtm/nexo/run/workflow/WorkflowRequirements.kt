package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import org.json.JSONArray
import org.json.JSONObject

/** Pure projection helpers for workflow goals and reviewed plans. */
object WorkflowRequirements {
    fun criteria(request: String): List<String> {
        val lines = request.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val items = lines.filter { listItem.containsMatchIn(it) }.map { it.replaceFirst(listItem, "").trim() }
            .filter { it.isNotEmpty() }.distinct()
        return if (items.isNotEmpty() && items.size <= 100) items else listOf(request)
    }

    private val listItem = Regex("""^(?:[-*+]\s+|\d+[.)、．]\s*|[一二三四五六七八九十]+、)""")

    fun modifiesPlan(prompt: String) = Regex("""调整|改一下|修改|改成|第.{1,3}步|换成|保留|去掉|补充|完善|新增|重写""")
        .containsMatchIn(prompt)

    fun projection(body: String, saved: PlanDocument?): JSONArray {
        if (saved != null && saved.steps.isNotEmpty()) return JSONArray().also { list ->
            saved.steps.forEach { step ->
                list.put(
                    JSONObject()
                        .put("id", step.id)
                        .put("title", step.title)
                        .put("description", step.description)
                        .put("depends_on", JSONArray(step.dependsOn.toList()))
                        .put("required_capabilities", JSONArray(step.requiredCapabilities.toList()))
                        .put("effect", step.effectClass.name)
                        .put("estimated_cost", step.estimatedCost)
                        .put("verification", step.verification)
                        .put("reversible", step.reversible),
                )
            }
        }
        val items = body.lineSequence().map { it.trim() }.filter { listItem.containsMatchIn(it) }
            .map { it.replaceFirst(listItem, "").replace("**", "").trim() }
            .filter(String::isNotBlank).take(41).toList().takeIf { it.size in 1..40 }
            ?: listOf(body.lineSequence().map { it.trim().trimStart('#', '*', ' ') }.firstOrNull { it.isNotBlank() } ?: "执行已审阅的方案")
        return JSONArray().also { list ->
            items.forEachIndexed { index, item ->
                list.put(
                    JSONObject()
                        .put("id", "s${index + 1}")
                        .put("title", item.take(100))
                        .put("description", item.takeIf { it.length > 100 }.orEmpty())
                        .put("verification", "核对实际结果"),
                )
            }
        }
    }

    fun executionObjective(plan: PlanDocument): String {
        val steps = plan.steps.joinToString("\n") { it.title + " " + it.description }
        return plan.originalRequest?.let { original ->
            val intent = original.replace(Regex("""先.{0,8}(?:计划|方案).{0,5}(?:给我看|让我看|等我确认)"""), "")
            if (intent.isBlank()) steps else "$intent\n$steps"
        } ?: steps
    }
}
