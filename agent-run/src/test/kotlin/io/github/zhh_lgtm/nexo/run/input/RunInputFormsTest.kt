package io.github.zhh_lgtm.nexo.run.input

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RunInputFormsTest {
    @Test
    fun parsesAndRoundTripsBoundedQuestionsAndOptionDefaults() {
        val questions = RunInputForms.parse(
            JSONObject().put(
                "questions",
                JSONArray().put(
                    JSONObject()
                        .put("question", " 选择一个 ")
                        .put("options", JSONArray().put(" 甲 ").put(JSONObject().put("id", "choice-b").put("label", "乙"))),
                ),
            ),
        )

        assertEquals(1, questions.size)
        assertEquals("q1", questions.single().id)
        assertEquals("选择一个", questions.single().title)
        assertEquals("single", questions.single().kind)
        assertEquals(listOf("opt_1", "choice-b"), questions.single().options.map { it.id })
        assertEquals(listOf("甲", "乙"), questions.single().options.map { it.label })
        assertTrue(questions.single().required)
        assertEquals(1, questions.single().maxSelections)
        assertEquals(questions, RunInputForms.parse(JSONObject().put("questions", RunInputForms.encode(questions))))
    }

    @Test
    fun validatesAnswersInQuestionOrderAndSummarizesSelectedLabels() {
        val questions = RunInputForms.parse(
            JSONObject().put(
                "questions",
                JSONArray()
                    .put(
                        JSONObject().put("id", "choices").put("question", "选择项").put("kind", "multiple")
                            .put("options", JSONArray().put("甲").put("乙"))
                            .put("allow_other", true).put("min_selections", 1).put("max_selections", 2),
                    )
                    .put(JSONObject().put("id", "details").put("question", "补充说明").put("kind", "text").put("max_length", 20)),
            ),
        )
        val raw = JSONObject().put(
            "answers",
            JSONArray()
                .put(JSONObject().put("id", "details").put("text", "稍后确认"))
                .put(JSONObject().put("id", "choices").put("selected_ids", JSONArray().put("opt_2").put("opt_1")).put("other_text", "自定义")),
        ).toString()

        val answers = RunInputForms.answer(questions, raw)
        assertEquals("choices", answers.getJSONObject(0).getString("id"))
        assertEquals(listOf("opt_2", "opt_1"), answers.getJSONObject(0).getJSONArray("selected_ids").let { ids ->
            (0 until ids.length()).map(ids::getString)
        })
        assertEquals("details", answers.getJSONObject(1).getString("id"))
        assertEquals("选择项: 甲; 乙; 自定义\n补充说明: 稍后确认", RunInputForms.summary(questions, answers))
    }

    @Test
    fun rejectsOutOfBoundsQuestionsAndAnswersWithUnknownOrDuplicateChoices() {
        val tooManyQuestions = JSONArray().apply { repeat(7) { put(JSONObject().put("question", "问题$it").put("kind", "text")) } }
        assertThrows(IllegalArgumentException::class.java) {
            RunInputForms.parse(JSONObject().put("questions", tooManyQuestions))
        }

        val questions = RunInputForms.parse(
            JSONObject().put(
                "questions",
                JSONArray().put(
                    JSONObject().put("id", "q").put("question", "选择项").put("kind", "multiple")
                        .put("options", JSONArray().put("甲").put("乙")).put("min_selections", 1).put("max_selections", 2),
                ),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            RunInputForms.answer(questions, """{"answers":[{"id":"q","selected_ids":["opt_1","opt_1"]}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RunInputForms.answer(questions, """{"answers":[{"id":"q","selected_ids":["unknown"]}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RunInputForms.answer(questions, """{"answers":[{"id":"other","selected_ids":["opt_1"]}]}""")
        }
    }
}
