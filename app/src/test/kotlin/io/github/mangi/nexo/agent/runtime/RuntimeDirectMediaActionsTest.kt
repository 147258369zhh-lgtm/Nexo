package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import io.github.mangi.nexo.agent.cloud.CloudApiException
import io.github.mangi.nexo.agent.cloud.CloudAtomicFileRenameShadow
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import java.util.UUID
import kotlinx.coroutines.runBlocking
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = android.app.Application::class, shadows = [CloudAtomicFileRenameShadow::class])
class RuntimeDirectMediaActionsTest {
    private val selection = ImageModelBinding("provider-row", "model-row")
    private val subject = ConversationSubject.chat("chat-41")
    private val requestId = "command-001"
    private val prompt = "Draw a lighthouse"
    private fun arguments() = JSONObject().put("prompt", prompt)
    private fun request() = RuntimeDirectMediaActions.request(selection, RuntimeDirectMediaActions.GENERATE,
        arguments(), subject, requestId)

    @Test
    fun wireRestoresPinnedCommandAndCarriesNoModelConfig() {
        val source = RuntimeDirectMediaActions.request(selection, RuntimeDirectMediaActions.EDIT,
            arguments().put("image_paths", JSONArray().put("artifact-1")), subject, requestId)
        val restored = AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(source))
        val command = RuntimeDirectMediaActions.command(restored)
        val args = JSONObject(command.call.argumentsJson)
        assertEquals(AgentRuntimeWire.OP_DIRECT_MEDIA, restored.operation)
        assertEquals(selection, command.selection)
        assertEquals(subject, command.subject)
        assertEquals("cloud_media", command.call.name)
        assertEquals("image_edit", args.getString("operation"))
        assertEquals(requestId, args.getString("request_id"))
        assertEquals("artifact-1", args.getJSONArray("image_paths").getString(0))
        val payload = requireNotNull(restored.handoff).payload
        assertFalse(payload.contains(prompt))
        assertFalse(payload.contains("artifact-1"))
        assertTrue(restored.config.apiKey.isEmpty())
        assertTrue(restored.config.model.isEmpty())
        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(restored))
        assertEquals(NexoRunMapper.canonicalSessionId(subject.id), NexoRunMapper.fromLegacy(restored).request.sessionId)
        assertEquals(RunMode.TASK, NexoRunMapper.fromLegacy(restored).request.mode)
        assertEquals(1, NexoRunMapper.fromLegacy(restored).request.budget.hardToolCalls)
    }

    @Test
    fun videoDirectPreservesProviderRowAndUpstreamModelAcrossRuntimeBoundary() {
        val video = RuntimeDirectMediaActions.Action.Video("wan2.6-i2v-flash", "artifact-1",
            VideoModelBinding("bailian-account-2", "video-row"))
        val request = RuntimeDirectMediaActions.request(video, "a slow pan", ConversationSubject.meeting("room-1"), requestId)
        val command = RuntimeDirectMediaActions.command(AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(request)))
        val args = JSONObject(command.call.argumentsJson)
        assertEquals("video_generate", command.operation)
        assertEquals("bailian-account-2", args.getString("provider_id"))
        assertEquals("video-row", args.getString("model_id"))
        assertEquals("wan2.6-i2v-flash", args.getString("model"))
        assertEquals("artifact-1", args.getString("image_path"))
        assertTrue(request.config.apiKey.isEmpty())
        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
    }

    @Test
    fun musicDirectUsesChosenAccountWithoutCallingChatModel() {
        val request = RuntimeDirectMediaActions.request(RuntimeDirectMediaActions.Action.Music(selection, true),
            "Gentle piano backing", ConversationSubject.meeting("room-1"), requestId)
        val command = RuntimeDirectMediaActions.command(AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(request)))
        val args = JSONObject(command.call.argumentsJson)
        assertEquals("music_generate", command.operation)
        assertEquals("provider-row", args.getString("provider_id"))
        assertEquals("model-row", args.getString("model"))
        assertTrue(args.getBoolean("instrumental"))
        assertEquals(30, args.getInt("music_duration_seconds"))
        assertTrue(request.config.model.isEmpty())
        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
    }

    @Test
    fun speechCommandUsesExistingVoiceGateAndReturnsAPlayableArtifactWithoutChat() = runBlocking {
        val text = "A line to narrate"
        val request = RuntimeDirectMediaActions.request(RuntimeDirectMediaActions.Action.Speech(TtsProvider.MINIMAX),
            text, subject, requestId)
        val restored = AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(request))
        val command = RuntimeDirectMediaActions.command(restored)
        assertEquals(TtsProvider.MINIMAX, command.speechProvider)
        assertEquals("voice_synthesize", command.call.name)
        assertEquals(setOf("text"), JSONObject(command.call.argumentsJson).keys().asSequence().toSet())
        assertEquals(text, JSONObject(command.call.argumentsJson).getString("text"))
        assertFalse(restored.handoff!!.payload.contains(text))
        assertTrue(restored.config.model.isEmpty())
        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(restored))
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeDirectMediaActions.command(restored.copy(toolPolicy = AgentToolPolicy(allowedTools = listOf("cloud_media"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeDirectMediaActions.request(RuntimeDirectMediaActions.Action.Speech(TtsProvider.NONE), text, subject, requestId)
        }
        val ref = RunArtifactReference("artifact-voice", "speech.wav", "audio/wav")
        val events = mutableListOf<AgentEvent>()
        val result = RuntimeDirectMediaActions.executeSuspend(restored, command, authorize = { call ->
            assertEquals("voice_synthesize", call.name)
            CapabilityAuthorization.Allowed
        }, dispatch = {
            AgentToolProtocol.ToolResult("""{"ok":true,"provider":"minimax","path":"private-fixture-path"}""", artifacts = listOf(ref))
        }, checkActive = {}, event = { events += it })
        assertTrue(result.ok)
        assertEquals(listOf(ref), RuntimeDirectMediaActions.resultArtifacts(result))
        assertEquals("配音已生成。", RuntimeDirectMediaActions.displayResult(result))
        assertEquals("speech_synthesize · provider=minimax · files=1",
            events.filterIsInstance<AgentEvent.ToolFinished>().single().mediaTraceLabel)
        assertFalse(result.content.contains("private-fixture-path"))
    }

    @Test
    fun rejectsUnpinnedNonImageAndAmbiguousInputsBeforeDispatch() {
        fun build(op: String, args: JSONObject, pin: ImageModelBinding = selection) =
            RuntimeDirectMediaActions.request(pin, op, args, subject, requestId)
        assertThrows(IllegalArgumentException::class.java) { build("media_tasks", arguments()) }
        assertThrows(IllegalArgumentException::class.java) { build("image_generate", arguments(), ImageModelBinding("", "model")) }
        assertThrows(IllegalArgumentException::class.java) { build("image_generate", arguments().put("model", "override")) }
        assertThrows(IllegalArgumentException::class.java) { build("image_generate", arguments().put("image_path", "artifact-1")) }
        assertThrows(IllegalArgumentException::class.java) { build("image_edit", arguments()) }
        assertThrows(IllegalArgumentException::class.java) {
            build("image_edit", arguments().put("image_path", "artifact-1").put("path", "artifact-2"))
        }
        val request = request()
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeDirectMediaActions.command(request.copy(prompt = "different prompt"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            NexoRunMapper.fromLegacy(request.copy(operation = AgentRuntimeWire.OP_CHAT))
        }
        assertEquals(request.runId, request().runId)
    }

    @Test
    fun activeDuplicateCanAttachButCannotChangeThePinnedSelection() {
        val request = request()
        val registry = RuntimeRunRegistry<RuntimeServiceRun>()
        val session = AgentRuntimeSession(request.runId, AgentRunController(), operation = request.operation)
        val run = RuntimeServiceRun(request, session)
        assertEquals(RuntimeRunRegistry.Admission.Accepted(run), registry.admit(request) { run })
        assertEquals(RuntimeRunRegistry.Admission.Duplicate(run), registry.admit(request) { error("duplicate execution") })
        val changed = RuntimeDirectMediaActions.request(ImageModelBinding("other-provider", selection.modelId),
            RuntimeDirectMediaActions.GENERATE, arguments(), subject, requestId)
        val rejected = registry.admit(changed) { error("changed command execution") }
        assertEquals("RUN_ID_CONFLICT", (rejected as RuntimeRunRegistry.Admission.Rejected).code)
    }

    @Test
    fun gateDenialCannotDispatch() = runBlocking {
        val request = request()
        val result = RuntimeDirectMediaActions.executeSuspend(request, RuntimeDirectMediaActions.command(request),
            authorize = { CapabilityAuthorization.Denied("LOCAL_CONFIRMATION_DENIED", "denied") },
            dispatch = { error("Denied command reached cloud") }, checkActive = {},
            event = { error("Denied command reported a dispatch") })
        assertFalse(result.ok)
        assertEquals("LOCAL_CONFIRMATION_DENIED", result.failureCode)
    }

    @Test
    fun normalToolReceiptPublishesArtifactsWithoutModelTelemetry() = runBlocking {
        val request = request()
        val events = mutableListOf<AgentEvent>()
        val telemetry = AgentRunTelemetry(request, priceResolver = { _, _ -> error("No model price lookup") })
        val ref = RunArtifactReference("artifact-1", "image.png", "image/png")
        val calls = mutableListOf<AgentToolProtocol.ToolCall>()
        val result = RuntimeDirectMediaActions.executeSuspend(request, RuntimeDirectMediaActions.command(request),
            authorize = { calls += it; CapabilityAuthorization.Allowed }, dispatch = {
                calls += it.call
                AgentToolProtocol.ToolResult("""{"ok":true,"files":[{"artifact_id":"artifact-1"}]}""", artifacts = listOf(ref))
            }, checkActive = {}, event = { events += it; telemetry.accept(it) })
        assertTrue(result.ok)
        assertEquals(calls.first(), calls.last())
        assertEquals(2, calls.size)
        assertEquals("artifact-1", JSONObject(result.content).getJSONArray("files").getJSONObject(0).getString("artifact_id"))
        assertEquals(listOf(ref), events.filterIsInstance<AgentEvent.ToolFinished>().single().artifacts)
        assertEquals("{}", events.filterIsInstance<AgentEvent.ToolStarted>().single().argsPreview)
        val snapshot = telemetry.finish(result.ok)
        assertTrue(snapshot.models.isEmpty())
        assertTrue(snapshot.requests.isEmpty())
        assertEquals(subject.id, snapshot.conversationId)
        assertEquals(listOf("tool_start", "tool_finish", "tool_media"), snapshot.trace.map { it.kind }.filter { it.startsWith("tool_") })
        assertEquals("image_generate · files=1", snapshot.trace.single { it.kind == "tool_media" }.label)
    }

    @Test
    fun cancellationAfterApprovalDoesNotDispatch() {
        val request = request()
        var approved = false
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                RuntimeDirectMediaActions.executeSuspend(request, RuntimeDirectMediaActions.command(request),
                    authorize = { approved = true; CapabilityAuthorization.Allowed },
                    dispatch = { error("Cancelled command reached cloud") },
                    checkActive = { check(!approved) }, event = { error("Cancelled command reported a dispatch") })
            }
        }
    }

    @Test
    fun uncertainSettlementIsNotReplayed() = runBlocking {
        val request = request()
        val events = mutableListOf<AgentEvent>()
        var dispatched = 0
        val result = RuntimeDirectMediaActions.executeSuspend(request, RuntimeDirectMediaActions.command(request),
            authorize = { CapabilityAuthorization.Allowed }, dispatch = {
                dispatched++
                AgentToolProtocol.ToolResult("""{"ok":false,"error":"request_outcome_unknown","outcome_unknown":true,"retry_safe":false}""")
            }, checkActive = {}, event = events::add)
        assertFalse(result.ok)
        assertEquals("request_outcome_unknown", result.failureCode)
        assertEquals(1, dispatched)
        assertTrue(events.filterIsInstance<AgentEvent.ToolFinished>().single().effectUnknown)
    }

    @Test
    fun meetingVideoAndStatusRemainDistinctBoundedCommands() = runBlocking {
        val media = RuntimeDirectMediaActions
        val meeting = ConversationSubject.meeting(subject.id)
        val video = media.request(RuntimeDirectMediaActions.Action.Video("wan2.6-i2v-flash", "artifact-in"),
            "Animate the lighthouse", meeting, requestId)
        val command = media.command(AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(video)))
        val args = JSONObject(command.call.argumentsJson)
        assertEquals(meeting, command.subject)
        assertEquals(media.VIDEO, command.operation)
        assertEquals("wan2.6-i2v-flash", args.getString("model"))
        assertEquals("artifact-in", args.getString("image_path"))
        assertFalse(args.has("provider_id"))
        assertEquals(NexoRunMapper.canonicalSessionId(meeting.key), NexoRunMapper.fromLegacy(video).request.sessionId)
        assertEquals(meeting.id, AgentRunTelemetry(video).finish(true).roomId)
        assertThrows(IllegalArgumentException::class.java) { media.command(video.copy(modelSessionId = subject.key)) }
        assertThrows(IllegalArgumentException::class.java) {
            media.request(RuntimeDirectMediaActions.Action.Video("wan2.7-t2v", "artifact-in"), "animate", meeting)
        }
        assertThrows(IllegalArgumentException::class.java) {
            media.request(RuntimeDirectMediaActions.Action.Video("wan2.6-i2v"), "animate", meeting)
        }
        assertThrows(IllegalArgumentException::class.java) {
            media.request(RuntimeDirectMediaActions.Action.Status(true, "../task"), "", meeting)
        }
        val status = media.request(RuntimeDirectMediaActions.Action.Status(true, "task-007"), "unused draft", meeting)
        val query = JSONObject(media.command(status).call.argumentsJson)
        assertEquals(setOf("operation", "task_id", "request_id"), query.keys().asSequence().toSet())
        assertEquals(media.VIDEO_STATUS, query.getString("operation"))
        assertFalse(status.prompt.contains("unused draft"))
        val rejected = media.executeSuspend(status, media.command(status),
            authorize = { CapabilityAuthorization.Denied("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "denied") },
            dispatch = { error("Denied status call reached host") }, checkActive = {}, event = {})
        assertFalse(rejected.ok)
    }

    @Test
    fun durableFenceReusesAcceptedReceiptAndRejectsChangedSubjectAcrossInstances() = runBlocking {
        val media = RuntimeDirectMediaActions
        val app = RuntimeEnvironment.getApplication()
        val id = UUID.randomUUID().toString()
        val action = RuntimeDirectMediaActions.Action.Video("wan2.7-t2v")
        val room = ConversationSubject.meeting("room-41")
        val request = media.request(action, prompt, room, id)
        val response = """{"ok":true,"pending":true,"task_id":"task-007","endpoint":"https://secret.net/a?token=raw"}"""
        val first = media.dispatchOnce(app, media.command(request)) { AgentToolProtocol.ToolResult(response) }
        val replay = media.dispatchOnce(app, media.command(media.request(action, prompt, room, id))) {
            error("A settled direct command must not submit again")
        }
        assertEquals("task-007", JSONObject(first.content).getString("task_id"))
        assertTrue(JSONObject(replay.content).getBoolean("reused_request"))
        assertFalse(replay.content.contains("secret.net"))
        val conflict = runCatching {
            media.dispatchOnce(app, media.command(media.request(action, prompt, subject, id))) {
                error("A request ID cannot be reused on a different subject")
            }
        }.exceptionOrNull() as CloudApiException
        assertEquals("request_id_conflict", conflict.code)
    }

    @Test
    fun reservationSurvivesLostReceiptAndStatusCanOnlyQuery() = runBlocking {
        val media = RuntimeDirectMediaActions
        val app = RuntimeEnvironment.getApplication()
        val request = media.request(RuntimeDirectMediaActions.Action.Video("wan2.7-t2v"), prompt, subject)
        val command = media.command(request)
        val lost = runCatching {
            media.dispatchOnce(app, command) { throw IllegalStateException("simulated process loss after submission") }
        }
        assertTrue(lost.isFailure)
        val repeated = media.dispatchOnce(app, command) { error("uncertain command dispatched again") }
        val body = JSONObject(repeated.content)
        assertTrue(body.getBoolean("outcome_unknown"))
        assertFalse(body.getBoolean("retry_safe"))
        val status = media.command(media.request(RuntimeDirectMediaActions.Action.Status(true, "task-007"), "", subject))
        assertEquals(media.VIDEO_STATUS, JSONObject(status.call.argumentsJson).getString("operation"))
        var queryCount = 0
        repeat(2) {
            media.dispatchOnce(app, status) {
                queryCount++
                AgentToolProtocol.ToolResult("""{"ok":true,"pending":true,"task_id":"task-007"}""")
            }
        }
        assertEquals(2, queryCount)
    }

    @Test
    fun receiptWithTaskIdSurvivesStopAfterDispatchAndDoesNotExposePaths() = runBlocking {
        val media = RuntimeDirectMediaActions
        val request = media.request(RuntimeDirectMediaActions.Action.Video("wan2.7-t2v"), prompt, subject)
        var dispatchReturned = false
        val result = media.executeSuspend(request, media.command(request), authorize = { CapabilityAuthorization.Allowed },
            dispatch = {
                dispatchReturned = true
                AgentToolProtocol.ToolResult("""{"ok":true,"pending":true,"task_id":"task-video","path":"/app/private/device"}""")
            }, checkActive = { check(!dispatchReturned) }, event = {})
        assertTrue(result.ok)
        assertFalse(result.content.contains("/app/private"))
        assertTrue(media.displayResult(result).contains("task-video"))
        assertTrue(media.displayResult(result).contains("不要重新提交"))
    }
    @Test
    fun unexpectedStatusReceiptDoesNotPublishAnotherTaskOrClaimSuccess() = runBlocking {
        val media = RuntimeDirectMediaActions
        val status = media.request(RuntimeDirectMediaActions.Action.Status(true, "expected-task"), "", subject)
        val result = media.executeSuspend(status, media.command(status), authorize = { CapabilityAuthorization.Allowed },
            dispatch = {
                AgentToolProtocol.ToolResult(
                    """{"ok":true,"pending":true,"task_id":"other-task"}""",
                    artifacts = listOf(RunArtifactReference("wrong-file", "other.mp4", "video/mp4")),
                )
            },
            checkActive = {}, event = { if (it is AgentEvent.ToolFinished) assertTrue(it.artifacts.isEmpty()) })
        assertFalse(result.ok)
        assertTrue(media.resultArtifacts(result).isEmpty())
        assertFalse(result.content.contains("wrong-file"))
        assertFalse(result.content.contains("other-task"))
        assertTrue(JSONObject(result.content).getBoolean("outcome_unknown"))
    }
}
