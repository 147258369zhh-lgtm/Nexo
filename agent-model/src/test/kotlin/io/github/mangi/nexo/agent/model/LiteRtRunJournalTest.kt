package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtRunJournalTest {
    private class Store(var raw: String? = null) : LiteRtRunJournal.Persistence {
        override fun read() = raw
        override fun write(value: String) { raw = value }
    }

    private fun digest(run: String = "litert:session:request") =
        LiteRtRunJournal.digest(run, "model", "system", "[{\"role\":\"user\",\"content\":\"hello\"}]", 128, false)

    @Test fun requestIdIsSessionScopedAndDistinctPerProviderCall() {
        assertEquals("litert:session:call-1", LiteRtRunJournal.runId("session", "call-1"))
        assertTrue(LiteRtRunJournal.runId("session", "call-1") != LiteRtRunJournal.runId("session", "call-2"))
        assertTrue(LiteRtRunJournal.runId("session-A", "call-1") != LiteRtRunJournal.runId("session-B", "call-1"))
    }

    @Test fun sameRequestIsNeverAdmittedTwiceAndDigestConflictsAreRejected() {
        val journal = LiteRtRunJournal(Store())
        val run = "litert:session:request"
        assertEquals(LiteRtRunAdmission.NEW, journal.admit(run, "model", digest()))
        assertEquals(LiteRtRunAdmission.DUPLICATE_IN_FLIGHT, journal.admit(run, "model", digest()))
        assertEquals(LiteRtRunAdmission.ID_CONFLICT, journal.admit(run, "model", "0".repeat(64)))
        assertTrue(journal.finish(run, LiteRtRunOutcome.SUCCESS))
        assertEquals(LiteRtRunAdmission.TERMINAL_NO_REPLAY, journal.admit(run, "model", digest()))
    }

    @Test fun unknownOrRestartedRunCannotBeReplayedAndPromptIsNotPersisted() {
        val store = Store()
        val run = "litert:session:request"
        val journal = LiteRtRunJournal(store)
        assertEquals(LiteRtRunAdmission.NEW, journal.admit(run, "model", digest()))
        assertFalse(store.raw.orEmpty().contains("hello"))
        assertTrue(journal.markUnknown(run))
        assertEquals(LiteRtRunAdmission.TERMINAL_NO_REPLAY, LiteRtRunJournal(store).admit(run, "model", digest()))

        val interrupted = Store()
        LiteRtRunJournal(interrupted).admit(run, "model", digest())
        val recovered = LiteRtRunJournal(interrupted)
        assertEquals(LiteRtRunOutcome.UNKNOWN, recovered.record(run)?.outcome)
        assertEquals(LiteRtRunAdmission.TERMINAL_NO_REPLAY, recovered.admit(run, "model", digest()))
    }
}
