package io.github.mangi.nexo.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunSettlementPolicyTest {
    @Test
    fun pendingDeleteCommitsOnlyWhenResultWasSavedAndAcknowledged() {
        assertEquals(
            AgentRunSettlementPolicy.PendingDeleteResolution.COMMIT,
            decision(pendingDelete = true, resultSaved = true, acknowledged = true).pendingDeleteResolution,
        )
        assertEquals(
            AgentRunSettlementPolicy.PendingDeleteResolution.ABORT,
            decision(pendingDelete = true, resultSaved = false, acknowledged = true).pendingDeleteResolution,
        )
        assertEquals(
            AgentRunSettlementPolicy.PendingDeleteResolution.ABORT,
            decision(pendingDelete = true, resultSaved = true, acknowledged = false).pendingDeleteResolution,
        )
    }

    @Test
    fun continuationRequiresSavedResultAndNoGoalEditOrOtherActiveRun() {
        assertTrue(decision().mayContinue)
        assertFalse(decision(resultSaved = false).mayContinue)
        assertFalse(decision(resumeQueue = false).mayContinue)
        assertFalse(decision(pendingGoalEdit = true).mayContinue)
        assertFalse(decision(activeRunExists = true).mayContinue)
    }

    @Test
    fun unconfirmedQueuedReceiptBlocksAdvanceButEmptyQueueDoesNot() {
        assertEquals(
            AgentRunSettlementPolicy.QueueAction.BLOCKED_BY_UNCONFIRMED_RECEIPT,
            AgentRunSettlementPolicy.queueAction(hasQueuedMessages = true, hasUnconfirmedQueueMessage = true),
        )
        assertEquals(
            AgentRunSettlementPolicy.QueueAction.NONE,
            AgentRunSettlementPolicy.queueAction(hasQueuedMessages = false, hasUnconfirmedQueueMessage = false),
        )
        assertEquals(
            AgentRunSettlementPolicy.QueueAction.ADVANCE,
            AgentRunSettlementPolicy.queueAction(hasQueuedMessages = true, hasUnconfirmedQueueMessage = false),
        )
    }

    @Test
    fun explicitRuntimeAndSettlementStopsAreCombinedForQueuePolicy() {
        assertTrue(decision(explicitlyStoppedByUser = true).stoppedByUser)
        assertTrue(decision(stoppedDuringSettlement = true).stoppedByUser)
        assertTrue(decision(stoppedResultError = true).stoppedByUser)
        assertFalse(decision().stoppedByUser)
    }

    @Test
    fun autoTitleRequiresSuccessfulUnpausedNonblankChatAndNoUserStop() {
        assertTrue(decision().shouldScheduleAutoTitle)
        assertFalse(decision(autoTitleRequested = false).shouldScheduleAutoTitle)
        assertFalse(decision(chatOperation = false).shouldScheduleAutoTitle)
        assertFalse(decision(resultOk = false).shouldScheduleAutoTitle)
        assertFalse(decision(resultPaused = true).shouldScheduleAutoTitle)
        assertFalse(decision(resultContentNonBlank = false).shouldScheduleAutoTitle)
        assertFalse(decision(explicitlyStoppedByUser = true).shouldScheduleAutoTitle)
        assertFalse(decision(stoppedDuringSettlement = true).shouldScheduleAutoTitle)
    }

    private fun decision(
        pendingDelete: Boolean = false,
        resultSaved: Boolean = true,
        acknowledged: Boolean = true,
        resumeQueue: Boolean = true,
        pendingGoalEdit: Boolean = false,
        activeRunExists: Boolean = false,
        autoTitleRequested: Boolean = true,
        chatOperation: Boolean = true,
        resultOk: Boolean = true,
        resultPaused: Boolean = false,
        resultContentNonBlank: Boolean = true,
        explicitlyStoppedByUser: Boolean = false,
        stoppedDuringSettlement: Boolean = false,
        stoppedResultError: Boolean = false,
    ) = AgentRunSettlementPolicy.decide(
        pendingDelete = pendingDelete,
        resultSaved = resultSaved,
        acknowledged = acknowledged,
        resumeQueue = resumeQueue,
        pendingGoalEdit = pendingGoalEdit,
        activeRunExists = activeRunExists,
        autoTitleRequested = autoTitleRequested,
        chatOperation = chatOperation,
        resultOk = resultOk,
        resultPaused = resultPaused,
        resultContentNonBlank = resultContentNonBlank,
        explicitlyStoppedByUser = explicitlyStoppedByUser,
        stoppedDuringSettlement = stoppedDuringSettlement,
        stoppedResultError = stoppedResultError,
    )
}
