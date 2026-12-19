package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.ConversationAttachments
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Each room remains owned through retention and foreground release, even before a lazy start. */
class MeetingTurnScheduler(
    private val scope: CoroutineScope,
    private val acquire: (Context, String, () -> Unit) -> Boolean,
    private val release: (String) -> Unit,
    private val execute: suspend (Context, String, QueuedMeetingTurn) -> Boolean,
    private val retain: suspend (Context, String, List<QueuedMeetingTurn>) -> Unit,
) {
    private class Room(initial: QueuedMeetingTurn) {
        val pending = ArrayDeque<QueuedMeetingTurn>()
        var accepting = false
        var stopped = false
        var current: QueuedMeetingTurn? = initial
        var job: Job? = null
    }
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val rooms = mutableMapOf<String, Room>()
    private val mutableActiveRoomIds = MutableStateFlow<Set<String>>(emptySet())
    val activeRoomIds: StateFlow<Set<String>> = mutableActiveRoomIds.asStateFlow()

    fun start(
        context: Context,
        roomId: String,
        rawText: String,
        attachments: ConversationAttachments,
        turnId: String = java.util.UUID.randomUUID().toString(),
        forceNewWorkflowRound: Boolean = false,
    ): Boolean {
        val turn = QueuedMeetingTurn(rawText.trim(), attachments, turnId, forceNewWorkflowRound)
        if (roomId.isBlank() || turn.text.isEmpty() && attachments.isEmpty) return false
        val appContext = context.applicationContext
        val room = Room(turn)
        synchronized(lock) {
            if (roomId in rooms || !scope.isActive) return false
            rooms[roomId] = room
        }
        val leaseId = "meeting-run:$roomId"
        val acquired = try {
            acquire(appContext, leaseId) { stopOwner(roomId, room) }
        } catch (failure: Throwable) {
            synchronized(lock) { rooms.remove(roomId, room) }
            if (failure !is Exception || failure is CancellationException || failure is InterruptedException ||
                failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
            AndroidAgentLogger.warn("Meeting admission failed: type=${failure.safeLogType()}")
            return false
        }
        if (!acquired) {
            synchronized(lock) { rooms.remove(roomId, room) }
            return false
        }
        val job = scope.launch(start = CoroutineStart.LAZY) { drain(appContext, roomId, room) }
        val stopped = synchronized(lock) {
            room.job = job
            room.accepting = !room.stopped
            mutableActiveRoomIds.value = mutableActiveRoomIds.value + roomId
            room.stopped
        }
        job.invokeOnCompletion {
            val unstarted = synchronized(lock) {
                room.accepting = false
                buildList {
                    room.current?.let(::add)
                    addAll(room.pending)
                    room.pending.clear()
                }
            }
            cleanupScope.launch {
                try {
                    if (unstarted.isNotEmpty()) retain(appContext, roomId, unstarted)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The durable pending rows remain available to recovery.
                    AndroidAgentLogger.error("Meeting pending input retention failed: type=${failure.safeLogType()}")
                } finally {
                    try {
                        release(leaseId)
                    } catch (failure: Exception) {
                        AndroidAgentLogger.error("Meeting foreground release failed: type=${failure.safeLogType()}")
                    } finally {
                        synchronized(lock) {
                            rooms.remove(roomId, room)
                            mutableActiveRoomIds.value = mutableActiveRoomIds.value - roomId
                        }
                    }
                }
            }
        }
        if (stopped) job.cancel() else job.start()
        return true
    }

    private suspend fun drain(context: Context, roomId: String, room: Room) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val turn = synchronized(lock) { if (room.stopped) null else room.current } ?: return
                val completed = execute(context, roomId, turn)
                synchronized(lock) {
                    if (completed) room.current = null else room.stopped = true
                    if (room.stopped || room.pending.isEmpty()) {
                        room.accepting = false
                        return
                    }
                    room.current = room.pending.removeFirst()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.error("Meeting turn failed: type=${failure.safeLogType()}")
        }
    }

    fun enqueue(
        roomId: String,
        rawText: String,
        attachments: ConversationAttachments,
        turnId: String = java.util.UUID.randomUUID().toString(),
        forceNewWorkflowRound: Boolean = false,
    ): Boolean = synchronized(lock) {
        val text = rawText.trim()
        val room = rooms[roomId] ?: return false
        if (room.current?.id == turnId || room.pending.any { it.id == turnId }) return false
        if (!room.accepting || room.stopped || text.isEmpty() && attachments.isEmpty || room.pending.size >= 8) return false
        room.pending.addLast(QueuedMeetingTurn(text, attachments, turnId, forceNewWorkflowRound))
        true
    }

    fun queuedCount(roomId: String): Int = synchronized(lock) { rooms[roomId]?.pending?.size ?: 0 }
    fun isRunning(roomId: String): Boolean = synchronized(lock) { roomId in rooms }

    fun stop(roomId: String): Boolean = stopOwner(roomId, null)

    private fun stopOwner(roomId: String, expected: Room?): Boolean {
        val job = synchronized(lock) {
            val room = rooms[roomId] ?: return false
            if (expected != null && expected !== room || room.stopped) return false
            room.stopped = true
            room.accepting = false
            room.job
        }
        job?.cancel()
        return true
    }
}
