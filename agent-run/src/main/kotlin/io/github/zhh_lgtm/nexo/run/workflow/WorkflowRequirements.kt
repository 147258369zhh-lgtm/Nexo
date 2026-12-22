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
        return if (items.isNotEmpty() && items.size <= 100) items else emptyList()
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

    private val placeholderChecks = setOf("核对实际结果", "核对执行结果", "检查结果", "验证结果")
    private val nonAction = Regex(
        """^(?:(?:抱歉|对不起)[，,。]?\s*)?(?:我|本次|当前|暂时|目前)?(?:无法|不能|不支持|拒绝执行|建议|可能|计划生成失败|生成计划失败)|^(?:风险|说明|错误)(?:[:：]|$)""",
    )

    private fun executableStep(title: String, verification: String): Boolean {
        val action = title.trim().trim('*').trim()
        val check = verification.trim().trim('*').trim().trimEnd('。', '.')
        return action.length >= 2 && action != "执行已审阅的方案" && !nonAction.containsMatchIn(action) &&
            check.length >= 4 && check !in placeholderChecks
    }

    /** Extract actionable numbered steps and optional verification from a Markdown plan. */
    fun structuredPlan(body: String): JSONArray? {
        val lines = body.lines().map(String::trim)
        val heading = Regex("""^#{1,3}\s*.*(?:计划|方案).*""")
        val numbered = Regex("""^(?:\d+[.)、．]\s*|[一二三四五六七八九十]+、)""")
        val verificationLine = Regex("""^(?:[-*+]\s+)?(?:\*\*)?(?:核验|验收)(?:\*\*)?\s*[:：]\s*(.*)$""")
        val headingIndex = lines.indexOfFirst { heading.matches(it) }
        val candidates = if (headingIndex >= 0) lines.drop(headingIndex + 1) else lines
        val steps = JSONArray()
        var title: String? = null
        var verification: String? = null
        fun appendStep(): Boolean {
            val action = title ?: return false
            val check = verification ?: "核验${action}的实际结果"
            if (!executableStep(action, check)) return false
            steps.put(JSONObject().put("id", "s${steps.length() + 1}").put("title", action).put("verification", check))
            return true
        }
        for (line in candidates) {
            val check = verificationLine.matchEntire(line)
            when {
                line.startsWith("#") && title != null -> break
                check != null -> {
                    if (title == null || verification != null) return null
                    verification = check.groupValues[1].trim()
                }
                numbered.containsMatchIn(line) || (headingIndex >= 0 && listItem.containsMatchIn(line)) -> {
                    if (title != null && !appendStep()) return null
                    title = line.replaceFirst(listItem, "").replace("**", "").trim()
                    verification = null
                }
                line.isNotBlank() && title != null -> Unit
            }
        }
        if (title == null || !appendStep() || steps.length() !in 1..40) return null
        return steps
    }

    fun isExecutableReview(plan: PlanDocument): Boolean =
        plan.steps.size in 1..40 && plan.steps.all { executableStep(it.title, it.verification) }

    fun executionObjective(plan: PlanDocument): String {
        val steps = plan.steps.joinToString("\n") { it.title + " " + it.description }
        return plan.originalRequest?.let { original ->
            val intent = original.replace(Regex("""先.{0,8}(?:计划|方案).{0,5}(?:给我看|让我看|等我确认)"""), "")
            if (intent.isBlank()) steps else "$intent\n$steps"
        } ?: steps
    }
}
