package io.github.zhh_lgtm.nexo.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApprovalWaitingCardTest {
    private val first = ConversationPendingActionItem(PendingActionKind.Approval, "A", "Review", "run")
    private val second = first.copy(id = "B", runId = "run-resume-2")
    private val tasks = listOf(first, second, first.copy(kind = PendingActionKind.Input))

    @Test
    fun resolvesOnlyMatchingPendingApprovalAndNeverReassignsExpiredCard() {
        assertEquals(first, tasks.approvalForNotice("A", "assistant-run-approval"))
        assertNull(listOf(second).approvalForNotice("A", "assistant-run-resume-2-approval"))
        assertNull(emptyList<ConversationPendingActionItem>().approvalForNotice("A", "assistant-run-approval"))
    }

    @Test
    fun codeOnlyReceiptsRequireAnUnambiguousExactRun() {
        assertEquals(first, tasks.approvalForNotice(null, "assistant-run-approval"))
        assertEquals(second, tasks.approvalForNotice(null, "assistant-run-resume-2-approval"))
        assertNull((tasks + first.copy(id = "C")).approvalForNotice(null, "assistant-run-approval"))
        assertNull(tasks.approvalForNotice(null, "assistant-another-run-approval"))
    }
}
