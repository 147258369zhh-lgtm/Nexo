package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoRunDatabase
import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationMessage
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentRunArchiveStoreTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        File(context.filesDir, MediaArtifactStore.MEDIA_DIR_NAME).deleteRecursively()
    }

    @Test
    fun eventBufferKeepsOnlyDurableEventsAndReturnsDetachedSnapshots() {
        val handoff = AgentRuntimeWire.EntryHandoff(id = "fixture", source = "external_test",
            payload = AgentExternalArchivePayload("user text", "conversation", "title").toJson())
        val events = requireNotNull(AgentRunArchiveStore.createEventBuffer(handoff))
        val answer = AgentEvent.RunFinished(round = 1, contentChars = 3)
        AgentRunArchiveStore.record(events, AgentEvent.SubagentProgress(1, "call", "sub", "explore", "{}"))
        AgentRunArchiveStore.record(events, answer)
        val first = AgentRunArchiveStore.snapshot(events)
        AgentRunArchiveStore.record(events, answer)
        assertEquals(listOf(answer), first)
        assertEquals(listOf(answer, answer), AgentRunArchiveStore.snapshot(events))
    }

    @Test
    fun archiveDropsSearchSuggestionsAndKeepsAnswer() = runBlocking {
        val answer = AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 2, "回答")
        AgentRunArchiveStore.add(context, AgentRunArchiveStore.ArchivedRun(
            handoff = AgentRuntimeWire.EntryHandoff("search", "external_test", "fixture"),
            events = listOf(answer, AgentEvent.SearchSuggestions(1, 0, "<div>不应保存</div>")),
            result = AgentRuntimeWire.RunResult("search", true, "回答"),
            createdAt = 1L,
        ))
        val restored = AgentRunArchiveStore.list(context).single()
        assertEquals(listOf(answer), restored.events)
        assertEquals("回答", restored.result.content)
    }

    @Test
    fun onlyRunsWithAnExternalArchiveConsumerAllocateAnEventBuffer() {
        assertNull(AgentRunArchiveStore.createEventBuffer(null))
        assertNull(AgentRunArchiveStore.createEventBuffer(
            AgentRuntimeWire.EntryHandoff(
                id = "ui-run",
                source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                payload = AgentUiHandoffPayload(conversationId = "conversation").toJson(),
            )
        ))
        assertNull(AgentRunArchiveStore.createEventBuffer(
            AgentRuntimeWire.EntryHandoff("invalid-run", "external_test", "invalid payload")
        ))
        assertNotNull(AgentRunArchiveStore.createEventBuffer(
            AgentRuntimeWire.EntryHandoff(
                id = "external-run",
                source = "external_test",
                payload = AgentExternalArchivePayload("请求", "session", "外部入口").toJson(),
            )
        ))
    }

    @Test
    fun saveAndLoadPreservesHandoffEventsAndResult() = runBlocking {
        val createdAt = System.currentTimeMillis()
        val archivedRun = AgentRunArchiveStore.ArchivedRun(
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "run-1",
                source = "external_test",
                payload = AgentExternalArchivePayload(
                    userText = "查一下系统状态",
                    conversationKey = "session-1",
                    title = "外部入口",
                ).toJson(),
            ),
            events = listOf(
                AgentEvent.AssistantBlockDelta(
                    round = 1,
                    kind = AgentEvent.AssistantBlockKind.THINKING,
                    index = 0,
                    deltaChars = 2,
                    delta = "先",
                ),
                AgentEvent.AssistantBlockDelta(
                    round = 1,
                    kind = AgentEvent.AssistantBlockKind.THINKING,
                    index = 0,
                    deltaChars = 2,
                    delta = "看",
                ),
                AgentEvent.ToolStarted(
                    round = 1,
                    toolCallId = "call-1",
                    name = "run_command",
                    argsPreview = "执行命令 · Android · root",
                    command = "uptime",
                ),
                AgentEvent.ToolFinished(
                    round = 1,
                    toolCallId = "call-1",
                    name = "run_command",
                    resultSummary = "ok=true, chars=42",
                    imageCount = 0,
                    imageBytes = 0,
                ),
                AgentEvent.RunFinished(
                    round = 1,
                    contentChars = 12,
                ),
            ),
            result = AgentRuntimeWire.RunResult(
                runId = "run-1",
                ok = true,
                content = "系统状态正常",
                reasoningContent = "先看系统状态",
                transcript = listOf(
                    ConversationMessage(
                        role = "assistant",
                        content = "系统状态正常",
                    )
                ),
            ),
            createdAt = createdAt,
            userImagePreviews = listOf(
                "data:image/png;base64,cHJldmlldw==",
            ),
        )

        AgentRunArchiveStore.add(context, archivedRun)

        val restored = AgentRunArchiveStore.list(context).single()

        assertEquals(archivedRun.handoff, restored.handoff)
        assertEquals(archivedRun.result, restored.result)
        assertEquals(archivedRun.createdAt, restored.createdAt)
        val externalizedRef = restored.userImagePreviews.single()
        assertTrue(MediaArtifactStore.isMediaRef(externalizedRef))
        assertEquals("preview", MediaArtifactStore.readBytes(context, externalizedRef)?.decodeToString())
        val rawStored = NexoRunDatabase.get(context).openHelper.readableDatabase
            .query("SELECT user_image_previews_json FROM runtime_archive_runs WHERE archive_run_id = 'run-1'")
            .use { it.moveToFirst(); it.getString(0) }
        assertFalse(rawStored.contains("data:image/"))
        assertTrue(MediaArtifactStore.isMediaRef(org.json.JSONArray(rawStored).getString(0)))
        assertEquals(
            AgentEvent.AssistantBlockDelta(
                round = 1,
                kind = AgentEvent.AssistantBlockKind.THINKING,
                index = 0,
                deltaChars = 4,
                delta = "先看",
            ),
            restored.events.first()
        )
        assertEquals(4, restored.events.size)
        assertEquals(archivedRun.events[2], restored.events[1])
    }

    @Test
    fun removeDeletesByRunIdOrHandoffId() = runBlocking {
        val createdAt = System.currentTimeMillis()
        AgentRunArchiveStore.add(
            context,
            AgentRunArchiveStore.ArchivedRun(
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = "handoff-1",
                    source = "external_test",
                    payload = AgentExternalArchivePayload(
                        userText = "查一下系统状态",
                        conversationKey = "session-1",
                        title = "外部入口",
                    ).toJson(),
                ),
                events = emptyList(),
                result = AgentRuntimeWire.RunResult(
                    runId = "run-1",
                    ok = true,
                    content = "done",
                ),
                createdAt = createdAt,
            )
        )

        AgentRunArchiveStore.remove(context, "run-1")

        assertEquals(emptyList<AgentRunArchiveStore.ArchivedRun>(), AgentRunArchiveStore.list(context))
    }
}
