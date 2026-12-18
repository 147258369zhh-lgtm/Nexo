package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException

/** Drives a conversation through complete model rounds, settled tool batches and terminal publication. */
object AgentTurnDriver {
    data class Reply<Body, Call>(val round: Int, val present: Boolean, val body: Body, val calls: List<Call>)

    enum class Failure { WORKFLOW_SETUP_INCOMPLETE, WORKFLOW_INPUT_UNANSWERED, FILE_CHECKS_NO_PROGRESS }

    interface Host<Body, Call, Receipt, Result> {
        suspend fun beforeRound(round: Int)
        suspend fun consumeSteering(): Boolean
        suspend fun consumeSteeringOrSeal(): Boolean
        suspend fun advanceWorkflow(): Boolean
        suspend fun requestModel(round: Int): Reply<Body, Call>
        suspend fun publishAssistant(reply: Reply<Body, Call>)
        suspend fun publishTranscript()
        suspend fun executeTools(reply: Reply<Body, Call>, onReceipt: suspend (Receipt) -> Unit): List<Receipt>
        fun callId(call: Call): String
        fun receiptCallId(receipt: Receipt): String
        suspend fun rollbackAssistant(reply: Reply<Body, Call>)
        suspend fun recordPending(call: Call)
        suspend fun recordReceipt(receipt: Receipt)
        suspend fun attachToolObservations(round: Int, receipts: List<Receipt>)
        fun unanswered(receipt: Receipt): Boolean
        fun fileCheck(receipt: Receipt): RunTurnContinuation.FileCheck?
        suspend fun checkStopped()
        suspend fun guideOnUnchangedFiles()
        fun fail(reason: Failure): Nothing
        suspend fun enforceWorkflowCompletion()
        fun terminalContent(reply: Reply<Body, Call>): String
        suspend fun finish(reply: Reply<Body, Call>, content: String): Result
    }

    suspend fun <Body, Call, Receipt, Result> run(
        initialRound: Int,
        acceptsSteering: Boolean,
        trackFileChecks: Boolean,
        host: Host<Body, Call, Receipt, Result>,
    ): Result {
        val continuation = RunTurnContinuation()
        var round = initialRound
        while (true) {
            host.beforeRound(round)
            continuation.consumeSteering(acceptsSteering) { host.consumeSteering() }
            val reply = host.requestModel(round)
            round = reply.round

            if (!reply.present && reply.calls.isEmpty()) {
                if (!(acceptsSteering && host.consumeSteering()) && !host.advanceWorkflow()) {
                    host.fail(Failure.WORKFLOW_SETUP_INCOMPLETE)
                }
                round++
                continue
            }

            host.publishAssistant(reply)
            if (reply.calls.isNotEmpty()) {
                // Store the assistant's requested calls before an approval gate or any tool side effect.
                host.publishTranscript()
                val completedReceipts = mutableListOf<Receipt>()
                val receipts = try {
                    host.executeTools(reply) { receipt ->
                        completedReceipts += receipt
                        host.recordReceipt(receipt)
                        host.publishTranscript()
                    }
                } catch (suspended: RunSuspendedForApprovalException) {
                    try {
                        if (completedReceipts.isEmpty()) {
                            host.rollbackAssistant(reply)
                        } else {
                            val settled = completedReceipts.mapTo(hashSetOf(), host::receiptCallId)
                            for (call in reply.calls) {
                                if (host.callId(call) !in settled) host.recordPending(call)
                            }
                        }
                        host.publishTranscript()
                    } catch (failure: Exception) {
                        // A checkpoint failure must never send a waiting run through model retry.
                        if (failure !== suspended) suspended.addSuppressed(failure)
                    }
                    throw suspended
                }
                host.publishTranscript()
                host.attachToolObservations(round, receipts)
                host.publishTranscript()
                if (receipts.any(host::unanswered)) host.fail(Failure.WORKFLOW_INPUT_UNANSWERED)
                if (trackFileChecks) {
                    when (continuation.afterFileCheckBatch(
                        receipts.map(host::fileCheck),
                        beforeStop = { host.checkStopped() },
                        consumePending = { host.consumeSteering() },
                    )) {
                        RunTurnContinuation.ToolBatchProgress.GUIDE -> host.guideOnUnchangedFiles()
                        RunTurnContinuation.ToolBatchProgress.STOP -> host.fail(Failure.FILE_CHECKS_NO_PROGRESS)
                        RunTurnContinuation.ToolBatchProgress.CONTINUE -> Unit
                    }
                }
                round++
                continue
            }

            // Publish a natural assistant reply before checking for any steering or following workflow step.
            host.publishTranscript()
            if (continuation.afterModelReply(
                acceptsSteering,
                consumePending = { host.consumeSteering() },
                advanceWorkflow = { host.advanceWorkflow() },
                consumeOrSeal = { host.consumeSteeringOrSeal() },
            )) {
                round++
                continue
            }
            host.enforceWorkflowCompletion()
            val content = host.terminalContent(reply)
            host.publishTranscript()
            return host.finish(reply, content)
        }
    }
}
