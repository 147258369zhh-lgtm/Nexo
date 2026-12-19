package io.github.mangi.nexo.agent.runtime

/** Pure post-persistence decisions; state changes and side effects remain owned by AgentAppState. */
object AgentRunSettlementPolicy {
    enum class PendingDeleteResolution { NONE, COMMIT, ABORT }
    enum class QueueAction { NONE, BLOCKED_BY_UNCONFIRMED_RECEIPT, ADVANCE }

    data class Decision(
        val pendingDeleteResolution: PendingDeleteResolution,
        val mayContinue: Boolean,
        val shouldScheduleAutoTitle: Boolean,
        val stoppedByUser: Boolean,
    )

    fun decide(
        pendingDelete: Boolean,
        resultSaved: Boolean,
        acknowledged: Boolean,
        resumeQueue: Boolean,
        pendingGoalEdit: Boolean,
        activeRunExists: Boolean,
        autoTitleRequested: Boolean,
        chatOperation: Boolean,
        resultOk: Boolean,
        resultPaused: Boolean,
        resultContentNonBlank: Boolean,
        explicitlyStoppedByUser: Boolean,
        stoppedDuringSettlement: Boolean,
        stoppedResultError: Boolean,
    ): Decision {
        if (pendingDelete) {
            return Decision(
                pendingDeleteResolution = if (resultSaved && acknowledged) {
                    PendingDeleteResolution.COMMIT
                } else {
                    PendingDeleteResolution.ABORT
                },
                mayContinue = false,
                shouldScheduleAutoTitle = false,
                stoppedByUser = false,
            )
        }

        val mayContinue = resultSaved && resumeQueue && !pendingGoalEdit && !activeRunExists
        val stoppedByUser = explicitlyStoppedByUser || stoppedDuringSettlement || stoppedResultError
        val shouldScheduleAutoTitle = mayContinue && autoTitleRequested && chatOperation && resultOk &&
            !resultPaused && resultContentNonBlank && !explicitlyStoppedByUser && !stoppedDuringSettlement

        return Decision(
            pendingDeleteResolution = PendingDeleteResolution.NONE,
            mayContinue = mayContinue,
            shouldScheduleAutoTitle = shouldScheduleAutoTitle,
            stoppedByUser = stoppedByUser,
        )
    }

    fun queueAction(hasQueuedMessages: Boolean, hasUnconfirmedQueueMessage: Boolean): QueueAction = when {
        !hasQueuedMessages -> QueueAction.NONE
        hasUnconfirmedQueueMessage -> QueueAction.BLOCKED_BY_UNCONFIRMED_RECEIPT
        else -> QueueAction.ADVANCE
    }
}
