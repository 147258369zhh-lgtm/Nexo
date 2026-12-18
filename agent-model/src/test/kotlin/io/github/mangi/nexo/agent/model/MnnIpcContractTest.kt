package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MnnIpcContractTest {
    private class MemoryPersistence(var value: String? = null) : MnnRequestJournalPersistence {
        override fun read() = value
        override fun write(value: String) { this.value = value }
    }

    private fun request(runId: String = "run-1", messages: String = "[{\"role\":\"user\",\"content\":\"hello\"}]") =
        MnnIpcRequest(runId, "model-7", "system", messages)

    @Test fun `same session permits later rounds but retries of a round keep the same id`() {
        val store = MemoryPersistence()
        val journal = MnnRequestJournal(store)
        fun requestFor(requestId: String, messages: String): MnnIpcRequest = request(
            runId = MnnIpcRequest.runId("session-1", requestId), messages = messages,
        )
        val roundOne = requestFor("call-1", "[{\"role\":\"user\",\"content\":\"first\"}]")
        assertEquals(MnnRequestAdmission.NEW, journal.admit(roundOne))
        assertTrue(journal.finish(roundOne.runId, MnnRequestOutcome.SUCCESS))
        assertEquals(MnnRequestAdmission.TERMINAL_NO_REPLAY, journal.admit(requestFor("call-1", roundOne.messagesJson)))

        val roundTwo = requestFor("call-2", "[{\"role\":\"user\",\"content\":\"second\"}]")
        assertTrue(roundOne.runId != roundTwo.runId)
        assertEquals(MnnRequestAdmission.NEW, journal.admit(roundTwo))
    }

    @Test fun `request admission is idempotently denied while active and after every terminal outcome`() {
        val journal = MnnRequestJournal(MemoryPersistence())
        assertEquals(MnnRequestAdmission.NEW, journal.admit(request()))
        assertEquals(MnnRequestAdmission.DUPLICATE_IN_FLIGHT, journal.admit(request()))
        assertTrue(journal.finish("run-1", MnnRequestOutcome.SUCCESS))
        assertEquals(MnnRequestAdmission.TERMINAL_NO_REPLAY, journal.admit(request()))
        assertEquals(MnnRequestOutcome.SUCCESS, journal.record("run-1")?.outcome)
    }

    @Test fun `request id bound to exact payload and model`() {
        val journal = MnnRequestJournal(MemoryPersistence())
        assertEquals(MnnRequestAdmission.NEW, journal.admit(request()))
        assertEquals(MnnRequestAdmission.ID_CONFLICT, journal.admit(request(messages = "different")))
        assertEquals(MnnRequestAdmission.ID_CONFLICT, journal.admit(request().copy(recordId = "other-model")))
    }

    @Test fun `binder death unknown is terminal and cannot be replayed`() {
        val store = MemoryPersistence()
        val journal = MnnRequestJournal(store)
        assertEquals(MnnRequestAdmission.NEW, journal.admit(request()))
        assertTrue(journal.markUnknown("run-1"))
        assertFalse(journal.finish("run-1", MnnRequestOutcome.SUCCESS))
        assertEquals(MnnRequestAdmission.TERMINAL_NO_REPLAY, journal.admit(request()))
        assertEquals(MnnRequestOutcome.UNKNOWN, MnnRequestJournal(store).record("run-1")?.outcome)
    }

    @Test fun `a running request recovered after process death becomes unknown`() {
        val store = MemoryPersistence()
        assertEquals(MnnRequestAdmission.NEW, MnnRequestJournal(store).admit(request()))
        val recovered = MnnRequestJournal(store)
        assertEquals(MnnRequestOutcome.UNKNOWN, recovered.record("run-1")?.outcome)
        assertEquals("PROCESS_RESTARTED", recovered.record("run-1")?.detailCode)
        assertEquals(MnnRequestAdmission.TERMINAL_NO_REPLAY, recovered.admit(request()))
    }

    @Test fun `payload is not persisted and terminal state accepts only first transition`() {
        val store = MemoryPersistence()
        val journal = MnnRequestJournal(store)
        journal.admit(request())
        assertNull(store.value?.takeIf { it.contains("hello") })
        assertTrue(journal.finish("run-1", MnnRequestOutcome.CANCELED))
        assertFalse(journal.finish("run-1", MnnRequestOutcome.FAILED))
        assertNotNull(journal.record("run-1"))
        assertEquals(MnnRequestOutcome.CANCELED, journal.record("run-1")?.outcome)
    }
}
