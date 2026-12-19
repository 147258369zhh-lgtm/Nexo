package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalEmbeddingIpcContractTest {
    private class MemoryPersistence(var value: String? = null) : EmbeddingRequestPersistence {
        override fun read() = value
        override fun write(value: String) { this.value = value }
    }
    private fun request(id: String = "embed-1", text: String = "hello") = EmbeddingRequest(
        requestId = id, modelId = "vec-model", modelSha256 = "a".repeat(64),
        modelPath = "/app/files/model.litertlm", cachePath = "/app/cache/embedding", backend = "CPU", cpuThreads = 4,
        inputText = text,
    )

    @Test fun unreadableOrAmbiguousJournalCannotBeReplacedDuringRecovery() {
        val disk = MemoryPersistence()
        EmbeddingRequestLedger(persistence = disk).admit(request())
        val original = requireNotNull(disk.value)
        val row = original.removeSurrounding("[", "]")
        for (bad in listOf("", "[", "[] trailing", "[$row,null]", "[$row,$row]",
            original.replace("RUNNING", "FUTURE"), original.replace(request().digest(), "broken"))) {
            disk.value = bad
            assertTrue(runCatching { EmbeddingRequestLedger(persistence = disk) }.isFailure)
            assertEquals(bad, disk.value)
        }
    }

    @Test fun requestIdRejectsReplayButAllowsANewInvocation() {
        val ledger = EmbeddingRequestLedger()
        val first = request()
        assertEquals(EmbeddingRequestAdmission.NEW, ledger.admit(first))
        assertEquals(EmbeddingRequestAdmission.DUPLICATE_IN_FLIGHT, ledger.admit(first))
        assertTrue(ledger.finish(first.requestId, EmbeddingRequestOutcome.SUCCESS))
        assertEquals(EmbeddingRequestAdmission.TERMINAL_NO_REPLAY, ledger.admit(first))
        assertEquals(EmbeddingRequestAdmission.NEW, ledger.admit(request(id = "embed-2")))
    }

    @Test fun requestIdCannotBeReusedForDifferentModelInputOrArtifact() {
        val ledger = EmbeddingRequestLedger()
        assertEquals(EmbeddingRequestAdmission.NEW, ledger.admit(request()))
        assertEquals(EmbeddingRequestAdmission.ID_CONFLICT, ledger.admit(request(text = "different")))
        assertEquals(EmbeddingRequestAdmission.ID_CONFLICT, ledger.admit(request().copy(modelId = "other")))
        assertEquals(EmbeddingRequestAdmission.ID_CONFLICT, ledger.admit(request().copy(modelSha256 = "b".repeat(64))))
    }

    @Test fun runningRequestRecoveredAfterProcessRestartBecomesUnknownAndCannotReplay() {
        val persistence = MemoryPersistence()
        val first = EmbeddingRequestLedger(persistence = persistence)
        val request = request()
        assertEquals(EmbeddingRequestAdmission.NEW, first.admit(request))
        val recovered = EmbeddingRequestLedger(persistence = persistence)
        assertEquals(EmbeddingRequestOutcome.UNKNOWN, recovered.outcome(request.requestId))
        assertEquals(EmbeddingRequestAdmission.TERMINAL_NO_REPLAY, recovered.admit(request))
    }

    @Test fun binderDeathOutcomeIsTerminalUnknown() {
        val ledger = EmbeddingRequestLedger()
        val request = request()
        assertEquals(EmbeddingRequestAdmission.NEW, ledger.admit(request))
        assertTrue(ledger.finish(request.requestId, EmbeddingRequestOutcome.UNKNOWN))
        assertEquals(EmbeddingRequestOutcome.UNKNOWN, ledger.outcome(request.requestId))
        assertEquals(EmbeddingRequestAdmission.TERMINAL_NO_REPLAY, ledger.admit(request))
    }
}
