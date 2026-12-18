package io.github.zhh_lgtm.nexo.metrics

import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimePhaseSummaryTest {
    @Test fun summaryUsesSuccessfulMedianAndCountsFailureAndTimeout() {
        val summaries = RuntimePhaseSummarizer.summarize(listOf(
            sample("AUTH_RESOURCE", 10, "SUCCESS"),
            sample("AUTH_RESOURCE", 30, "SUCCESS"),
            sample("AUTH_RESOURCE", 900, "TIMED_OUT"),
            sample("AUTH_RESOURCE", 10, "CANCELLED"),
            sample("APPROVAL_WAIT", 7, "FAILURE"),
            sample("UNKNOWN_PHASE", 3, "SUCCESS"),
        ))

        assertEquals(listOf(RuntimePhase.APPROVAL_WAIT, RuntimePhase.AUTH_RESOURCE), summaries.map { it.phase })
        assertEquals(RuntimePhaseSummary(RuntimePhase.AUTH_RESOURCE, 4, 1, 20), summaries[1])
        assertEquals(RuntimePhaseSummary(RuntimePhase.APPROVAL_WAIT, 1, 1, null), summaries[0])
    }

    @Test fun singleSuccessfulSampleIsItsMedianAndUnknownPhaseIsSkipped() {
        val summary = RuntimePhaseSummarizer.summarize(listOf(
            sample("TASK_QUEUE", 40, "SUCCESS"),
            sample("TASK_QUEUE", 10, "REJECTED"),
        )).single()
        assertEquals(40L, summary.p50Ms)
        assertEquals(0, summary.failures)
        assertEquals(emptyList<RuntimePhaseSummary>(),
            RuntimePhaseSummarizer.summarize(listOf(sample("missing", 1, "SUCCESS"))))
    }

    private fun sample(phase: String, elapsed: Long, outcome: String) =
        RuntimePhaseMetricSample(phase, completedAt = 100, elapsedMs = elapsed, outcome = outcome)
}
