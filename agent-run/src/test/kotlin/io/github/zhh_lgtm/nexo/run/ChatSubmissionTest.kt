package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.run.ChatSubmission.Route
import io.github.zhh_lgtm.nexo.run.ChatSubmissionDelivery.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSubmissionTest {
    @Test fun editsAndBlockedDraftsNeverRequestAttachmentPermission() {
        fun route(loaded: Boolean = true, compacting: Boolean = false, deleting: Boolean = false,
            hasContent: Boolean = true, streaming: Boolean = false, editing: Boolean = false,
            files: () -> Boolean = { error("file policy must not be called") }) =
            ChatSubmission.route(loaded, compacting, deleting, hasContent, streaming, editing, files)

        assertEquals(Route.REJECT, route(loaded = false))
        assertEquals(Route.REJECT, route(compacting = true))
        assertEquals(Route.REJECT, route(deleting = true, editing = true))
        assertEquals(Route.REJECT, route(hasContent = false))
        assertEquals(Route.EDIT_IN_PLACE, route(editing = true))
        assertEquals(Route.FILES_UNAVAILABLE, route(streaming = true, editing = true) { false })
        assertEquals(Route.ENQUEUE, route(streaming = true) { true })
        assertEquals(Route.SEND, route { true })
    }

    @Test fun settlementWaitsForAdmissionAndDoesNotReplayAnUnconfirmedSend() = runBlocking {
        val result = CompletableDeferred<Outcome>()
        val removed = mutableListOf<Pair<String, String>>()
        val delivery = ChatSubmissionDelivery(this, { _, _ -> true }, { chat, id -> removed += chat to id })
        delivery.submit("A", "run-A", "item-1") { result.await() }
        assertTrue(delivery.isPending("item-1"))
        delivery.submit("A", "run-A", "item-2") { error("pending delivery must not be duplicated") }
        val settled = async(start = CoroutineStart.UNDISPATCHED) { delivery.finish("run-A") }
        assertFalse(settled.isCompleted)
        delivery.submit("B", "run-B", "item-3") { Outcome.ACCEPTED }
        assertNull(delivery.finish("run-B"))
        result.complete(Outcome.UNAVAILABLE)
        assertEquals("item-1", settled.await())
        assertEquals(listOf("B" to "item-3"), removed)
        assertFalse(delivery.isPending("item-1"))
    }

    @Test fun receiptDuringIpcWinsEvenWhenTheIpcLaterTimesOut() = runBlocking {
        val result = CompletableDeferred<Outcome>()
        val queued = mutableSetOf("A" to "item")
        val delivery = ChatSubmissionDelivery(this, { chat, id -> chat to id in queued }, { chat, id -> queued.remove(chat to id) })
        delivery.submit("A", "run", "item") { result.await() }
        delivery.received("run", "item") { "A" }
        result.complete(Outcome.UNAVAILABLE)
        assertNull(delivery.finish("run"))
        assertTrue(queued.isEmpty())
    }

    @Test fun declinedItemsCanBeRetriedButUnconfirmedItemsNeedTheirOwnReceipt() = runBlocking {
        val removed = mutableListOf<String>()
        val delivery = ChatSubmissionDelivery(this, { _, _ -> true }, { _, id -> removed += id })
        delivery.submit("A", "run", "item") { Outcome.NOT_ACCEPTING }
        assertNull(delivery.finish("run"))
        delivery.submit("A", "run", "item") { Outcome.UNAVAILABLE }
        kotlinx.coroutines.yield()
        delivery.received("run", "other") { "A" }
        delivery.submit("A", "run", "item") { error("unconfirmed delivery must not be duplicated") }
        delivery.received("run", "item") { "A" }
        assertNull(delivery.finish("run"))
        assertEquals(listOf("other", "item"), removed)
    }
}
