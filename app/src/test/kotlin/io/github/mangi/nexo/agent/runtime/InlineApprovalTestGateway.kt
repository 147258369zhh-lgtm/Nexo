package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.flow.emptyFlow

/** Test fixture for an inline owner that retries the same call on the original run. */
internal object InlineApprovalTestGateway : RunGateway {
    override suspend fun submit(submission: RunSubmission) = error("Unexpected submission")
    override fun events(runId: RunId, afterSequence: Long) = emptyFlow<RunEventEnvelope>()
    override suspend fun command(runId: RunId, command: RunCommand) =
        RunCommandResult(true, runId, RunState.RUNNING)
    override suspend fun status(runId: RunId): RunStatusSnapshot? = null
    override suspend fun activeRuns(): List<RunStatusSnapshot> = emptyList()
}
