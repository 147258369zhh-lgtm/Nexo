package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.terminal.RuntimeFileTransferLimits
import android.app.Application
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.agent.terminal.FileToolDispatcher
import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.ui.app.AgentRunMessageProjector
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.ByteArrayOutputStream
import android.net.Uri
import java.util.Collections
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoArtifactsAndContentTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @After fun close() { NexoDatabase.closeForTests() }

    @Test fun actualFileReceiptRegistersOneStableArtifactForRunConversationAndProject() {
        val workspace = TerminalPrivateStorage.workspace(context.filesDir).apply { mkdirs() }
        val backend = LocalFileToolBackend(RuntimeFileTransferLimits, workspace)
        val args = JSONObject().put("path", "reports/result.md").put("content", "actual file body")
        val call = AgentToolProtocol.ToolCall("write-1", "write_file", args.toString())
        val raw = FileToolDispatcher.execute(backend, call.name, args)
        assertTrue(JSONObject(raw).getBoolean("ok"))
        NexoExecutionStore(context).use { store ->
            val request = RunRequest(RunId("file-run"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), projectId = "project-1")
            val recorder = NexoExecutionRecorder(store, request); val controller = AgentRunController()
            recorder.bindController(controller); recorder.start()
            val first = RuntimeInvocationScope.withController(controller) { RunArtifactCapture.fileResult(context, call, raw, "conversation", "chat-1") }
            val second = RuntimeInvocationScope.withController(controller) { RunArtifactCapture.fileResult(context, call, raw, "conversation", "chat-1") }
            val id = JSONObject(first).getString("artifact_id")
            assertEquals(id, JSONObject(second).getString("artifact_id"))
            val ledger = NexoArtifactLedger(context)
            val found = ledger.find(id)!!
            assertEquals(id, ledger.forSubject("conversation", "chat-1").single().id)
            assertEquals(id, ledger.forProject("project-1").single().id)
            assertTrue(found.path.startsWith("artifacts/delivered/$id/"))
            assertEquals("actual file body", File(workspace, "reports/result.md").readText())
            assertTrue(JSONObject(first).getBoolean("delivery_verified"))
            assertTrue(JSONObject(first).getBoolean("subject_verified"))
            assertEquals("workspace", found.location)
            assertEquals(ArtifactStatus.VERIFIED, found.status)
            assertTrue(NexoArtifactAccess(context).readableUri(id)!!.startsWith("file:"))
            assertEquals("actual file body", File(workspace, found.path).readText())
            assertFalse(NexoArtifactAccess(context).readableUri("missing") != null)
            recorder.record(AgentEvent.ToolStarted(1, call.id, call.name, "fixture"))
            recorder.record(AgentEvent.ToolFinished(1, call.id, call.name, "done", 0, 0, true, artifactId = id, artifactName = "result.md"))
            assertEquals("nexo-artifact://$id", store.timeline(request.runId).last().event.payloadRef)
            recorder.finish(AgentRuntimeWire.RunResult("file-run", true, "done"), false)
        }
    }

    @Test fun meetingFileReceiptsRegisterFilesButNotDirectories() {
        val workspace = TerminalPrivateStorage.workspace(context.filesDir).apply { mkdirs() }
        val backend = LocalFileToolBackend(RuntimeFileTransferLimits, workspace)
        val source = File(workspace, "meeting-receipts/source.txt").apply { parentFile!!.mkdirs(); writeText("report") }
        NexoExecutionStore(context).use { store ->
            val request = RunRequest(RunId("meeting-receipts-run"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"))
            val recorder = NexoExecutionRecorder(store, request); val controller = AgentRunController()
            recorder.bindController(controller); recorder.start()
            fun capture(name: String, id: String, args: JSONObject): JSONObject {
                val call = AgentToolProtocol.ToolCall(id, name, args.toString())
                val raw = FileToolDispatcher.execute(backend, name, args)
                assertTrue(JSONObject(raw).getBoolean("ok"))
                return JSONObject(RuntimeInvocationScope.withController(controller) {
                    RunArtifactCapture.fileResult(context, call, raw, "meeting", "meeting-receipts")
                })
            }
            val directory = capture("make_directory", "directory", JSONObject().put("path", "meeting-receipts/folder"))
            assertFalse(directory.has("artifact_id"))
            val copied = capture("copy_file", "copy", JSONObject().put("source", source.path)
                .put("destination", "meeting-receipts/copied.txt"))
            val records = NexoArtifactLedger(context).forSubject("meeting", "meeting-receipts")
            assertEquals(copied.getString("artifact_id"), records.single().id)
            assertEquals("report", File(workspace, records.single().path).readText())
            assertTrue(NexoArtifactLedger(context).forSubject("meeting", "other-meeting").isEmpty())
        }
    }

    @Test fun distinctLedgerInstancesCannotLoseParallelRecordsAndKeepCallerAssignedIds() {
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val workers = (1..4).map { worker -> thread {
            try { repeat(8) { item ->
                NexoArtifactLedger(context).record(ArtifactRecord("file-$worker-$item", "run-$worker", "file-$worker-$item.txt",
                    "file", "file", ArtifactStatus.PENDING, item.toLong()))
            } } catch (failure: Throwable) { errors += failure }
        } }
        workers.forEach { it.join(5_000); assertFalse(it.isAlive) }
        assertTrue(errors.toString(), errors.isEmpty())
        assertEquals(32, NexoArtifactLedger(context).list(100).size)
        assertNotNull(NexoArtifactLedger(context).find("file-3-4"))
        assertThrows(IllegalArgumentException::class.java) {
            NexoArtifactLedger(context).record(ArtifactRecord("file-3-4", "another-run", "other.txt", "other", "file", ArtifactStatus.PENDING, 0))
        }
    }

    @Test fun replayCannotTransferAnExistingArtifactToAnotherMeetingOrProject() {
        val store = WorkspaceArtifactStore(context)
        store.record("run", "result.txt", id = "stable-id", subjectType = "meeting", subjectId = "meeting-a", projectId = "project-a")
        assertThrows(IllegalArgumentException::class.java) {
            store.record("run", "result.txt", id = "stable-id", subjectType = "meeting", subjectId = "meeting-b", projectId = "project-a")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.record("run", "result.txt", id = "stable-id", subjectType = "meeting", subjectId = "meeting-a", projectId = "project-b")
        }
        assertEquals("stable-id", store.forSubject("meeting", "meeting-a").single().id)
        assertTrue(store.forSubject("meeting", "meeting-b").isEmpty())
        assertTrue(store.forProject("project-b").isEmpty())
    }

    @Test fun exportRejectsTheSourceDocumentBeforeOpeningTheDestination() = runBlocking(Dispatchers.IO) {
        val source = Uri.parse("content://nexo.test/document/shared%3Afile")
        val sameInTree = Uri.parse("content://nexo.test/tree/shared/document/shared%3Afile")
        val id = "export-self"
        NexoArtifactLedger(context).record(ArtifactRecord(id, "export-run", source.toString(), "file.txt", "file",
            ArtifactStatus.VERIFIED, System.currentTimeMillis(), location = "content", mediaType = "text/plain"))
        val access = NexoArtifactAccess(context)
        for (destination in listOf(source, sameInTree)) {
            val output = ByteArrayOutputStream()
            shadowOf(context.contentResolver).registerOutputStream(destination, output)
            val failure = runCatching { access.exportTo(id, destination) }.exceptionOrNull()
            assertEquals("ARTIFACT_EXPORT_SAME_DOCUMENT", failure?.message)
            assertEquals(0, output.size())
        }
    }

    @Test fun verifiedArtifactExportsExactBytesToTheUserSelectedDocument() = runBlocking(Dispatchers.IO) {
        val workspace = TerminalPrivateStorage.workspace(context.filesDir).apply { mkdirs() }
        val file = File(workspace, "media/clip.mp4").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(0, 1, 2, 127)) }
        val id = "artifact-export"
        NexoArtifactLedger(context).record(ArtifactRecord(id, "export-run", "media/clip.mp4", file.name, "video",
            ArtifactStatus.VERIFIED, System.currentTimeMillis(), mediaType = "video/mp4", sizeBytes = file.length()))
        val destination = Uri.parse("content://nexo.test/export.mp4")
        val output = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(destination, output)
        NexoArtifactAccess(context).exportTo(id, destination)
        assertArrayEquals(file.readBytes(), output.toByteArray())
        assertTrue(runCatching {
            runBlocking { NexoArtifactAccess(context).exportTo("missing", destination) }
        }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun structuredTextCodeMathMediaAndReferencesSurviveCodecAndActualConversationPersistence() = runBlocking(Dispatchers.IO) {
        val body = "Saved **answer**"
        val parts: List<ContentPart> = listOf(MarkdownPart("body", body), CodePart("code", "kotlin", "x".repeat(40_000)),
            MathPart("math", "a^2+b^2=c^2"), FilePart("file", ArtifactId("file-1"), "Report"),
            ImagePart("image", ArtifactId("image-1"), "image/png"), AudioPart("audio", ArtifactId("audio-1"), "audio/wav", 1000),
            VideoPart("video", ArtifactId("video-1"), "video/mp4", 2000, 1280, 720),
            ToolTracePart("tool", ItemId("tool-1")), PlanCardPart("plan", PlanId("plan-1")),
            UserInputPart("input", "input-1", "Question", listOf("a", "b"), true), ApprovalPart("approval", "approval-1"))
        assertEquals(parts, NexoContentParts.decode(NexoContentParts.encode(parts, body), "answer", body))
        val state = AgentChatHomeUiState(messages = listOf(AgentMessageUi("answer", body, contentParts = parts)),
            input = "", isStreaming = false, thinkingEnabled = false)
        AgentConversationStore.save(context, "chat-1", mapOf("chat-1" to state), mapOf("chat-1" to "Fixture"), mapOf("chat-1" to 1L))
        NexoDatabase.closeForTests()
        val restored = AgentConversationStore.loadConversation(context, "chat-1")!!.messages.filterIsInstance<AgentMessageUi>().single()
        assertEquals(body, restored.content)
        assertEquals(parts, restored.contentParts)
        val stored = NexoDatabase.get(context).conversationDao().messageRow("chat-1", "answer")!!
        assertTrue(stored.contentPartsJson.startsWith(io.github.mangi.nexo.data.db.ChunkedTextDao.REFERENCE_PREFIX))
    }

    @Test fun malformedFutureContentKeepsLegacyTextAndFinishedToolProducesOpenableFilePartOnce() {
        val fallback = NexoContentParts.decode("{\"version\":99}", "legacy", "original text")
        assertEquals(listOf(MarkdownPart("legacy:body", "original text")), fallback)
        val projector = AgentRunMessageProjector()
        val started = projector.applyEvent("run-1", AgentEvent.ToolStarted(1, "write", "write_file", "write"), emptyList())
        val event = AgentEvent.ToolFinished(1, "write", "write_file", "done", 0, 0, true,
            artifactId = "artifact-1", artifactName = "Report.md")
        val projected = projector.applyEvent("run-1", event, started)
        val files = projected.filterIsInstance<AgentMessageUi>().single().contentParts
        assertTrue(files.single() is FilePart)
        assertEquals(projected, projector.applyEvent("run-1", event, projected))
        assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
        assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
    }

    @Test fun registeringFailedOrUntrustedTextCannotPretendToProduceAFile() {
        val call = AgentToolProtocol.ToolCall("fixture", "write_file", "{}")
        assertEquals("{\"ok\":false}", RunArtifactCapture.fileResult(context, call, "{\"ok\":false}", "conversation", "chat"))
        assertTrue(NexoArtifactLedger(context).list().isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceArtifactStore(context).record("run", "../outside", location = "workspace")
        }
    }
}
