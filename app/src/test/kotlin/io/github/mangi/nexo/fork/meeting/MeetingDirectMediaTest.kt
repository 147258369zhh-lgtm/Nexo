package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import io.github.mangi.nexo.agent.runtime.AgentRunCheckpointStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeResultStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MeetingDirectMediaTest {
    private lateinit var app: Context

    @Before fun reset() {
        app = RuntimeEnvironment.getApplication()
        clean()
    }

    @After fun clean() {
        MeetingDatabase.closeForTests()
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(app)
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(app)
    }

    @Test fun acceptedRuntimeResultIsConsumedInItsRoomExactlyOnceBeforeAck() = runBlocking {
        val room = MeetingRepository.createRoom(app, "Direct media test", MeetingParticipantDraft("lead", "Lead", "host"), emptyList())
        val subject = ConversationSubject.meeting(room)
        val media = RuntimeDirectMediaActions
        val request = media.request(RuntimeDirectMediaActions.Action.Status(true, "original-video-task"), "", subject)
        val handoff = requireNotNull(request.handoff)
        val ref = RunArtifactReference("saved-video", "lighthouse.mp4", "video/mp4")
        val result = media.executeSuspend(request, media.command(request),
            authorize = { CapabilityAuthorization.Allowed }, dispatch = {
                AgentToolProtocol.ToolResult("""{"ok":true,"task_status":"SUCCEEDED","task_id":"original-video-task"}""",
                    artifacts = listOf(ref))
            }, checkActive = {}, event = {})
        assertTrue(AgentRunCheckpointStore.start(app, request))
        assertTrue(AgentRuntimeResultStore.add(app, AgentRuntimeWire.CompletedRun(handoff, result, 1)))
        val restored = AgentRuntimeResultStore.list(app).single()
        assertTrue(restored.result.transcript.isEmpty())
        assertTrue(MeetingDirectMedia.owns(subject, restored.handoff, restored.result.operation))
        assertFalse(MeetingDirectMedia.owns(ConversationSubject.chat(room), restored.handoff, restored.result.operation))
        assertFalse(MeetingDirectMedia.owns(ConversationSubject.meeting("missing"), restored.handoff, restored.result.operation))
        val activity = MeetingDirectMedia.activity(restored.result)
        assertFalse(MeetingRepository.recordDirectMediaResult(app, "missing", activity))
        assertEquals(1, AgentRuntimeResultStore.list(app).size)
        assertTrue(MeetingRepository.recordDirectMediaResult(app, room, activity))
        assertTrue(MeetingRepository.recordDirectMediaResult(app, room, activity))
        assertFalse(MeetingRepository.recordDirectMediaResult(app, room, activity.copy(name = "conflicting_tool")))
        val snapshot = requireNotNull(MeetingRepository.snapshot(app, room).first())
        assertEquals(1, snapshot.messages.count { it.id == activity.messageId })
        val event = snapshot.timelineEvents.single { it.type == activity.eventType }
        assertEquals(listOf(ref), MeetingToolActivity.decode(event.payloadJson)?.artifacts)
        AgentRuntimeResultStore.remove(app, result.runId)
        assertTrue(AgentRuntimeResultStore.list(app).isEmpty())
        assertTrue(AgentRunCheckpointStore.list(app, NexoToolDescriptors::replayVerdict).isEmpty())
    }

    @Test fun activeRoomRejectsDuplicateSubmissionAndStopReleasesOwnership() = runBlocking {
        val subject = ConversationSubject.meeting("room-cancel")
        val media = RuntimeDirectMediaActions
        val request = media.request(RuntimeDirectMediaActions.Action.Status(true, "video-task"), "", subject)
        val started = kotlinx.coroutines.CompletableDeferred<io.github.mangi.nexo.agent.runtime.RunLifecycle>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val runs = object : MeetingMediaRuns(
            store = MeetingRepository,
            controllerForRun = { io.github.mangi.nexo.agent.runtime.RunLifecycle() },
            checkpointsFor = { error("submission must not scan checkpoints") },
            execute = { _, _, control ->
                calls.incrementAndGet()
                started.complete(control)
                release.await()
                throw kotlinx.coroutines.CancellationException("stop")
            },
            sessionIdFor = { error("submission must not reconcile") },
            media = media,
            logger = io.github.mangi.nexo.core.AndroidAgentLogger,
        ) {}
        try {
            assertTrue(runs.start(app, subject, request))
            val control = kotlinx.coroutines.withTimeout(5_000) { started.await() }
            assertFalse(runs.start(app, subject, request))
            runs.stop(subject.id)
            assertTrue(control.isCancelled)
        } finally {
            release.complete(Unit)
            kotlinx.coroutines.withTimeout(5_000) { runs.runningRooms.first { it.isEmpty() } }
        }
        assertEquals(1, calls.get())
    }
}
