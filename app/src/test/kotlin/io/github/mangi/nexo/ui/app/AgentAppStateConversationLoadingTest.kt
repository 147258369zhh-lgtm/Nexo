package io.github.mangi.nexo.ui.app

import androidx.room.support.getSupportWrapper
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import android.app.Application
import android.content.Context
import android.content.ComponentName
import android.net.Uri
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.nexo.agent.runtime.AgentRunArchiveStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationDraft
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.zhh_lgtm.nexo.ui.chat.ConversationHistoryLoadState
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "en-rUS")
class AgentAppStateConversationLoadingTest {
    private lateinit var context: Context
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main.immediate)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        shadowOf(RuntimeEnvironment.getApplication()).declareActionUnbindable(AgentRuntimeWire.ACTION_BIND)
        // Android does not deliver a disconnect callback for the caller's own unbind.
        // Robolectric would otherwise synthesize one with a null name after this rejected bind.
        shadowOf(RuntimeEnvironment.getApplication()).setUnbindServiceCallsOnServiceDisconnected(false)
        // This fixture exercises local stores, not Binder. Robolectric's default bind succeeds
        // with a null ComponentName, which Room's optional metrics invalidation client rejects.
        shadowOf(RuntimeEnvironment.getApplication()).declareComponentUnbindable(
            ComponentName(context, "androidx.room.MultiInstanceInvalidationService"),
        )
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        // Keep startup migration/scheduler/metrics workers out of this local state fixture.
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.init(context)
    }

    @After
    fun tearDown() {
        scope.cancel()
        awaitCondition { job.isCompleted }
        NexoDatabase.closeForTests()
    }

    @Test
    fun preparationFailureSettlesRunAndPreservesSubmittedMessage() {
        installFixtureModel()
        seed("first" to conversation("first").copy(modelId = "fixture-pinned"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }, prepareRuntimeConfig = { error("fixture configuration unavailable") })
        awaitLoaded(state, "first")
        awaitFixtureModel(state)
        assertTrue(state.sendCurrentMessage("保留这条任务"))
        awaitCondition { !state.homeState.isStreaming && state.runStoreForTest().observedRunIds.isEmpty() }
        assertTrue(state.homeState.messages.filterIsInstance<UserMessageUi>().any { it.content == "保留这条任务" })
        assertTrue(state.sendCurrentMessage("可以继续发送"))
        awaitCondition { !state.homeState.isStreaming && state.runStoreForTest().observedRunIds.isEmpty() }
    }

    @Test
    fun resubmittingConfirmedRewriteDoesNotShowItWhenTheNewRunFailsBeforeDispatch() {
        installFixtureModel()
        val old = conversation("first", count = 1)
        val input = (old.messages.single() as UserMessageUi).copy(promptOptimizedContent = "previous rewrite",
            promptOptimizationAttempted = true)
        seed("first" to old.copy(modelId = "fixture-pinned", messages = listOf(input)))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }, prepareRuntimeConfig = { error("fixture configuration unavailable") })
        awaitLoaded(state, "first")
        awaitFixtureModel(state)
        fun user() = state.homeState.messages.filterIsInstance<UserMessageUi>().single()
        assertEquals("previous rewrite", user().sentOptimizedPrompt)
        state.beginMessageEdit(input.id)
        assertTrue(state.sendCurrentMessage(input.content))
        awaitCondition { !state.homeState.isStreaming && state.runStoreForTest().observedRunIds.isEmpty() }
        assertEquals(input.content, user().content)
        assertTrue(user().promptOptimizationAttempted)
        assertNull(user().sentOptimizedPrompt)
    }

    @Test
    fun stopDuringPreparationCannotStartRuntimeAfterConfigurationReturns() {
        installFixtureModel()
        seed("first" to conversation("first").copy(modelId = "fixture-pinned"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }, prepareRuntimeConfig = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            null
        })
        awaitLoaded(state, "first")
        awaitFixtureModel(state)
        try {
            assertTrue(state.sendCurrentMessage("在准备期间停止"))
            awaitCondition { entered.count == 0L }
            state.stopCurrentRun()
            val runId = state.runStoreForTest().observedRunIds.single()
            assertTrue(state.runStoreForTest().wasStoppedByUser(runId))
            release.countDown()
            awaitCondition { !state.homeState.isStreaming && state.runStoreForTest().observedRunIds.isEmpty() }
        } finally { release.countDown() }
    }

    @Test
    fun fastConversationSwitchesKeepTheLastSelectionAndRestoreEveryBody() {
        seed("first" to conversation("first"), "second" to conversation("second"), "third" to conversation("third"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })

        state.selectConversation("second")
        state.selectConversation("third")
        awaitLoaded(state, "third")
        assertEquals(listOf("third-0", "third-1", "third-2"), state.homeState.messages.map { it.id })

        state.selectConversation("second")
        awaitLoaded(state, "second")
        assertEquals(listOf("second-0", "second-1", "second-2"), state.homeState.messages.map { it.id })
        state.selectConversation("first")
        awaitLoaded(state, "first")
        assertEquals(listOf("first-0", "first-1", "first-2"), state.homeState.messages.map { it.id })
        assertEquals(9, runBlocking {
            val dao = NexoDatabase.get(context).conversationDao()
            listOf("first", "second", "third").sumOf { dao.messageCount(it) }
        })
    }

    @Test
    fun deletingTheSelectedConversationLoadsTheNextConversation() {
        seed("first" to conversation("first"), "second" to conversation("second"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })

        state.deleteConversation("first")

        awaitLoaded(state, "second")
        assertEquals(listOf("second-0", "second-1", "second-2"), state.homeState.messages.map { it.id })
        awaitCondition { runBlocking { NexoDatabase.get(context).conversationDao().messageCount("first") == 0 } }
        assertEquals(3, runBlocking { NexoDatabase.get(context).conversationDao().messageCount("second") })
    }

    @Test
    fun deletingAnUnloadedConversationKeepsOtherStoredConversationsIntact() {
        seed("first" to conversation("first"), "second" to conversation("second"), "third" to conversation("third"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })

        state.deleteConversation("second")
        awaitCondition { runBlocking { NexoDatabase.get(context).conversationDao().messageCount("second") == 0 } }
        state.selectConversation("third")

        awaitLoaded(state, "third")
        assertEquals("third", state.conversationPaneState.selectedConversationId)
        assertEquals(3, state.homeState.messages.size)
        assertEquals(3, runBlocking { NexoDatabase.get(context).conversationDao().messageCount("first") })
        assertEquals(setOf("first", "third"), state.conversationPaneState.conversations.map { it.id }.toSet())
    }

    @Test
    fun loadingAnEarlierPageThenDeletingATurnPreservesTheEarlierPrefix() {
        seed("first" to conversation("first", count = 150))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        assertTrue(state.homeState.hasEarlierMessages)
        assertEquals(128, state.homeState.messages.size)

        state.loadEarlierMessages()
        awaitCondition { !state.isLoadingEarlierMessages && !state.homeState.hasEarlierMessages }
        assertEquals((0 until 150).map { "first-$it" }, state.homeState.messages.map { it.id })
        state.deleteMessageTurn("first-149")
        awaitCondition { runBlocking { NexoDatabase.get(context).conversationDao().messageCount("first") == 149 } }

        val messages = runBlocking { AgentConversationStore.loadAllMessages(context, "first") }
        assertEquals((0 until 149).map { "first-$it" }, messages.map { it.id })
    }

    @Test
    fun searchAndExportIncludeMessagesOutsideTheLoadedWindow() {
        seed("first" to conversation("first"), "second" to conversation("second", count = 150))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })

        state.updateSearchQuery("second-message-0-end")
        awaitCondition { state.conversationPaneState.conversations.map { it.id } == listOf("second") }
        assertEquals("first", state.conversationPaneState.selectedConversationId)

        val markdown = runBlocking { state.exportConversationMarkdown("second") }
        assertTrue(requireNotNull(markdown).contains("second-message-0-end"))
        assertTrue(markdown.contains("second-message-149-end"))
        assertFalse(state.isLoadingConversation)
    }

    @Test
    fun rapidSearchAndClearCannotPublishResultsFromAnEarlierQuery() {
        seed("first" to conversation("first"), "second" to conversation("second", count = 150))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        state.updateSearchQuery("second-message-0-end")
        state.updateSearchQuery("first-message-0-end")
        awaitCondition { state.conversationPaneState.conversations.map { it.id } == listOf("first") }

        state.updateSearchQuery("second-message-0-end")
        state.setConversationArchiveViewOpen(true)
        assertEquals("", state.conversationPaneState.searchQuery)
        assertEquals(setOf("first", "second"), state.conversationPaneState.conversations.map { it.id }.toSet())
    }

    @Test
    fun streamingPagesKeepAllHistoryAndDoNotReleaseTheTailUntilCompletion() {
        seed("first" to conversation("first", count = 600))
        val state = AgentAppState(context, scope, runBlocking { AgentConversationStore.loadForUi(context) })
        awaitLoaded(state, "first")
        state.registerRunForTest("run-a", "first")
        repeat(3) {
            state.loadEarlierMessages()
            awaitCondition { !state.isLoadingEarlierMessages }
        }
        assertTrue(state.homeState.isStreaming)
        assertEquals(512, state.homeState.messages.size)
        assertEquals("first-88", state.homeState.messages.first().id)
        state.updateHistoryViewport(atLatest = true)
        assertFalse(state.isLoadingEarlierMessages)
        assertEquals("first-599", state.homeState.messages.last().id)
        state.completeRunForTest("run-a", "流式分页结果")
        awaitCondition { !state.homeState.isStreaming }
        state.updateHistoryViewport(atLatest = true)
        awaitCondition { !state.isLoadingEarlierMessages }
        assertEquals(128, state.homeState.messages.size)
        assertEquals("流式分页结果", (state.homeState.messages.last() as AgentMessageUi).content)
        assertEquals(601, runBlocking { NexoDatabase.get(context).conversationDao().messageCount("first") })
    }

    @Test
    fun repeatedPrefetchRequestsLoadOnlyOnePage() {
        seed("first" to conversation("first", count = 600))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })

        repeat(10) { state.loadEarlierMessages() }
        awaitCondition { !state.isLoadingEarlierMessages }

        assertEquals(256, state.homeState.messages.size)
        assertEquals(256, state.homeState.messages.map { it.id }.distinct().size)
        assertEquals("first-344", state.homeState.messages.first().id)
    }

    @Test
    fun switchingConversationCancelsAnOutstandingHistoryRead() {
        seed("first" to conversation("first", count = 600), "second" to conversation("second"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })

        state.loadEarlierMessages()
        state.selectConversation("second")
        awaitLoaded(state, "second")

        assertEquals(ConversationHistoryLoadState.Idle, state.historyLoadState)
        assertEquals(listOf("second-0", "second-1", "second-2"), state.homeState.messages.map { it.id })
        assertEquals(600, runBlocking { NexoDatabase.get(context).conversationDao().messageCount("first") })
    }

    @Test
    fun failedPageKeepsTheCurrentWindowAndCanBeRetried() {
        val original = conversation("first", count = 300)
        val longMessage = UserMessageUi("first-100", "历史正文".repeat(6_000))
        seed("first" to original.copy(messages = original.messages.map { if (it.id == longMessage.id) longMessage else it }))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        NexoDatabase.get(context).getSupportWrapper().execSQL(
            "DELETE FROM agent_text_chunks WHERE owner_table = 'conversation_messages' AND owner_id = 'first-100'",
        )

        state.loadEarlierMessages()
        awaitCondition { state.historyLoadState == ConversationHistoryLoadState.Failed }
        assertEquals(128, state.homeState.messages.size)
        assertEquals("first-172", state.homeState.messages.first().id)

        runBlocking {
            NexoDatabase.get(context).conversationDao().insertMessages(listOf(
                ConversationMessageEntity(longMessage.id, "first", 100, "user", longMessage.content),
            ))
        }
        state.loadEarlierMessages()
        awaitCondition { !state.isLoadingEarlierMessages }
        assertEquals(ConversationHistoryLoadState.Idle, state.historyLoadState)
        assertEquals(longMessage, state.homeState.messages.first { it.id == longMessage.id })
        assertEquals(300, runBlocking { NexoDatabase.get(context).conversationDao().messageCount("first") })
    }

    @Test
    fun returningToTheLatestMessagesReleasesOldPagesWithoutDeletingHistory() {
        seed("first" to conversation("first", count = 600))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        repeat(3) {
            state.loadEarlierMessages()
            awaitCondition { !state.isLoadingEarlierMessages }
        }
        assertEquals(512, state.homeState.messages.size)

        state.updateHistoryViewport(atLatest = true)
        awaitCondition { !state.isLoadingEarlierMessages }
        assertEquals(128, state.homeState.messages.size)
        assertEquals("first-472", state.homeState.messages.first().id)
        assertEquals(600, runBlocking { NexoDatabase.get(context).conversationDao().messageCount("first") })

        state.loadEarlierMessages()
        awaitCondition { !state.isLoadingEarlierMessages }
        assertEquals(256, state.homeState.messages.size)
        assertEquals("first-344", state.homeState.messages.first().id)
    }

    @Test
    fun scrollingBackToHistoryCancelsPageReleaseWithoutCancellingTheNextRead() {
        seed("first" to conversation("first", count = 600))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        repeat(3) {
            state.loadEarlierMessages()
            awaitCondition { !state.isLoadingEarlierMessages }
        }
        state.updateHistoryViewport(atLatest = true)
        state.updateHistoryViewport(atLatest = false)
        state.loadEarlierMessages()
        awaitCondition { !state.isLoadingEarlierMessages }

        assertEquals(600, state.homeState.messages.size)
        assertFalse(state.homeState.hasEarlierMessages)
        assertEquals(ConversationHistoryLoadState.Idle, state.historyLoadState)
    }

    @Test
    fun concurrentResultsAndStopRemainBoundToTheirConversations() {
        seed("first" to conversation("first"), "second" to conversation("second"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val runs = state.runStoreForTest()
        state.registerRunForTest("run-a", "first")
        state.selectConversation("second")
        awaitLoaded(state, "second")
        state.registerRunForTest("run-b", "second")
        state.selectConversation("first")
        awaitLoaded(state, "first")

        state.stopCurrentRun()
        assertTrue(runs.isStopRequested("run-a"))
        assertFalse(runs.isStopRequested("run-b"))
        state.completeRunForTest("run-b", "乙任务结果")
        awaitCondition { runs.observedRunIds == setOf("run-a") }

        assertEquals("first", state.conversationPaneState.selectedConversationId)
        assertTrue(state.homeState.isStreaming)
        assertFalse(state.homeState.messages.filterIsInstance<AgentMessageUi>().any { it.content == "乙任务结果" })
        assertEquals(setOf("run-a"), runs.observedRunIds)

        state.completeRunForTest("run-a", "甲任务结果")
        awaitCondition { !state.homeState.isStreaming }
        state.selectConversation("second")
        awaitLoaded(state, "second")
        assertTrue(state.homeState.messages.filterIsInstance<AgentMessageUi>().any { it.content == "乙任务结果" })
        assertFalse(state.homeState.messages.filterIsInstance<AgentMessageUi>().any { it.content == "甲任务结果" })
    }

    @Test
    fun deletingAnActiveConversationWaitsForItsResultAndKeepsOtherRuns() {
        seed("first" to conversation("first"), "second" to conversation("second"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val runs = state.runStoreForTest()
        state.registerRunForTest("run-a", "first")
        state.selectConversation("second")
        awaitLoaded(state, "second")
        state.registerRunForTest("run-b", "second")

        state.deleteConversation("first")
        assertTrue(state.conversationPaneState.conversations.any { it.id == "first" })
        assertTrue(runs.isStopRequested("run-a"))
        assertFalse(runs.isStopRequested("run-b"))

        state.completeRunForTest("run-a", "已保存的结果")
        awaitCondition { state.conversationPaneState.conversations.none { it.id == "first" } }
        assertEquals(setOf("run-b"), runs.observedRunIds)
        assertTrue(state.homeState.isStreaming)
        state.completeRunForTest("run-a", "迟到的结果")
        assertFalse(state.conversationPaneState.conversations.any { it.id == "first" })
        state.completeRunForTest("run-b", "另一个任务结果")
    }

    @Test
    fun backgroundQueueContinuesWithItsCompletedHistoryWhileAnotherConversationRuns() {
        seed("first" to conversation("first"), "second" to conversation("second"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val runs = state.runStoreForTest()
        state.registerRunForTest("run-a", "first")
        state.selectConversation("second")
        awaitLoaded(state, "second")
        state.registerRunForTest("run-b", "second")
        state.sendCurrentMessage("后台后续消息")
        state.selectConversation("first")
        awaitLoaded(state, "first")

        state.completeRunForTest("run-b", "后台已完成的回复")
        awaitCondition {
            runBlocking { AgentConversationStore.loadConversation(context, "second") }
                ?.journal?.any { it.role == "user" && it.content == "后台后续消息" } == true
        }
        val saved = requireNotNull(runBlocking { AgentConversationStore.loadConversation(context, "second") })
        val answerIndex = saved.journal.indexOfFirst { it.content == "后台已完成的回复" }
        val followupIndex = saved.journal.indexOfFirst { it.content == "后台后续消息" }
        assertTrue(answerIndex >= 0 && answerIndex < followupIndex)
        assertEquals("first", state.conversationPaneState.selectedConversationId)
        assertTrue(state.homeState.isStreaming)
        assertEquals("run-a", runs.activeRunId("first"))
        awaitCondition { runs.observedRunIds == setOf("run-a") }
        state.completeRunForTest("run-a", "前台任务完成")
    }

    @Test
    fun shareMergesTheLiveEditorInsteadOfTheStaleBusinessInputAndIsConsumedOnce() {
        seed("first" to conversation("first", count = 0))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val store = ConversationDraftRepository.get(context)
        val subject = ConversationSubject.chat("first")
        store.registerActive(store.open(subject)) { ConversationDraft("typed locally") }.use {
            state.acceptSharedContent(IncomingShareRequest(text = "incoming share"))
            assertEquals("first", state.conversationPaneState.selectedConversationId)
            assertEquals("typed locally\nincoming share", state.homeState.input)
            val version = state.homeState.inputSyncVersion
            // Equivalent to the mounted editor's explicit handoff before acknowledging the model.
            runBlocking { store.save(store.open(subject), ConversationDraft(state.homeState.input)).await() }
            state.consumeInputSync("first", version, state.homeState.input)
            assertEquals("", state.homeState.input)
            assertEquals("typed locally\nincoming share", runBlocking { store.load(store.open(subject)) }!!.text)
        }
    }

    @Test
    fun incomingShareWithoutARestoredEditorOpensAnotherChatAndKeepsTheUnseenDraft() {
        seed("first" to conversation("first", count = 0))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val store = ConversationDraftRepository.get(context)
        val subject = ConversationSubject.chat("first")
        runBlocking { store.save(store.open(subject), ConversationDraft("unseen draft")).await() }
        state.acceptSharedContent(IncomingShareRequest(text = "new share"))
        assertTrue(state.conversationPaneState.selectedConversationId != "first")
        assertEquals("new share", state.homeState.input)
        assertEquals("unseen draft", runBlocking { store.load(store.open(subject)) }!!.text)
    }

    @Test
    fun composerSubmissionPersistsPluginDraftSourceAfterTheEditorCloses() {
        installFixtureModel()
        val id = "plugin-draft-fixture"
        seed(id to conversation(id, count = 0).copy(modelId = "fixture-pinned"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }, prepareRuntimeConfig = { error("fixture configuration unavailable") })
        awaitLoaded(state, id)
        awaitFixtureModel(state)

        val repository = ConversationDraftRepository.get(context)
        val subject = ConversationSubject.chat(id)
        val plugin = "fixture.draft"
        val request = "fixture-page-request"
        var input = ConversationDraft("Local prefix ")
        repository.registerActive(repository.open(subject), replace = { input = it }) { input }.use {
            val insertion = scope.async { state.insertPluginDraft(id, "source text", plugin, request) }
            awaitCondition { insertion.isCompleted }
            assertTrue(runBlocking { insertion.await() })
            assertEquals("Local prefix source text", input.text)
        }
        assertNull(repository.activeDraft(subject))
        var receipt: Boolean? = null
        state.submitComposerMessage(input.text, interrupt = false) { receipt = it }
        assertEquals(true, receipt)
        awaitCondition {
            !state.homeState.isStreaming && state.runStoreForTest().observedRunIds.isEmpty() &&
                runBlocking { AgentConversationStore.loadConversation(context, id) }?.journal?.any {
                    it.role == "user" && it.content == input.text && it.sourcePluginIds == setOf(plugin) &&
                        it.sourcePluginRequestIds == setOf(request)
                } == true
        }
        val restored = requireNotNull(runBlocking { AgentConversationStore.loadConversation(context, id) })
        val message = restored.messages.filterIsInstance<UserMessageUi>().single()
        assertEquals(input.text, message.content)
        val stored = restored.journal.single { it.role == "user" && it.messageId == message.id }
        assertEquals(setOf(plugin), stored.sourcePluginIds)
        assertEquals(setOf(request), stored.sourcePluginRequestIds)
    }

    @Test
    fun delayedInputAcknowledgementCannotClearANewerShareOrAnotherConversation() {
        seed("first" to conversation("first", count = 0))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        state.acceptSharedContent(IncomingShareRequest(text = "first share"))
        val previousId = state.conversationPaneState.selectedConversationId
        val previousVersion = state.homeState.inputSyncVersion
        state.acceptSharedContent(IncomingShareRequest(text = "second share"))
        val currentId = state.conversationPaneState.selectedConversationId
        state.consumeInputSync(previousId, previousVersion, "first share")
        state.consumeInputSync(currentId, state.homeState.inputSyncVersion - 1, "second share")
        state.consumeInputSync(currentId, state.homeState.inputSyncVersion, "wrong text")
        assertEquals("second share", state.homeState.input)
        state.consumeInputSync(currentId, state.homeState.inputSyncVersion, "second share")
        assertEquals("", state.homeState.input)
    }

    @Test
    fun rejectedBlankInputHasNoReceiptButAQueuedMessageIsAcceptedByItsOwningRun() {
        seed("first" to conversation("first"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        assertFalse(state.sendCurrentMessage(" \n "))
        state.registerRunForTest("running", "first")
        assertTrue(state.sendCurrentMessage("next task"))
        assertEquals(listOf("next task"), state.homeState.queuedMessages.map { it.content })
        state.stopCurrentRun()
        state.completeRunForTest("running", "stopped")
    }

    @Test
    fun deletingAChatInvalidatesItsDraftAfterCommitAndKeepsTheSameIdMeetingDraft() {
        seed("first" to conversation("first"), "second" to conversation("second"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val store = ConversationDraftRepository.get(context)
        val old = store.open(ConversationSubject.chat("first"))
        val other = store.open(ConversationSubject.meeting("first"))
        runBlocking {
            store.save(old, ConversationDraft("deleted chat")).await()
            store.save(other, ConversationDraft("meeting remains")).await()
        }
        store.registerActive(old) { ConversationDraft("mounted editor") }.use {
            state.deleteConversation("first")
            awaitCondition { store.activeDraft(old.subject) == null }
            runBlocking { store.save(old, ConversationDraft("late disposal")).await(); store.flush() }
            assertEquals(null, runBlocking { store.load(store.open(old.subject)) })
            assertEquals("meeting remains", runBlocking { store.load(other) }!!.text)
        }
    }

    @Test
    fun slowImageResultIsDiscardedEvenWhenTheUserSwitchesAwayAndBackToTheSameChat() {
        seed("first" to conversation("first"), "second" to conversation("second"))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val uri = Uri.parse("content://draft-image/slow.png")
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jOioAAAAASUVORK5CYII=")
        shadowOf(context.contentResolver).registerInputStream(uri, object : ByteArrayInputStream(png) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return super.read(bytes, offset, length)
            }
        })
        try {
            state.attachImage(uri.toString())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            state.selectConversation("second")
            awaitLoaded(state, "second")
            state.selectConversation("first")
            awaitLoaded(state, "first")
            release.countDown()
            awaitCondition {
                NexoNotice.latestText == context.getString(io.github.mangi.nexo.R.string.state_ui_conversation_switched_selected_path_not_added_5bf91e)
            }
            assertTrue(state.homeState.pendingImages.isEmpty())
            state.selectConversation("second")
            awaitLoaded(state, "second")
            assertTrue(state.homeState.pendingImages.isEmpty())
        } finally { release.countDown() }
    }

    private fun AgentAppState.runStoreForTest(): AgentRunStore =
        AgentAppState::class.java.getDeclaredField("runStore").apply { isAccessible = true }.get(this) as AgentRunStore

    @Test
    fun voiceArchiveOpensAndAppendsToAnExistingEarlierConversationId() {
        val previous = "assistant-fa2945f5951c8f096f360631"
        val current = "assistant-7d15208d748ede63288bbe24"
        seed("first" to conversation("first"), previous to conversation(previous, count = 1))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val key = "voice-conversation"
        val runId = "persisted-voice-run"
        val archived = AgentRunArchiveStore.ArchivedRun(
            AgentRuntimeWire.EntryHandoff(runId, "eta_voice", AgentExternalArchivePayload("new turn", key, "Voice").toJson()),
            emptyList(), AgentRuntimeWire.RunResult(runId, true, "answer"), createdAt = 2L,
        )
        fun importAndOpen() {
            runBlocking { AgentRunArchiveStore.add(context, archived) }
            val opened = scope.async { state.openAssistantConversation(key) }
            awaitCondition { opened.isCompleted }
            assertTrue(runBlocking { opened.await() })
            awaitLoaded(state, previous)
        }
        importAndOpen()
        val firstImport = state.homeState.messages.map { it.id }
        assertTrue("$previous-0" in firstImport)
        assertTrue("user-$runId" in firstImport)
        importAndOpen()
        assertEquals(firstImport, state.homeState.messages.map { it.id })
        assertTrue(runBlocking { AgentRunArchiveStore.list(context) }.isEmpty())
        assertFalse(state.conversationPaneState.conversations.any { it.id == current })
    }

    @Test
    fun openingVoiceArchiveWithBothStoredIdsKeepsBothHistories() {
        val previous = "assistant-fa2945f5951c8f096f360631"
        val current = "assistant-7d15208d748ede63288bbe24"
        seed(previous to conversation(previous, 1), current to conversation(current, 2))
        val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
        val opened = scope.async { state.openAssistantConversation("voice-conversation") }
        awaitCondition { opened.isCompleted }
        assertTrue(runBlocking { opened.await() })
        awaitLoaded(state, current)
        assertEquals(listOf("$current-0", "$current-1"), state.homeState.messages.map { it.id })
        state.selectConversation(previous)
        awaitLoaded(state, previous)
        assertEquals(listOf("$previous-0"), state.homeState.messages.map { it.id })
    }

    private fun AgentAppState.registerRunForTest(runId: String, conversationId: String) {
        check(runStoreForTest().register(runId, conversationId))
        AgentAppState::class.java.getDeclaredMethod("setConversationStreaming", String::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(this, runId, true)
    }

    private fun AgentAppState.completeRunForTest(runId: String, content: String) {
        val result = AgentRuntimeWire.RunResult(
            runId, true, content,
            transcript = listOf(ConversationMessage(role = "assistant", content = content)),
        )
        AgentAppState::class.java.getDeclaredMethod("applyRunResult", String::class.java,
            AgentRuntimeWire.RunResult::class.java, Boolean::class.javaPrimitiveType,
            AgentAppState::class.java.declaredClasses.single { it.simpleName == "ChatTitleInput" })
            .apply { isAccessible = true }.invoke(this, runId, result, false, null)
    }

    private fun installFixtureModel() = runBlocking {
        ProviderRepository.addProvider(io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting(
            id = "fixture-preparation", name = "Fixture", baseUrl = "http://127.0.0.1:1", apiKey = "fixture",
            models = listOf(io.github.mangi.nexo.data.model.Model(id = "fixture-pinned", modelId = "fixture", displayName = "Fixture"))))
    }

    private fun awaitFixtureModel(state: AgentAppState) = awaitCondition {
        state.modelPickerState.providerGroups.any { group -> group.models.any { it.id == "fixture-pinned" && it.canSelect } }
    }

    private fun conversation(id: String, count: Int = 3): AgentChatHomeUiState {
        val messages = (0 until count).map { index -> UserMessageUi("$id-$index", "$id-message-$index-end") }
        val history = messages.map { message ->
            ConversationMessage(role = "user", content = message.content, messageId = message.id)
        }
        return AgentChatHomeUiState(
            messages = messages, history = history, journal = history,
            input = "", isStreaming = false, thinkingEnabled = false,
        )
    }

    private fun seed(vararg conversations: Pair<String, AgentChatHomeUiState>) = runBlocking {
        val states = linkedMapOf(*conversations)
        AgentConversationStore.save(
            context, states.keys.first(), states,
            states.keys.associateWith { it },
            states.keys.associateWith { 1L },
        )
    }

    private fun awaitLoaded(state: AgentAppState, id: String) {
        awaitCondition {
            state.conversationPaneState.selectedConversationId == id &&
                state.homeState.isConversationLoaded && !state.isLoadingConversation
        }
        assertFalse(state.conversationLoadFailed)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            Thread.sleep(1)
        }
        assertTrue("异步会话操作未在限定时间内完成", condition())
    }
}
