package io.github.mangi.nexo.application.conversation

import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.ItemId
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import org.junit.Assert.*
import org.junit.Test

class ManualRetryReviewTest {
    private val begin = ExecutionFact("start", RunEventType.RUN_CREATED, 1)
    private val end = ExecutionFact("end", RunEventType.RUN_CANCELLED, 5)
    private fun call(name: String, success: Boolean? = true) = listOf(
        ExecutionFact("start-tool", RunEventType.TOOL_ITEM_STARTED, 2, itemId = ItemId("item-1"), toolName = name),
        ExecutionFact("end-tool", RunEventType.TOOL_ITEM_COMPLETED, 3, itemId = ItemId("item-1"), toolName = name, success = success),
    )
    private fun review(events: List<ExecutionFact>) =
        ManualRetryReview.assess(RunState.CANCELLED, listOf(begin) + events + end, SystemNoticeCode.Stopped)

    @Test fun safeRunsNeedNoSecondConfirmation() {
        assertNull(review(emptyList()))
        assertNull(review(call("read_file")))
        assertNull(review(call("list_directory", false)))
    }

    @Test fun writesAndUncertainCallsStopBeforeLaunchRegardlessOfReportedSuccess() {
        for (success in listOf(true, false, null)) {
            assertTrue(review(call("write_file", success))?.receipts?.single()?.startsWith("write_file · ") == true)
            assertNotNull(review(call("external_unclassified", success)))
        }
        assertNotNull(review(call("read_file", null)))
        assertNotNull(review(call("read_file").take(1)))
        assertNotNull(review(call("read_file").takeLast(1)))
        assertNotNull(review(listOf(ExecutionFact("gap", RunEventType.EVENT_OVERFLOW, 3))))
        assertNotNull(ManualRetryReview.assess(RunState.RUNNING, listOf(begin), SystemNoticeCode.Stopped))
    }

    @Test fun aDisconnectedClientDoesNotReplayACompletedRun() {
        val success = listOf(begin, end.copy(type = RunEventType.RUN_SUCCEEDED))
        for (code in listOf(SystemNoticeCode.Stopped, SystemNoticeCode.Interrupted, SystemNoticeCode.RuntimeFailed)) {
            assertNotNull(ManualRetryReview.assess(RunState.SUCCEEDED, success, code))
        }
        assertNull(ManualRetryReview.assess(RunState.SUCCEEDED, success, SystemNoticeCode.EmptyResult))
        assertNotNull(ManualRetryReview.assess(RunState.CANCELLED, success, SystemNoticeCode.Stopped))
    }
}
