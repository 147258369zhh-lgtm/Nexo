package io.github.mangi.nexo.fork.meeting

import io.github.zhh_lgtm.nexo.application.api.ExecutionCommit
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import org.json.JSONArray
import org.json.JSONObject

/** Only balanced, successfully resolved requests from this run can supply clarification evidence. */
fun committedMeetingAnswers(
    runId: String,
    timeline: (RunId, Long, Int) -> List<ExecutionCommit>,
    readInput: (String) -> JSONObject,
): String? {
    val answers = mutableListOf<JSONObject>()
    val id = RunId(runId)
    var sequence = 0L
    var pending = 0
    var failed = false
    while (true) {
        val page = timeline(id, sequence, 200)
        if (page.isEmpty()) break
        page.forEach { commit ->
            if (commit.fact.type == RunEventType.USER_INPUT_REQUIRED) pending++
            if (commit.fact.type == RunEventType.USER_INPUT_RESOLVED) {
                if (pending == 0) failed = true else pending--
                if (commit.fact.success != true) failed = true
                else commit.fact.payloadRef?.let { ref ->
                    val body = readInput(ref)
                    if (body.optString("run_id") == runId && body.optJSONObject("result")?.optString("status") == "answered")
                        answers.add(JSONObject().put("question", body.optString("question")).put("result", body.getJSONObject("result")))
                    else failed = true
                } ?: run { failed = true }
            }
        }
        val next = page.last().event.sequence
        if (next <= sequence) return null
        sequence = next
    }
    return if (pending != 0 || failed || answers.isEmpty()) null else JSONArray(answers).toString().takeIf { it.length <= 12_000 }
}
