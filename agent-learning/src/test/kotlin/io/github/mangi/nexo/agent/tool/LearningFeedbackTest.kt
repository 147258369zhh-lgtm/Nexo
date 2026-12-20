package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.learning.AgentLearningFeedback
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LearningFeedbackTest {
    @Test fun normalizesBeforeWritingExactlyOneRecord() {
        val records = mutableListOf<AgentLearningFeedback>()
        val raw = learningFeedback(JSONObject("""{"run_id":" r ","outcome":" Success ","rating":0,"tags":[" a "," "]}""")) {
            records.add(it)
        }
        assertTrue(JSONObject(raw).getBoolean("stored"))
        val item = records.single()
        assertEquals("r", item.runId)
        assertEquals("success", item.outcome)
        assertNull(item.rating)
        assertEquals(listOf("a"), item.tags)
    }

    @Test fun invalidOutcomeNeverReachesStorage() {
        val error = runCatching {
            learningFeedback(JSONObject("""{"run_id":"r","outcome":"unknown"}""")) { error("unexpected append") }
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("outcome 无效", error?.message)
    }
}
