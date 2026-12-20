package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentLoopHost
import io.github.mangi.nexo.agent.runtime.RunLifecycle
import io.github.zhh_lgtm.nexo.application.api.ReplayVerdict
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException

/** Approval suspension preserves the live transcript without marking the extension run finished. */
suspend fun <C> AgentLoop<C>.runAndSettle(
    compact: Boolean,
    compactionSelection: IntRange?,
    compactionSelections: List<IntRange>,
    durableSnapshot: (AgentContextSnapshot?) -> AgentContextSnapshot?,
    replayVerdict: (String) -> ReplayVerdict,
    finishExtensions: ((Boolean) -> Unit)?,
): AgentModelResponse.Text where C : RunLifecycle, C : AgentLoopHost {
    val result = try {
        budgetGuard.watch(runController).use {
            (if (compact) compactOnly(compactionSelection, compactionSelections) else this@runAndSettle.run()).also {
                budgetGuard.checkDuration()
                runController.throwIfCancelled()
            }
        }.also { runController.throwIfCancelled() }
    } catch (suspended: RunSuspendedForApprovalException) {
        onTranscript(AgentConversationCodec.transcript(transcript, 0, sensitiveToolCallIdsSnapshot()))
        contextSnapshot()?.let(onContextSnapshot)
        throw suspended
    } catch (throwable: Throwable) {
        finishExtensions?.invoke(false)
        throw AgentModelExecutionException(
            cause = runController.abortFailure ?: throwable,
            contextSnapshot = durableSnapshot(contextSnapshot()),
            reasoningContent = reasoningSnapshot(),
            transcript = AgentToolBatchRecovery.completeInterrupted(AgentConversationCodec.transcript(
                transcript,
                0,
                sensitiveToolCallIdsSnapshot(),
            ), replayVerdict),
        )
    }
    finishExtensions?.invoke(true)
    return AgentModelResponse.Text(
        content = result.content,
        contextSnapshot = durableSnapshot(contextSnapshot()),
        reasoningContent = result.reasoningContent,
        transcript = AgentConversationCodec.transcript(
            transcript,
            0,
            result.sensitiveToolCallIds,
        ),
    )
}
