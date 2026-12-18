package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.UserInputQuestion
import io.github.zhh_lgtm.nexo.run.input.RunInputForms as AgentRunInputForms
import org.json.JSONArray
import org.json.JSONObject

/** Compatibility bridge while runtime, UI and host adapters move behind module boundaries. */
internal object RunInputForms {
    fun parse(arguments: JSONObject): List<UserInputQuestion> = AgentRunInputForms.parse(arguments)

    fun encode(questions: List<UserInputQuestion>): JSONArray = AgentRunInputForms.encode(questions)

    fun answer(questions: List<UserInputQuestion>, raw: String): JSONArray = AgentRunInputForms.answer(questions, raw)

    fun summary(questions: List<UserInputQuestion>, answers: JSONArray): String = AgentRunInputForms.summary(questions, answers)
}
