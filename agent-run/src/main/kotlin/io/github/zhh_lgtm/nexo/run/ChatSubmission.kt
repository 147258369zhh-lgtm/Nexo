package io.github.zhh_lgtm.nexo.run

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Selects the composer action before the host acquires a conversation or starts a run. */
object ChatSubmission {
    enum class Route { REJECT, EDIT_IN_PLACE, FILES_UNAVAILABLE, ENQUEUE, SEND }

    fun route(
        loaded: Boolean,
        compacting: Boolean,
        deleting: Boolean,
        hasContent: Boolean,
        streaming: Boolean,
        preserveFollowingMessages: Boolean,
        filesAllowed: () -> Boolean,
    ): Route = when {
        !loaded || compacting || deleting || !hasContent -> Route.REJECT
        !streaming && preserveFollowingMessages -> Route.EDIT_IN_PLACE
        !filesAllowed() -> Route.FILES_UNAVAILABLE
        streaming -> Route.ENQUEUE
        else -> Route.SEND
    }
}

/** Owned by the chat UI scope. The host sends the IPC and updates the specified conversation's queue. */
class ChatSubmissionDelivery(
    private val scope: CoroutineScope,
    private val isQueued: (conversationId: String, queueId: String) -> Boolean,
    private val removeAccepted: (conversationId: String, queueId: String) -> Unit,
) {
    enum class Outcome { ACCEPTED, NOT_ACCEPTING, UNAVAILABLE }

    private data class Pending(val queueId: String, val job: Job)
    private val pending = mutableMapOf<String, Pending>()
    private val unconfirmed = mutableMapOf<String, String>()

    fun isPending(queueId: String): Boolean = pending.values.any { it.queueId == queueId }

    fun submit(conversationId: String, runId: String, queueId: String, send: suspend () -> Outcome) {
        if (runId in pending || runId in unconfirmed) return
        // A main-immediate scope can complete synchronously, so register before starting the send.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                when (send()) {
                    Outcome.ACCEPTED -> removeAccepted(conversationId, queueId)
                    Outcome.NOT_ACCEPTING -> Unit
                    Outcome.UNAVAILABLE -> if (isQueued(conversationId, queueId)) unconfirmed[runId] = queueId
                }
            } finally {
                pending.remove(runId)
            }
        }
        pending[runId] = Pending(queueId, job)
        job.start()
    }

    fun received(runId: String, queueId: String, findConversation: (String) -> String?) {
        if (unconfirmed[runId] == queueId) unconfirmed.remove(runId)
        findConversation(runId)?.let { removeAccepted(it, queueId) }
    }

    /** Run settlement leaves a still-unconfirmed message queued for manual action. */
    suspend fun finish(runId: String): String? {
        pending[runId]?.job?.join()
        return unconfirmed.remove(runId)
    }
}
