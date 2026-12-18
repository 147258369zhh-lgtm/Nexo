package io.github.mangi.nexo.fork.meeting

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class MeetingOutputBudgetTest {
    @Test fun fourParticipantsReserveBeforeStartingAndReturnUnusedChars() = runBlocking {
        val budget = MeetingOutputBudget(100)
        budget.batch(4) { slots ->
            assertEquals(listOf(25, 25, 25, 25), slots.map { it.limit })
            assertTrue(budget.reserve(1).isEmpty())
            slots.mapIndexed { i, slot -> async(Dispatchers.Default) {
                slot.settle(if (i == 0) 0 else 21)
            } }.awaitAll()
        }
        assertEquals(37, budget.available)
        budget.batch(1) { it.single().settle(37) }
        assertEquals(0, budget.available)
    }

    @Test fun invalidOrCancelledBatchCannotOverspendOrLeakSlots() = runBlocking {
        val budget = MeetingOutputBudget(7)
        assertTrue(budget.reserve(8).isEmpty())
        val failure = runCatching {
            budget.batch(2) { slots ->
                assertEquals(7, slots.sumOf { it.limit })
                slots.first().settle(2)
                slots.last().settle(4)
            }
        }
        assertTrue(failure.isFailure)
        assertEquals(5, budget.available)
        runCatching { budget.batch(1) { throw CancellationException() } }
        assertEquals(5, budget.available)
    }
}
