package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.learning.AgentLearningFeedback
import java.util.Locale
import org.json.JSONObject

fun learningFeedback(args: JSONObject, append: (AgentLearningFeedback) -> Unit): String {
    val runId = args.optString("run_id").trim()
    val outcome = args.optString("outcome").trim().lowercase(Locale.ROOT)
    require(runId.isNotBlank()) { "run_id 不能为空" }
    require(outcome in setOf("success", "failure", "correction")) { "outcome 无效" }
    val tags = args.optJSONArray("tags")?.let { array ->
        (0 until array.length()).mapNotNull { index -> array.optString(index).trim().takeIf(String::isNotBlank) }
    }.orEmpty()
    append(
        AgentLearningFeedback(
            runId = runId,
            outcome = outcome,
            rating = args.optInt("rating").takeIf { it > 0 },
            correction = args.optString("correction").trim(),
            tags = tags,
        ),
    )
    return JSONObject().put("ok", true).put("run_id", runId).put("stored", true).toString()
}
