package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.mangi.nexo.application.conversation.RetryReview
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import kotlinx.coroutines.runBlocking
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationStreamStoreTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun suspendedApprovalDoesNotOfferManualRetryOrShowTheFailureDetail() = runBlocking {
        val fixture = Fixture()
        assertTrue(fixture.store.runStore.register("run-1", "c1"))
        fixture.store.applyRunResult("run-1", AgentRuntimeWire.RunResult("run-1", false, "", "internal detail",
            failureCode = "WAITING_FOR_APPROVAL"))
        val notice = fixture.conversations.getValue("c1").messages.last() as SystemNoticeMessageUi
        assertEquals(SystemNoticeCode.ApprovalWaiting, notice.code)
        assertNull(notice.detail)
        assertFalse(io.github.mangi.nexo.application.conversation.ManualRetryReview.retryable(notice.code))
        assertEquals(RetryReview.CHANGED, fixture.store.retryFailedMessage(notice.id))
        assertTrue(fixture.launchedRuns.isEmpty())
    }

    @Test
    fun failureBeforeHandoffCanRetryWithoutInventingAnExecutionReceipt() = runBlocking {
        val user = UserMessageUi("user-run-1", "整理今日待办")
        val row = ConversationMessage("user", user.content, messageId = user.id, historyRunId = "run-1")
        val fixture = Fixture(emptyChatState(false).copy(messages = listOf(user), history = listOf(row), journal = listOf(row)))
        assertTrue(fixture.store.runStore.register("run-1", "c1"))
        fixture.store.applyRunResult("run-1", AgentRuntimeWire.RunResult("run-1", false, "", "模型未配置"),
            failedBeforeDispatch = true)
        val notice = fixture.conversations.getValue("c1").messages.last() as SystemNoticeMessageUi
        assertNull(fixture.store.retryFailedMessage(notice.id))
        assertEquals(user.content, fixture.launchedRuns.single().prompt)
        assertEquals(RetryReview.UNKNOWN, fixture.store.retryFailedMessage(notice.id))
        assertEquals(1, fixture.launchedRuns.size)
    }

    @Test
    fun failedMessageRetriesOnlyAfterReviewAndKeepsOriginalPrivacyAndPluginAttribution() = runBlocking {
        val user = UserMessageUi("user-run-1", "仅限本机")
        val notice = SystemNoticeMessageUi("assistant-run-1-1", SystemNoticeCode.Stopped)
        val history = ConversationMessage("user", user.content, messageId = user.id,
            historyRunId = "run-1", onDeviceOnly = true, sourcePluginIds = setOf("owner"))
        val state = emptyChatState(false).copy(messages = listOf(user, notice), journal = listOf(history), history = listOf(history))
        val fixture = Fixture(state)
        assertEquals(RetryReview.UNKNOWN, fixture.store.retryFailedMessage(notice.id))
        assertTrue(fixture.launchedRuns.isEmpty())
        fixture.gateway.retryReview = null
        assertNull(fixture.store.retryFailedMessage(notice.id))
        val retry = fixture.launchedRuns.single()
        assertEquals("c1", retry.conversationId)
        assertEquals(user.content, retry.prompt)
        assertTrue(retry.inheritedOnDeviceOnly)
        assertEquals(setOf("owner"), retry.sourcePluginIds)
        assertEquals(listOf(user), retry.messages)
        assertTrue(retry.runId != "run-1")
        fixture.conversations["c1"] = state.copy(messages = state.messages + UserMessageUi("next", "新一轮"))
        assertNotNull(fixture.store.retryFailedMessage(notice.id))
        fixture.store.regenerateMessage(notice.id)
        assertEquals(1, fixture.launchedRuns.size)
    }

    @Test
    fun runRegistrationStreamingDeltaCoalescingStopAndSettlementUpdateStateFlow() {
        val fixture = Fixture()
        assertTrue(fixture.store.runStore.register("run-1", "c1"))
        fixture.store.setConversationStreaming("run-1", true)

        assertEquals(setOf("run-1"), fixture.store.state.value.activeRunIds)
        assertEquals(setOf("c1"), fixture.store.state.value.streamingConversationIds)
        assertTrue(fixture.store.isConversationBusy("c1"))

        // Streaming deltas coalesce without advancing timestamp until flushed.
        val timestampUpdatesBefore = fixture.timestampUpdates
        fixture.store.enqueueRunEvent(
            "run-1",
            AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 5, "Hello"),
        )
        fixture.store.enqueueRunEvent(
            "run-1",
            AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 6, " World"),
        )
        fixture.store.flushPendingRunDelta("run-1")
        val streamed = fixture.conversations.getValue("c1").messages.filterIsInstance<AgentMessageUi>().last()
        assertEquals("Hello World", streamed.content)
        assertEquals(timestampUpdatesBefore, fixture.timestampUpdates)

        // User stop cancels run via gateway and marks run stopped.
        fixture.store.stopCurrentRun()
        assertTrue(fixture.store.runStore.isStopRequested("run-1"))
        assertTrue(fixture.store.runStore.wasStoppedByUser("run-1"))
        assertEquals(listOf("run-1"), fixture.gateway.cancelledRuns)

        // Settlement persists, clears streaming & runStore, and updates StateFlow.
        fixture.store.applyRunResult(
            runId = "run-1",
            result = AgentRuntimeWire.RunResult(
                runId = "run-1",
                ok = true,
                content = "Hello World",
                transcript = listOf(ConversationMessage(role = "assistant", content = "Hello World")),
            ),
            acknowledgeRuntimeResult = true,
        )
        assertTrue(fixture.store.state.value.activeRunIds.isEmpty())
        assertTrue(fixture.store.state.value.streamingConversationIds.isEmpty())
        assertFalse(fixture.store.isConversationBusy("c1"))
        assertEquals(listOf("run-1"), fixture.gateway.ackedRuns)
    }

    @Test
    fun autoTitleSchedulingSingleAttemptRollbackAndInvalidation() {
        val fixture = Fixture()
        fixture.titles["c1"] = "Fallback Title"
        fixture.store.recordAutoTitleFallback("c1", "Fallback Title")
        val config = ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "sk-test",
            model = "gpt-test",
            systemPrompt = "",
        )
        val input = AgentAppState.ChatTitleInput("Fallback Title", "Explain coroutines", config, onDeviceOnly = false)

        // Failure to persist rolls back the generated title to the fallback.
        fixture.gateway.nextGeneratedTitle = "Kotlin Coroutines Guide"
        fixture.nextPersistResult = false
        fixture.store.scheduleAutoTitle("c1", input, "Coroutines reply")
        assertEquals("Fallback Title", fixture.titles["c1"])

        // Fallback was consumed (single attempt): second attempt with same input does nothing.
        fixture.nextPersistResult = true
        fixture.store.scheduleAutoTitle("c1", input, "Coroutines reply")
        assertEquals("Fallback Title", fixture.titles["c1"])

        // Re-recording fallback and invalidating prevents scheduling.
        fixture.store.recordAutoTitleFallback("c1", "Fallback Title")
        fixture.store.invalidateAutoTitle("c1")
        fixture.store.scheduleAutoTitle("c1", input, "Coroutines reply")
        assertEquals("Fallback Title", fixture.titles["c1"])

        // Happy path succeeds and updates title cleanly.
        fixture.store.recordAutoTitleFallback("c1", "Fallback Title")
        fixture.store.scheduleAutoTitle("c1", input, "Coroutines reply")
        assertEquals("Kotlin Coroutines Guide", fixture.titles["c1"])
    }

    @Test
    fun deletingDuringRunCancelsAndWaitsForSettlementBeforeTruncatingHistory() {
        val u1 = UserMessageUi("u1", "first")
        val u2 = UserMessageUi("u2", "second")
        val history = listOf(
            ConversationMessage("user", "first", messageId = "u1"),
            ConversationMessage("user", "second", messageId = "u2"),
        )
        val fixture = Fixture(emptyChatState(false).copy(messages = listOf(u1, u2), history = history, journal = history, isStreaming = true))
        assertTrue(fixture.store.runStore.register("run-1", "c1"))

        fixture.store.deleteMessageTurn("u2")
        assertEquals(listOf("run-1"), fixture.gateway.cancelledRuns)
        assertEquals(listOf("u1", "u2"), fixture.conversations.getValue("c1").messages.map { it.id })

        fixture.store.applyRunResult("run-1", AgentRuntimeWire.RunResult("run-1", false, "", "stopped"))
        val result = fixture.conversations.getValue("c1")
        assertEquals(listOf("u1"), result.messages.map { it.id })
        assertEquals(listOf("u1"), result.history.map { it.messageId })
        assertEquals(listOf("u1"), result.journal.map { it.messageId })
    }

    @Test
    fun failedSettlementDoesNotApplyPendingDelete() {
        val fixture = Fixture()
        assertTrue(fixture.store.runStore.register("run-1", "c1"))
        fixture.store.deleteMessageTurn("u0")
        fixture.nextPersistResult = false
        fixture.store.applyRunResult("run-1", AgentRuntimeWire.RunResult("run-1", false, "", "stopped"))
        assertTrue(fixture.emptiedConversations.isEmpty())
        assertTrue(fixture.conversations.getValue("c1").messages.any { it.id == "u0" })
    }

    @Test
    fun editingDuringRunWaitsForSettlement() {
        val fixture = Fixture()
        assertTrue(fixture.store.runStore.register("run-1", "c1"))
        fixture.store.beginMessageEdit("u0")
        assertNull(fixture.conversations.getValue("c1").messageEdit)
        assertEquals(listOf("run-1"), fixture.gateway.cancelledRuns)
        fixture.store.applyRunResult("run-1", AgentRuntimeWire.RunResult("run-1", false, "", "stopped"))
        assertEquals("u0", fixture.conversations.getValue("c1").messageEdit?.targetMessageId)
    }

    @Test
    fun pendingDeleteStaysWithOriginalConversationAfterSelectionChanges() {
        val first = UserMessageUi("first", "first")
        val second = UserMessageUi("second", "second")
        val history = listOf(
            ConversationMessage("user", "first", messageId = first.id),
            ConversationMessage("user", "second", messageId = second.id),
        )
        val fixture = Fixture(emptyChatState(false).copy(messages = listOf(first, second), history = history, journal = history))
        val other = emptyChatState(false).copy(messages = listOf(UserMessageUi("other", "other")))
        fixture.conversations["c2"] = other
        assertTrue(fixture.store.runStore.register("run-1", "c1"))
        fixture.store.deleteMessageTurn("second")
        fixture.selectedId = "c2"
        fixture.store.applyRunResult("run-1", AgentRuntimeWire.RunResult("run-1", false, "", "stopped"))
        assertEquals(listOf("first"), fixture.conversations.getValue("c1").messages.map { it.id })
        assertEquals(other, fixture.conversations.getValue("c2"))
    }

    @Test
    fun messageEditDeleteAndRegenerateRespectTurnBoundaries() {
        val u1 = UserMessageUi("u1", "First question")
        val a1 = AgentMessageUi("a1", "First answer", isStreaming = false)
        val u2 = UserMessageUi("u2", "Second question")
        val a2 = AgentMessageUi("a2", "Second answer", isStreaming = false)
        val history = listOf(
            ConversationMessage(role = "user", content = u1.content, messageId = u1.id),
            ConversationMessage(role = "assistant", content = a1.content, messageId = a1.id),
            ConversationMessage(role = "user", content = u2.content, messageId = u2.id),
            ConversationMessage(role = "assistant", content = a2.content, messageId = a2.id),
        )
        val fixture = Fixture(
            initialState = AgentChatHomeUiState(
                messages = listOf(u1, a1, u2, a2),
                history = history,
                journal = history,
                input = "unsent draft",
                isStreaming = false,
                thinkingEnabled = false,
            ),
        )

        // Revision impact for turn 1 sees 1 later turn.
        assertEquals(1, fixture.store.messageRevisionImpact("u1")?.laterTurnCount)

        // Begin & cancel message edit restores previous draft cleanly.
        fixture.store.beginMessageEdit("u1")
        assertEquals("First question", fixture.conversations.getValue("c1").input)
        assertNotNull(fixture.conversations.getValue("c1").messageEdit)
        fixture.store.cancelMessageEdit()
        assertEquals("unsent draft", fixture.conversations.getValue("c1").input)
        assertNull(fixture.conversations.getValue("c1").messageEdit)

        // Regenerate turn 2 launches run with prefix up to u2.
        fixture.store.regenerateMessage("a2")
        assertEquals(1, fixture.launchedRuns.size)
        val regen = fixture.launchedRuns.single()
        assertEquals("Second question", regen.prompt)
        assertEquals(listOf("u1", "a1", "u2"), regen.messages.map { it.id })

        // Deleting turn 2 leaves turn 1 intact; deleting turn 1 removes emptied conversation.
        fixture.store.deleteMessageTurn("u2")
        assertEquals(listOf("u1", "a1"), fixture.conversations.getValue("c1").messages.map { it.id })
        assertTrue(fixture.emptiedConversations.isEmpty())

        fixture.store.deleteMessageTurn("u1")
        assertEquals(listOf("c1"), fixture.emptiedConversations)
    }

    private inner class Fixture(
        initialState: AgentChatHomeUiState = AgentChatHomeUiState(
            messages = listOf(UserMessageUi("u0", "hi")),
            history = listOf(ConversationMessage(role = "user", content = "hi", messageId = "u0")),
            journal = listOf(ConversationMessage(role = "user", content = "hi", messageId = "u0")),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
        ),
    ) {
        val conversations = mutableMapOf("c1" to initialState)
        var selectedId = "c1"
        val titles = mutableMapOf("c1" to "Chat 1")
        var timestampUpdates = 0
        var nextPersistResult = true
        val launchedRuns = mutableListOf<RunLaunchParams>()
        val emptiedConversations = mutableListOf<String>()
        val gateway = FakeStreamRuntimeGateway()

        val store = ConversationStreamStore(
            scope = scope,
            defaultThinkingEnabled = false,
            gateway = gateway,
            readSelectedConversationId = { selectedId },
            readHomeState = { conversations.getValue(selectedId) },
            readConversationsById = { conversations },
            readConversationTitle = { titles[it] },
            isModelPickerChanging = { false },
            updateCurrentConversation = { next, updateTimestamp ->
                conversations[selectedId] = next
                if (updateTimestamp) timestampUpdates++
            },
            updateConversation = { id, next, updateTimestamp ->
                conversations[id] = next
                if (updateTimestamp) timestampUpdates++
            },
            putConversationTitle = { id, title -> titles[id] = title },
            uniqueConversationTitle = { candidate, _, _ -> candidate },
            persistConversations = { onSaved ->
                if (nextPersistResult) onSaved?.invoke()
                CompletableDeferred(nextPersistResult)
            },
            ioDispatcher = Dispatchers.Unconfined,
        ).apply {
            onLaunchRun = { launchedRuns += it; true }
            onRemoveEmptiedConversation = { emptiedConversations += it }
        }
    }

    private class FakeStreamRuntimeGateway : StreamRuntimeGateway {
        var retryReview: RetryReview? = RetryReview.UNKNOWN
        override suspend fun reviewRetry(conversationId: String, originalRunId: String, notice: SystemNoticeCode): RetryReview? {
            assertEquals("c1", conversationId)
            assertEquals("run-1", originalRunId)
            return retryReview
        }
        val cancelledRuns = mutableListOf<String>()
        val ackedRuns = mutableListOf<String>()
        var nextGeneratedTitle: String? = null
        var backupActive = false

        override suspend fun cancelRun(runId: String) { cancelledRuns += runId }
        override fun ackResult(runId: String): Boolean { ackedRuns += runId; return true }
        override suspend fun saveOwnerGoal(conversationId: String, runId: String?, edit: OwnerGoalEdit) = Unit
        override suspend fun generateAutoTitle(
            config: ModelConfig,
            prompt: String,
            reply: String,
            onDeviceOnly: Boolean,
        ): String? = nextGeneratedTitle
        override fun isBackupOperationActive(): Boolean = backupActive
        override fun showToastRes(resId: Int, long: Boolean) = Unit
    }
}
