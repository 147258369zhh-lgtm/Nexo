package io.github.mangi.nexo.fork.meeting

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MeetingPlanSchedulerTest {
    @Test fun cancelledNodeReleasesWaitingSiblingsAndDependants() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val cancelled = kotlinx.coroutines.CancellationException("cancelled worker")
        val result = kotlinx.coroutines.withTimeoutOrNull(3_000) {
            try {
                MeetingPlanScheduler.execute<String>(
                    linkedMapOf("slow" to emptyList(), "stop" to emptyList(), "next" to listOf("stop")), 2,
                ) { name, _ ->
                    when (name) {
                        "slow" -> try {
                            started.complete(Unit)
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            stopped.complete(Unit)
                        }
                        "stop" -> { started.await(); throw cancelled }
                        else -> error("A cancelled dependency cannot supply inputs")
                    }
                }
                error("Expected worker cancellation")
            } catch (failure: kotlinx.coroutines.CancellationException) {
                failure.message
            }
        }
        assertEquals("cancelled worker", result)
        assertTrue(stopped.isCompleted)
    }

    @Test fun dependentStartsAsSoonAsItsInputsFinishWhileIndependentTaskIsStillRunning() = runBlocking {
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val dependentInputs = CompletableDeferred<Map<String, String>>()
        val results = async {
            MeetingPlanScheduler.execute<String>(
                mapOf("a" to emptyList(), "b" to emptyList(), "c" to listOf("a")),
                maxParallel = 2,
            ) { name, inputs ->
                when (name) {
                    "a" -> slowStarted.await()
                    "b" -> { slowStarted.complete(Unit); releaseSlow.await() }
                    "c" -> dependentInputs.complete(inputs)
                }
                name
            }
        }
        try {
            assertEquals(mapOf("a" to "a"), withTimeout(5_000) { dependentInputs.await() })
            assertFalse(results.isCompleted)
        } finally {
            releaseSlow.complete(Unit)
        }
        assertEquals(listOf("a", "b", "c"), results.await())
    }

    @Test fun dependencyValidationRejectsMissingRepeatedAndCyclicEdges() {
        assertFalse(MeetingPlanScheduler.validDependencies(mapOf("a" to listOf("missing"))))
        assertFalse(MeetingPlanScheduler.validDependencies(mapOf("a" to listOf("b", "b"), "b" to emptyList())))
        assertFalse(MeetingPlanScheduler.validDependencies(mapOf("a" to listOf("b"), "b" to listOf("a"))))
        assertTrue(MeetingPlanScheduler.validDependencies(mapOf("a" to emptyList(), "b" to listOf("a"))))
    }
    @Test fun failedOrEmptyDependenciesNeverProvideInputs() {
        assertNull(MeetingPlanScheduler.inputs(listOf("a"), mapOf("a" to PlanStepResult("", "failed"))))
        assertNull(MeetingPlanScheduler.inputs(listOf("a"), mapOf("a" to PlanStepResult("  "))))
        assertNull(MeetingPlanScheduler.inputs(listOf("a"), emptyMap()))
    }

    @Test fun parallelStepsOnlyReceiveDeclaredInputs() {
        val completed = mapOf("a" to PlanStepResult("A"), "b" to PlanStepResult("B"))
        val pending = linkedMapOf("c" to listOf("a"), "d" to listOf("b"))
        assertEquals(listOf("c", "d"), MeetingPlanScheduler.ready(pending, completed))
        assertEquals(mapOf("a" to "A"), MeetingPlanScheduler.inputs(pending.getValue("c"), completed))
        assertEquals(mapOf("b" to "B"), MeetingPlanScheduler.inputs(pending.getValue("d"), completed))
    }

    @Test fun hostFailureCannotProduceSuccess() {
        assertEquals(MeetingTurnOutcome.PARTIAL, MeetingPlanScheduler.outcome(listOf(PlanStepResult("done")), false))
        assertEquals(MeetingTurnOutcome.PARTIAL, MeetingPlanScheduler.outcome(listOf(PlanStepResult("done"), PlanStepResult("", "failed")), true))
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingPlanScheduler.outcome(listOf(PlanStepResult("done")), true))
    }
}
