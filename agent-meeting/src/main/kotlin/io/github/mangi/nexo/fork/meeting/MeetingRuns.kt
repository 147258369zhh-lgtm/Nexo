package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.runtime.RecoveredRunInputStore
import io.github.mangi.nexo.agent.runtime.RunInputRequest
import io.github.mangi.nexo.agent.runtime.RunProcessingConstraint
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.run.input.RunInputForms
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock

/** All three admission paths share the store's recovery lock and one room ownership check. */
abstract class MeetingRuns(
    private val store: MeetingStore<*>,
    private val jobs: MeetingJobs,
    private val acquire: (Context, String, () -> Unit) -> Boolean,
    private val release: (String) -> Unit,
    private val inputStore: (Context) -> RecoveredRunInputStore,
    private val resume: suspend (Context, MeetingParticipantEntity, RecoveredRunInputStore.Prepared) -> Boolean,
    execute: suspend (Context, String, QueuedMeetingTurn) -> Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scheduledRooms = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val scheduler = MeetingTurnScheduler(
        scope, acquire, release,
        execute = { context, room, turn ->
            jobs.withMeetingTurnJob(context, room, turn.id) { execute(context, room, turn) }
        },
        retain = { context, room, turns -> store.retainUnstartedTurns(context, room, turns) },
    )

    /** Live ownership only; a persisted running status may outlive a stopped process. */
    val activeRoomIds = combine(scheduledRooms, scheduler.activeRoomIds) { scheduled, manual ->
        scheduled.keys + manual
    }.distinctUntilChanged()
    suspend fun start(
        context: Context,
        roomId: String,
        rawText: String,
        attachments: ConversationAttachments = ConversationAttachments(),
        forceNewWorkflowRound: Boolean = false,
    ) = store.lifecycleMutex.withLock {
        accept(context, roomId, rawText, attachments, enqueueOnly = false, forceNewWorkflowRound = forceNewWorkflowRound)
    }

    suspend fun enqueue(
        context: Context,
        roomId: String,
        rawText: String,
        attachments: ConversationAttachments = ConversationAttachments(),
        forceNewWorkflowRound: Boolean = false,
    ) = store.lifecycleMutex.withLock {
        accept(context, roomId, rawText, attachments, enqueueOnly = true, forceNewWorkflowRound = forceNewWorkflowRound)
    }

    private suspend fun accept(
        context: Context,
        roomId: String,
        text: String,
        attachments: ConversationAttachments,
        enqueueOnly: Boolean,
        forceNewWorkflowRound: Boolean = false,
    ): Boolean {
        if (roomId.isBlank() || text.isBlank() && attachments.isEmpty || scheduledRooms.value.containsKey(roomId) ||
            enqueueOnly != scheduler.isRunning(roomId)) return false
        val turn = QueuedMeetingTurn(text.trim(), attachments, forceNewWorkflowRound = forceNewWorkflowRound)
        var persisted = false
        var accepted = false
        try {
            val owned = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    store.persistPendingTurn(context, roomId, turn).also { persisted = true }
                }
            }
            currentCoroutineContext().ensureActive()
            accepted = if (enqueueOnly) scheduler.enqueue(roomId, owned.text, owned.attachments, owned.id, forceNewWorkflowRound)
                else scheduler.start(context, roomId, owned.text, owned.attachments, owned.id, forceNewWorkflowRound)
            return accepted
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is InterruptedException ||
                failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
            AndroidAgentLogger.warn("Meeting input persistence failed: type=${failure.safeLogType()}")
            return false
        } finally {
            if (persisted && !accepted) withContext(NonCancellable + Dispatchers.IO) {
                store.forgetPendingTurn(context, roomId, turn.id)
            }
        }
    }

    fun queuedCount(roomId: String) = scheduler.queuedCount(roomId)
    fun isRunning(roomId: String) = scheduledRooms.value.containsKey(roomId) || scheduler.isRunning(roomId)

    fun stop(roomId: String): Boolean {
        scheduledRooms.value[roomId]?.let { it.cancel(); return true }
        return scheduler.stop(roomId)
    }

    suspend fun stopAndCancelTree(context: Context, roomId: String): Boolean {
        val (live, cancelTree) = store.lifecycleMutex.withLock {
            val live = stop(roomId)
            live to jobs.snapshotCancellation(context, roomId)
        }
        return cancelTree() || live
    }

    private fun releaseOwner(roomId: String, owner: Job, leaseId: String?) {
        try {
            if (leaseId != null) release(leaseId)
        } catch (failure: Exception) {
            AndroidAgentLogger.error("Meeting foreground release failed: type=${failure.safeLogType()}")
        } finally {
            scheduledRooms.update { rooms -> if (rooms[roomId] === owner) rooms - roomId else rooms }
        }
    }

    protected suspend fun executeScheduled(
        context: Context,
        roomId: String,
        rawText: String,
        parentJobId: String?,
        execute: suspend (String) -> MeetingTurnOutcome,
    ): MeetingTurnOutcome = coroutineScope {
        val owner = currentCoroutineContext().job
        val leaseId = "meeting-run:$roomId"
        val turnId = UUID.randomUUID().toString()
        val admitted = store.lifecycleMutex.withLock {
            if (roomId.isBlank() || rawText.isBlank() || isRunning(roomId)) false
            else { scheduledRooms.update { it + (roomId to owner) }; true }
        }
        if (!admitted) return@coroutineScope MeetingTurnOutcome.REJECTED
        var acquired = false
        try {
            acquired = acquire(context.applicationContext, leaseId) { owner.cancel() }
            if (!acquired) return@coroutineScope MeetingTurnOutcome.REJECTED
            ensureActive()
            jobs.withMeetingTurnJob(context, roomId, turnId, parentJobId) { execute(turnId) }
        } finally {
            releaseOwner(roomId, owner, leaseId.takeIf { acquired })
        }
    }

    /** Foreground admission must succeed before the outbox consumes a submitted answer. */
    suspend fun resumeInput(context: Context, input: RunInputRequest, answer: String): Boolean =
        store.lifecycleMutex.withLock {
            if (!input.recovered || input.source !in setOf(RunSource.MEETING_HOST, RunSource.MEETING_PARTICIPANT)) {
                return@withLock false
            }
            val roomId = input.targetId ?: return@withLock false
            if (isRunning(roomId)) return@withLock false
            val snapshot = store.runtimeSnapshot(context, roomId) ?: return@withLock false
            val participant = snapshot.participants.firstOrNull {
                it.enabled && if (input.actorId.isNullOrBlank()) it.isHost else it.profileName == input.actorId
            } ?: return@withLock false
            require(participant.providerId?.startsWith("a2a:") != true) { "远端协议续答状态不可恢复，未启动远端重放" }
            val app = context.applicationContext
            val lease = "meeting-input:${UUID.randomUUID()}"
            val prepared = CompletableDeferred<RecoveredRunInputStore.Prepared>()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val continuation = prepared.await()
                    jobs.withMeetingTurnJob(app, roomId, continuation.runId) {
                        resume(app, participant, continuation)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidAgentLogger.error("Meeting input resume failed: type=${failure.safeLogType()}")
                }
            }
            try {
                if (!acquire(app, lease, { job.cancel() })) return@withLock false
                scheduledRooms.update { it + (roomId to job) }
                job.invokeOnCompletion { releaseOwner(roomId, job, lease) }
                if (!job.start()) return@withLock false
                val continuation = withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    job.ensureActive()
                    prepareInput(app, roomId, participant, snapshot, input, answer, job)
                }
                prepared.complete(continuation)
                true
            } finally {
                if (!prepared.isCompleted) job.cancel()
            }
        }

    private suspend fun prepareInput(
        context: Context,
        roomId: String,
        participant: MeetingParticipantEntity,
        snapshot: MeetingRoomSnapshot,
        input: RunInputRequest,
        answer: String,
        owner: Job,
    ): RecoveredRunInputStore.Prepared {
        val answers = input.part.questions.takeIf { it.isNotEmpty() }?.let {
            RunInputForms.answer(it, answer)
        }
        val prepared = inputStore(context).use { outbox ->
            val local = outbox.restricted(input.runId) ||
                RunProcessingConstraint.fromAnswer(answer, input.part.allowFreeText, input.part.options, answers)
            val history = store.participantHistory(context, roomId, participant.profileName,
                snapshot.messages, participant.isHost, includeOnDeviceHistory = local)
            currentCoroutineContext().ensureActive()
            owner.ensureActive()
            outbox.prepare(context, input, answer, history)
        }
        val label = answers?.let { RunInputForms.summary(input.part.questions, it) } ?: answer
        // The answer has been consumed in the run ledger. Preserve its local transcript even on stop.
        withContext(NonCancellable) {
            store.appendMessage(context, roomId, MeetingAuthorType.USER, null, "You",
                (if (prepared.exact) "补充回答（原工具结果）\n" else "补充回答（旧调用无法恢复；本轮仅核对和整理，不重放操作）\n") + label,
                messageId = "user-${prepared.runId}", onDeviceOnly = prepared.onDeviceOnly)
        }
        return prepared
    }
}
