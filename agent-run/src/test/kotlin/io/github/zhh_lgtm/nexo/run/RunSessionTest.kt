package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RunSessionTest {
    private data class Result(val runId: String, val ok: Boolean)

    @Test fun uncommittedEventDoesNotLeakIntoReconnectReplay() {
        val session = newSession(recordEvent = { if (it == "uncommitted") error("storage") })
        session.emit("ok")
        assertThrows(IllegalStateException::class.java) { session.emit("uncommitted") }
        val replay = mutableListOf<String>()
        assertTrue(session.attach({ replay.add(it) }, {}, {}))
        assertEquals(listOf("ok"), replay)
    }

    @Test fun cancellationRejectsAWrongOwnerAndMapsWriteFailureBeforePublication() {
        var writes = 0
        val session = newSession(recordTerminal = { writes++; error("storage") })
        val delivered = mutableListOf<Result>()
        session.attach({}, { delivered += it }, {})
        assertThrows(IllegalArgumentException::class.java) {
            session.cancel({ _, _ -> Result("other", true) }, {}, {})
        }
        assertFalse(session.isCommitting)
        assertTrue(session.cancel({ _, _ -> Result("run", true) }, {}, {}))
        assertEquals(1, writes)
        assertEquals(Result("run", false), delivered.single())
        assertEquals(delivered.single(), session.terminalResult)
    }

    @Test fun suspensionClaimsTheLastCommittedTranscriptAndContextOnce() = runBlocking {
        val session = newSession()
        session.updateTranscript(listOf("latest"))
        session.updateContext("context")
        val result = Result("run", true)
        var persisted = false
        assertTrue(session.suspendForApproval(
            createResult = { transcript, context ->
                assertEquals(listOf("latest"), transcript)
                assertEquals("context", context)
                result
            },
            recordSuspension = { transcript, context ->
                session.updateTranscript(listOf("late"))
                assertEquals(session.transcript, transcript)
                assertEquals(session.contextSnapshot, context)
                persisted = true
            },
            beforePublish = { assertTrue(persisted); assertTrue(it === result) },
            stopObserving = {},
        ))
    }

    @Test fun failedSuspensionStillReleasesAndPublishesExactlyOnce() {
        val events = mutableListOf<String>()
        val session = newSession(recordTerminal = { events += "failed" },
            beforeTerminalPublish = { events += "released" })
        session.attach({}, { error("dead client") }, {})
        session.attach({}, { events += "result:${it.ok}" }, {})
        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                session.suspendForApproval({ _, _ -> Result("run", true) }, { _, _ -> error("storage") },
                    { events += "invalid checkpoint" }, { events += "observer" })
            }
        }
        assertEquals("storage", thrown.message)
        assertFalse(session.isCommitting)
        assertTrue(session.isTerminal)
        assertFalse(session.attach({}, {}, {}))
        assertEquals(Result("run", false), session.terminalResult)
        assertEquals(listOf("failed", "observer", "released", "result:false"), events)
    }

    @Test fun throwingCompletionHooksCannotSuppressSubscribers() {
        val events = mutableListOf<String>()
        val session = newSession(beforeTerminalPublish = { events += "released"; error("lease") })
        session.attach({}, { events += "client" }, {})
        assertThrows(IllegalStateException::class.java) {
            session.complete(Result("run", true), { error("outbox") }, { error("telemetry") }, { error("observer") })
        }
        assertTrue(session.isTerminal)
        assertEquals(listOf("released", "client"), events)
    }

    @Test
    fun attachmentDuringCommitReplaysHistoryThenReceivesThePersistedOutcome() {
        val deliveries = mutableListOf<String>()
        val failed = Result("run", false)
        val session = newSession(
            recordTerminal = { throw IllegalStateException("test ledger failure") },
            beforeTerminalPublish = { deliveries += "released" },
        )
        session.emit("first")
        session.emit("live only")

        assertTrue(session.complete(
            Result("run", true),
            persistResult = { committed ->
                assertEquals(failed, committed)
                assertTrue(session.isCommitting)
                assertFalse(session.emit("late event"))
                assertFalse(session.cancel({ _, _ -> error("Commit already owns the run") }, {}, {}))
                assertTrue(session.attach(
                    { deliveries += it },
                    { deliveries += "result:${it.ok}" },
                    { deliveries += "replay complete" },
                ))
                deliveries += "persisted"
            },
            finish = { deliveries += "finished" },
            stopObserving = { deliveries += "stopped observing" },
        ))

        assertEquals(failed, session.terminalResult)
        assertEquals(
            listOf("first", "replay complete", "persisted", "finished", "stopped observing", "released", "result:false"),
            deliveries,
        )
        assertFalse(session.attach({}, {}, {}))
    }

    @Test
    fun wrongRunCannotConsumeTerminalClaimAndCancellationUsesLastCommittedCheckpoint() {
        val writes = mutableListOf<Pair<List<String>, String?>>()
        val session = newSession(recordCheckpoint = { transcript, context -> writes += transcript to context })
        session.updateTranscript(listOf("user input"))
        session.updateContext("context")

        assertThrows(IllegalArgumentException::class.java) {
            session.complete(Result("another-run", true), {}, {}, {})
        }
        assertFalse(session.isCommitting)
        assertTrue(session.cancel(
            createResult = { transcript, context ->
                assertEquals(listOf("user input"), transcript)
                assertEquals("context", context)
                Result("run", false)
            },
            stop = {},
            finish = {},
        ))
        session.updateTranscript(listOf("late input"))
        assertEquals(listOf(listOf("user input") to null, listOf("user input") to "context"), writes)
        assertEquals(Result("run", false), session.terminalResult)
    }

    @Test
    fun isTerminalFlagReadsLockFreeWhileCheckpointHoldsSessionLock() {
        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val session = newSession(recordCheckpoint = { _, _ ->
            lockAcquired.countDown()
            assertTrue(releaseLock.await(5, TimeUnit.SECONDS))
        })
        val worker = Thread { session.updateTranscript(listOf("persisting")) }
        worker.start()
        try {
            assertTrue(lockAcquired.await(2, TimeUnit.SECONDS))
            val readCompleted = AtomicBoolean(false)
            val reader = Thread {
                assertFalse(session.isTerminalFlag)
                assertFalse(session.isTerminal)
                readCompleted.set(true)
            }
            reader.start()
            reader.join(500)
            assertTrue("isTerminalFlag must not block behind recordCheckpoint lock", readCompleted.get())
        } finally {
            releaseLock.countDown()
            worker.join(2_000)
        }
        assertTrue(session.complete(Result("run", true), {}, {}, {}))
        assertTrue(session.isTerminalFlag)
        assertTrue(session.isTerminal)
    }

    @Test
    fun agentTurnDriverClosesOnlyOutstandingCallsBeforeRethrowingApprovalSuspension() = runBlocking {
        val approval = PendingApprovalRequest(
            approvalId = "apr-driver-1",
            runId = RunId("run-driver-1"),
            toolName = "terminal",
            origin = "local_chat",
            riskClass = "WRITE",
            summaryJson = "{}",
            createdAtMs = 1L,
            expiresAtMs = 60_000L,
        )
        var suspendedReply: AgentTurnDriver.Reply<String, String>? = null
        val suspendedReceipts = mutableListOf<String>()
        val pending = mutableListOf<String>()
        val host = object : AgentTurnDriver.Host<String, String, String, String> {
            override suspend fun beforeRound(round: Int) = Unit
            override suspend fun consumeSteering() = false
            override suspend fun consumeSteeringOrSeal() = false
            override suspend fun advanceWorkflow() = false
            override suspend fun requestModel(round: Int) =
                AgentTurnDriver.Reply(round = round, present = true, body = "assistant-with-tools", calls = listOf("call-1", "call-2"))
            override suspend fun publishAssistant(reply: AgentTurnDriver.Reply<String, String>) { suspendedReply = reply }
            override suspend fun publishTranscript() = Unit
            override suspend fun executeTools(
                reply: AgentTurnDriver.Reply<String, String>,
                onReceipt: suspend (String) -> Unit,
            ): List<String> {
                onReceipt("done-tool-1")
                throw RunSuspendedForApprovalException(approval)
            }
            override fun callId(call: String) = call
            override fun receiptCallId(receipt: String) = receipt.removePrefix("done-tool-").let { "call-$it" }
            override suspend fun rollbackAssistant(reply: AgentTurnDriver.Reply<String, String>) = error("unexpected rollback")
            override suspend fun recordPending(call: String) { pending += call }
            override suspend fun recordReceipt(receipt: String) { suspendedReceipts += receipt }
            override suspend fun attachToolObservations(round: Int, receipts: List<String>) = Unit
            override fun unanswered(receipt: String) = false
            override fun fileCheck(receipt: String): RunTurnContinuation.FileCheck? = null
            override suspend fun checkStopped() = Unit
            override suspend fun guideOnUnchangedFiles() = Unit
            override fun fail(reason: AgentTurnDriver.Failure): Nothing = error(reason.name)
            override suspend fun enforceWorkflowCompletion() = Unit
            override fun terminalContent(reply: AgentTurnDriver.Reply<String, String>) = reply.body
            override suspend fun finish(reply: AgentTurnDriver.Reply<String, String>, content: String) = content
        }
        val thrown = runCatching {
            AgentTurnDriver.run(initialRound = 1, acceptsSteering = false, trackFileChecks = false, host = host)
        }.exceptionOrNull()
        assertTrue(thrown is RunSuspendedForApprovalException)
        assertEquals("assistant-with-tools", suspendedReply?.body)
        assertEquals(listOf("done-tool-1"), suspendedReceipts)
        assertEquals(listOf("call-2"), pending)
    }

    private fun newSession(
        recordEvent: (String) -> Unit = {},
        recordCheckpoint: (List<String>, String?) -> Unit = { _, _ -> },
        recordTerminal: (Result) -> Unit = {},
        beforeTerminalPublish: (Result) -> Unit = {},
    ): RunSession<String, Result, List<String>, String> = RunSession(
        runId = "run",
        initialTranscript = emptyList(),
        resultRunId = Result::runId,
        projectForReplay = { it },
        replacePreviousWithSameKey = { null },
        mergeAdjacent = { _, _ -> null },
        isLiveOnly = { it == "live only" },
        admitEvent = { true },
        observeEvent = {},
        recordEvent = recordEvent,
        recordCheckpoint = recordCheckpoint,
        recordTerminal = recordTerminal,
        terminalRecordFailure = { result, _ -> result.copy(ok = false) },
        beforeTerminalPublish = beforeTerminalPublish,
        afterTerminalPublish = {},
    )
}
