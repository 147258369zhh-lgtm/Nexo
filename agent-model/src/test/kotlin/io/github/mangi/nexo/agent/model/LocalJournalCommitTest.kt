package io.github.mangi.nexo.agent.model

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalJournalCommitTest {
    private class Disk : GgufRequestJournalPersistence, MnnRequestJournalPersistence,
        LiteRtRunJournal.Persistence, EmbeddingRequestPersistence {
        var bytes: String? = null
        var failing = true
        override fun read() = bytes
        override fun write(value: String) {
            if (failing) throw IOException("disk full")
            bytes = value
        }
    }

    private val digest = "a".repeat(64)

    @Test fun ggufFailedAdmissionDoesNotEvictAnOlderTerminalReceipt() {
        val disk = Disk().apply { failing = false }
        val journal = GgufRequestJournal(disk, maxEntries = 1)
        journal.admit("previous", "model", digest)
        journal.finish("previous", GgufRequestOutcome.SUCCESS)
        disk.failing = true
        assertThrows(IOException::class.java) { journal.admit("next", "model", digest) }
        assertNull(journal.record("next"))
        assertEquals(GgufRequestOutcome.SUCCESS, journal.record("previous")?.outcome)
        disk.failing = false
        assertEquals(GgufRequestAdmission.NEW, journal.admit("next", "model", digest))
    }

    @Test fun liteRtFailedAdmissionCanRetry() {
        val disk = Disk()
        val journal = LiteRtRunJournal(disk)
        assertThrows(IOException::class.java) { journal.admit("run", "model", digest) }
        disk.failing = false
        assertEquals(LiteRtRunAdmission.NEW, journal.admit("run", "model", digest))
    }

    @Test fun mnnFailedCompletionDoesNotClaimSuccess() {
        val disk = Disk().apply { failing = false }
        val journal = MnnRequestJournal(disk)
        journal.admit(MnnIpcRequest("run", "model", "", "[]"))
        disk.failing = true
        assertThrows(IOException::class.java) { journal.finish("run", MnnRequestOutcome.SUCCESS) }
        assertEquals(MnnRequestOutcome.RUNNING, journal.record("run")?.outcome)
        disk.failing = false
        assertTrue(journal.finish("run", MnnRequestOutcome.SUCCESS))
        assertEquals(MnnRequestOutcome.SUCCESS, MnnRequestJournal(disk).record("run")?.outcome)
    }

    @Test fun embeddingFailedBulkUpdateRetainsBothRunningRequests() {
        val disk = Disk().apply { failing = false }
        val ledger = EmbeddingRequestLedger(persistence = disk)
        val request = EmbeddingRequest("one", "model", digest, "/model", "/cache", "CPU", 2, "hello")
        ledger.admit(request)
        ledger.admit(request.copy(requestId = "two"))
        disk.failing = true
        assertThrows(IOException::class.java) { ledger.markActiveUnknown("model") }
        disk.failing = false
        assertEquals(2, ledger.markActiveUnknown("model"))
        assertEquals(EmbeddingRequestOutcome.UNKNOWN, EmbeddingRequestLedger(persistence = disk).outcome("two"))
    }
}
