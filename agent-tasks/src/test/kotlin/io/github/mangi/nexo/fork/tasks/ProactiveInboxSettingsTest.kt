package io.github.mangi.nexo.fork.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProactiveInboxSettingsTest {
    private val first = ProactiveProposalEntity(
        id = "one",
        dedupKey = "first",
        category = ProactiveProposalCategory.DIGEST.name,
        urgency = ProactiveProposalUrgency.NORMAL.name,
        deliveryMode = ProactiveDeliveryMode.CARD_ONLY.name,
        status = ProactiveProposalStatus.PENDING.name,
        title = "Digest",
        shortSummary = "Today",
        actionType = ProactiveActions.ACTION_OPEN_DIGEST,
        actionPayloadJson = "{}",
        createdAt = 10,
        expiresAt = 30,
    )

    @Test fun inboxSeparatesOnlySilentBatchesAndKeepsSourceOrder() {
        val silent = first.copy(id = "two", deliveryMode = ProactiveDeliveryMode.DIGEST_BATCH.name)
        val unknown = first.copy(id = "three", deliveryMode = "future")
        val (primary, batch) = groupInboxProposals(listOf(first, silent, unknown))
        assertEquals(listOf(first, unknown), primary)
        assertEquals(listOf(silent), batch)
    }

    @Test fun onlyExecutedResultsCanRequestNavigation() {
        val action = ProactiveUiAction.OpenDigest("title", "body")
        val executed: ProactiveExecutionResult = ProactiveExecutionResult.Executed("done", first, action)
        assertEquals(action, executed.uiAction)
        val others = listOf(
            ProactiveExecutionResult.PendingApproval("id", "pending"),
            ProactiveExecutionResult.Denied("denied"),
            ProactiveExecutionResult.NotFound(),
        )
        assertEquals(listOf("pending", "denied", "建议已失效"), others.map { it.message })
        others.forEach { assertNull(it.uiAction) }
    }
}
