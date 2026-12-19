package io.github.mangi.nexo.agent.learning

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentLearningFeedbackStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = folder.root.resolve("learning/feedback.jsonl")
    private fun store() = AgentLearningFeedbackStore(file, folder.root.resolve("feedback.lock"))

    @Test fun independentWritersSurviveConcurrentCompactionAndStayWithinTheByteLimit() {
        file.parentFile!!.mkdirs()
        val old = AgentLearningFeedback(runId = "old", outcome = "failure", correction = "中".repeat(2_000))
        file.writeText((old.toJson().toString() + "\n").repeat(360))
        val writers = Executors.newFixedThreadPool(4)
        try {
            val ids = (1..80).map(Int::toString)
            val tasks = ids.map { id ->
                Callable { store().append(AgentLearningFeedback(runId = id, outcome = "success")) }
            }
            writers.invokeAll(tasks, 10, TimeUnit.SECONDS).forEach { it.get() }
            assertEquals(ids.toSet(), store().recent(80).map { it.runId }.toSet())
            assertTrue(file.length() <= 2 * 1024 * 1024L)
        } finally {
            writers.shutdownNow()
        }
    }

    @Test fun credentialsAreRedactedBeforeSerializationAndOrdinaryTagsRoundTrip() {
        store().append(AgentLearningFeedback(
            runId = "test", outcome = "correction", correction = "项目说明 password=NeverPersist",
            tags = listOf("note", "验证码 987654"),
        ))
        val text = file.readText()
        assertFalse(text.contains("NeverPersist"))
        assertFalse(text.contains("987654"))
        val stored = store().recent().single()
        assertTrue(stored.correction.startsWith("项目说明"))
        assertEquals("note", stored.tags.first())
    }
}
