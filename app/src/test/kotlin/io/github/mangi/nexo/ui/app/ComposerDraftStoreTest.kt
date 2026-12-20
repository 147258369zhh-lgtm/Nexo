package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import io.github.mangi.nexo.agent.prompt.PromptPresetResources
import io.github.mangi.nexo.agent.prompt.PromptScopeBinding
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.application.prompt.PreparedPromptPreset
import io.github.mangi.nexo.data.repository.DraftPreset
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.ConversationDraft
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.MessageEditUiState
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.mangi.nexo.ui.model.QueuedMessageUi
import io.github.zhh_lgtm.nexo.ui.chat.ChatAttachmentIntake
import io.github.zhh_lgtm.nexo.run.ChatSubmissionDelivery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerDraftStoreTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun presetOnlyDraftBindsRealNewConversationAndRejectsStaleResults() {
        val fixture = Fixture(null, emptyChatState(false))
        val draft = ConversationDraft("", preset = DraftPreset("weekly", "每周周报", 11L, WorkflowMode.PLAN))
        val key = ConversationSubject.chat(null)
        fixture.gateway.activeDraftBySubject[key] = draft
        val accepted = mutableListOf<Boolean>()
        fixture.gateway.prepareGate = CompletableDeferred()
        fixture.store.submitComposerMessage("", false) { accepted += it }
        assertTrue(fixture.launched.isEmpty())
        fixture.gateway.activeDraftBySubject[key] = draft.copy(text = "新内容")
        fixture.gateway.prepareGate.complete(Unit)
        assertEquals(listOf(false), accepted)
        assertTrue(fixture.launched.isEmpty())
        fixture.gateway.activeDraftBySubject[key] = draft
        fixture.store.submitComposerMessage("", false) { accepted += it }
        assertEquals(listOf(false, true), accepted)
        assertEquals("按周整理", fixture.launched.single().prompt)
        assertEquals(WorkflowMode.PLAN, fixture.launched.single().state.workflowMode)
        assertEquals(WorkflowMode.CHAT, fixture.home.workflowMode)
        assertEquals(PromptTarget.conversation(requireNotNull(fixture.selectedId)), fixture.gateway.bound?.target)
        assertEquals("weekly", fixture.gateway.bound?.templateId)
    }

    @Test
    fun failedLaunchRollsBackOnlyTheAppliedPreset() {
        val fixture = Fixture("existing", emptyChatState(false))
        fixture.acceptLaunch = false
        val key = ConversationSubject.chat("existing")
        val draft = ConversationDraft("重点华东", preset = DraftPreset("weekly", "周报", 11L))
        fixture.gateway.activeDraftBySubject[key] = draft
        var result: Boolean? = null
        fixture.store.submitComposerMessage(draft.text, false) { result = it }
        assertEquals(false, result)
        assertTrue(fixture.launched.single().prompt.endsWith("重点华东"))
        assertNull(fixture.gateway.bound)
        assertEquals(draft, fixture.gateway.activeDraftBySubject[key])
    }

    @Test
    fun firstPreallocatedDraftBindsDefaultAndRollsBackOnFailure() {
        val image = PendingImageUi("img", "content://1", "content://1", "image/png")
        val fixture = Fixture("draft-first", emptyChatState(false).copy(pendingImages = listOf(image)))
        fixture.acceptLaunch = false
        var result: Boolean? = null
        fixture.store.submitComposerMessage("hello", false) { result = it }
        assertEquals(false, result)
        assertEquals("draft-first", fixture.selectedId)
        assertEquals(listOf(image), fixture.home.pendingImages)
        assertNull(fixture.gateway.bound)
        assertEquals(1, fixture.gateway.defaultBindCalls)
        assertTrue(fixture.titles.isEmpty())

        fixture.acceptLaunch = true
        fixture.store.submitComposerMessage("hello", false) { result = it }
        assertEquals(true, result)
        assertEquals(PromptTarget.conversation("draft-first"), fixture.gateway.bound?.target)
    }

    @Test
    fun firstDraftFailurePreservesExplicitPromptBinding() {
        val fixture = Fixture("draft-first", emptyChatState(false))
        val explicit = PromptScopeBinding("explicit", PromptTarget.conversation("draft-first"))
        fixture.gateway.bound = explicit
        fixture.acceptLaunch = false
        fixture.store.submitComposerMessage("hello", false) { }
        assertEquals(explicit, fixture.gateway.bound)
    }

    @Test
    fun firstDraftRequiresEmptyHistoryAndNoEarlierMessages() {
        val state = emptyChatState(false)
        assertTrue(isFirstOrdinaryDraft("draft-first", state))
        assertFalse(isFirstOrdinaryDraft("existing", state))
        assertFalse(isFirstOrdinaryDraft("draft-first", state.copy(hasEarlierMessages = true)))
    }

    @Test
    fun consumeInputSyncClearsOnlyExactMatchingVersionAndText() {
        val fixture = Fixture(
            selectedId = "conv-1",
            initialHome = AgentChatHomeUiState(
                messages = emptyList(),
                input = "shared text",
                inputSyncVersion = 4,
                isStreaming = false,
                thinkingEnabled = false,
            ),
        )
        fixture.store.consumeInputSync("other", 4, "shared text")
        fixture.store.consumeInputSync("conv-1", 3, "shared text")
        fixture.store.consumeInputSync("conv-1", 4, "different")
        assertEquals("shared text", fixture.home.input)
        assertEquals("shared text", fixture.store.state.value.inputText)

        fixture.store.consumeInputSync("conv-1", 4, "shared text")
        assertEquals("", fixture.home.input)
        assertEquals("", fixture.store.state.value.inputText)
    }

    @Test
    fun queueEnqueueSteerRecallRemoveAndSupplementReceiptSettlement() {
        val fixture = Fixture(
            selectedId = "conv-1",
            initialHome = AgentChatHomeUiState(
                messages = emptyList(),
                input = "",
                isStreaming = true,
                thinkingEnabled = false,
            ),
            activeRunByConversation = mutableMapOf("conv-1" to "run-1"),
        )
        // Enqueue while streaming holds commit until persistence completes.
        val commitGate = CompletableDeferred<Boolean>()
        fixture.nextPersistDeferred = commitGate
        var settledReceipt: Boolean? = null
        fixture.store.submitComposerMessage("follow up", interrupt = true) { settledReceipt = it }

        assertEquals(1, fixture.home.queuedMessages.size)
        val queued = fixture.home.queuedMessages.single()
        assertEquals("follow up", queued.content)
        assertTrue(queued.immediateInterrupt)
        assertTrue(fixture.store.state.value.hasPendingQueueCommit)
        assertNull(settledReceipt)

        // Complete persistence -> triggers supplement send and clears pending commit.
        commitGate.complete(true)
        assertEquals(true, settledReceipt)
        assertFalse(fixture.store.state.value.hasPendingQueueCommit)
        assertEquals(listOf("run-1" to queued.id), fixture.gateway.sentSupplements)

        // Settling supplement receipt removes accepted queued message.
        fixture.store.settleSupplementReceipt("run-1", queued.id)
        assertTrue(fixture.home.queuedMessages.isEmpty())
        assertTrue(fixture.store.state.value.queuedMessages.isEmpty())

        // Enqueue a non-interrupt message, steer it while streaming, then remove another.
        val q1 = QueuedMessageUi(id = "queue-a", content = "steer me")
        val q2 = QueuedMessageUi(id = "queue-b", content = "remove me")
        fixture.updateHome(fixture.home.copy(queuedMessages = listOf(q1, q2)))
        val steerSaveGate = CompletableDeferred<Boolean>()
        fixture.nextPersistDeferred = steerSaveGate

        fixture.store.steerQueuedMessage("queue-a")
        // Before save completes, queue-a is promoted to immediateInterrupt.
        assertTrue(fixture.home.queuedMessages.first { it.id == "queue-a" }.immediateInterrupt)
        // Once save completes, supplement is sent and accepted item is removed from the queue.
        steerSaveGate.complete(true)
        assertTrue(fixture.gateway.sentSupplements.any { it.second == "queue-a" })
        assertFalse(fixture.home.queuedMessages.any { it.id == "queue-a" })

        fixture.nextPersistDeferred = CompletableDeferred(true)
        fixture.store.removeQueuedMessage("queue-b")
        assertFalse(fixture.home.queuedMessages.any { it.id == "queue-b" })

        // Recall queued message restores draft & removes queue item after save completes.
        val q3 = QueuedMessageUi(id = "queue-c", content = "recalled text")
        fixture.updateHome(fixture.home.copy(isStreaming = false, queuedMessages = listOf(q3)))
        fixture.store.recallQueuedMessage("queue-c", currentDraftText = "existing")
        assertTrue(fixture.home.queuedMessages.none { it.id == "queue-c" })
        assertTrue(fixture.gateway.savedRecalledDrafts.last().text.contains("recalled text"))
    }

    @Test
    fun attachmentDraftGatingAndSharedContentReuseRules() = runBlocking {
        val fixture = Fixture(
            selectedId = "conv-1",
            initialHome = AgentChatHomeUiState(
                messages = emptyList(),
                input = "",
                isStreaming = false,
                thinkingEnabled = false,
            ),
        )
        // Without an active restored editor draft, incoming share opens a new conversation.
        fixture.store.acceptSharedContent(IncomingShareRequest(text = "share 1"))
        assertEquals(1, fixture.createConversationCalls)
        assertEquals("share 1", fixture.home.input)
        assertEquals(1, fixture.home.inputSyncVersion)

        // With an active restored editor draft on an empty idle chat, share reuses current conversation.
        fixture.selectedId = "conv-2"
        fixture.updateHome(
            AgentChatHomeUiState(
                messages = emptyList(),
                input = "",
                isStreaming = false,
                thinkingEnabled = false,
            ),
        )
        fixture.gateway.activeDraftBySubject[ConversationSubject.chat("conv-2")] = ConversationDraft("typed")
        fixture.store.acceptSharedContent(IncomingShareRequest(text = "share 2"))
        assertEquals(1, fixture.createConversationCalls)
        assertEquals("typed\nshare 2", fixture.home.input)

        // Plugin draft insertion & reading gate on selectedConversationId and active edit state.
        assertFalse(fixture.store.insertPluginDraft("wrong-id", "snippet"))
        assertTrue(fixture.store.insertPluginDraft("conv-2", "snippet", "p.id", "req-1"))
        assertEquals("typedsnippet", fixture.store.pluginDraft("conv-2"))

        fixture.updateHome(
            fixture.home.copy(
                messageEdit = MessageEditUiState("m1", "", emptyList(), emptyList(), hasLaterTurns = false),
            ),
        )
        assertFalse(fixture.store.insertPluginDraft("conv-2", "blocked"))
        assertNull(fixture.store.pluginDraft("conv-2"))

        // Attachment draft restoration applies loaded draft into the active conversation.
        val restoredImage = PendingImageUi("img-1", "content://1", "content://1", "image/png")
        fixture.gateway.nextRestoreTransform = { it.copy(pendingImages = listOf(restoredImage)) }
        fixture.store.ensureAttachmentDraftLoaded(ConversationSubject.chat("conv-2"))
        assertEquals(listOf(restoredImage), fixture.store.state.value.pendingImages)
    }

    private inner class Fixture(
        var selectedId: String?,
        initialHome: AgentChatHomeUiState,
        val activeRunByConversation: MutableMap<String, String> = mutableMapOf(),
    ) {
        val conversations = mutableMapOf<String, AgentChatHomeUiState>().apply {
            if (selectedId != null) put(selectedId!!, initialHome)
        }
        val titles = mutableMapOf<String, String>()
        var home: AgentChatHomeUiState = initialHome
        var createConversationCalls = 0
        var nextPersistDeferred: Deferred<Boolean> = CompletableDeferred(true)
        val launched = mutableListOf<ComposerLaunchRequest>()
        var acceptLaunch = true
        val gateway = FakeComposerDraftGateway()
        val store: ComposerDraftStore = ComposerDraftStore(
            scope = scope,
            attachmentIntake = ChatAttachmentIntake(),
            readSelectedConversationId = { selectedId },
            readHomeState = { home },
            readConversation = { conversations[it] },
            readConversationTitle = { titles[it] },
            isPendingDelete = { false },
            isPendingGoalEdit = { false },
            activeRunIdForConversation = { activeRunByConversation[it] },
            isRunStopRequested = { false },
            conversationIdForRun = { runId -> activeRunByConversation.entries.firstOrNull { it.value == runId }?.key },
            ownedAutoTitleFallback = { null },
            cancelAutoTitleJob = {},
            recordAutoTitleFallback = { _, _ -> },
            invalidateAutoTitle = {},
            uniqueConversationTitle = { c, _ -> c },
            defaultConversationTitle = { req, _ -> req.take(24) },
            setSelectedConversationId = { selectedId = it },
            putConversationTitle = { id, title -> titles[id] = title },
            removeConversationTitle = { titles.remove(it) },
            updateCurrentConversation = { next, _ -> updateHome(next) },
            updateConversation = { id, next, _ ->
                conversations[id] = next
                if (selectedId == id) {
                    home = next
                    store.syncFromActiveConversation(selectedId, next)
                }
            },
            applyLoadedAttachmentDraft = { id, next ->
                if (id != null) conversations[id] = next
                if (id == selectedId) updateHome(next)
            },
            moveCurrentDraftToNewConversation = { selectedId = null },
            createConversation = {
                createConversationCalls++
                selectedId = null
                updateHome(emptyChatState(false))
            },
            cancelMessageEdit = {},
            setPaneSelectedConversationId = {},
            refreshConversationSummaries = {},
            persistConversations = { nextPersistDeferred },
            launchRun = { launched += it; acceptLaunch },
            mainImmediateDispatcher = Dispatchers.Unconfined,
        ).also { it.gateway = gateway }

        fun updateHome(next: AgentChatHomeUiState) {
            home = next
            selectedId?.let { conversations[it] = next }
            store.syncFromActiveConversation(selectedId, next)
        }
    }

    private class FakeComposerDraftGateway : ComposerDraftGateway {
        val activeDraftBySubject = mutableMapOf<ConversationSubject, ConversationDraft>()
        val sentSupplements = mutableListOf<Pair<String, String>>()
        val savedRecalledDrafts = mutableListOf<ConversationDraft>()
        var supplementOutcome = ChatSubmissionDelivery.Outcome.ACCEPTED
        var nextRestoreTransform: ((AgentChatHomeUiState) -> AgentChatHomeUiState)? = null

        override fun activeDraft(subject: ConversationSubject): ConversationDraft? = activeDraftBySubject[subject]
        override fun cachedDraft(subject: ConversationSubject, prompt: String): ConversationDraft? = null
        override suspend fun insertExternalDraft(
            subject: ConversationSubject,
            text: String,
            sourcePluginId: String?,
            sourcePluginRequestId: String?,
            stillCurrent: () -> Boolean,
        ): Boolean {
            if (!stillCurrent()) return false
            val current = activeDraftBySubject[subject]?.text.orEmpty()
            activeDraftBySubject[subject] = ConversationDraft(current + text)
            return true
        }
        override suspend fun loadPluginDraft(subject: ConversationSubject): ConversationDraft? = activeDraftBySubject[subject]
        override fun saveRecalledDraft(subject: ConversationSubject, draft: ConversationDraft): Deferred<Unit> {
            savedRecalledDrafts += draft
            activeDraftBySubject[subject] = draft
            return CompletableDeferred(Unit)
        }
        override fun saveRecalledAttachments(subject: ConversationSubject, attachments: ConversationAttachments): Deferred<Unit> =
            CompletableDeferred(Unit)
        override fun isTerminalToolsEnabled(): Boolean = true
        var defaultBindCalls = 0
        override fun bindNewConversationDefault(conversationId: String): Boolean {
            defaultBindCalls++
            if (bound == null) bound = PromptScopeBinding("default", PromptTarget.conversation(conversationId))
            return true
        }
        override fun promptBinding(conversationId: String): PromptScopeBinding? =
            bound?.takeIf { it.target == PromptTarget.conversation(conversationId) }
        var prepareGate = CompletableDeferred(Unit)
        var bound: PromptScopeBinding? = null
        override suspend fun preparePreset(preset: DraftPreset, text: String): PreparedPromptPreset {
            prepareGate.await()
            val template = PromptTemplate(id = preset.id, name = preset.name,
                preset = PromptPresetResources(requirements = "按周整理"))
            return PreparedPromptPreset(template, template.preset.request(text, null), emptyList())
        }
        override fun bindPreset(template: PromptTemplate, conversationId: String): PromptTemplateStore.SubmissionBinding {
            val next = PromptScopeBinding(template.id, PromptTarget.conversation(conversationId))
            return PromptTemplateStore.SubmissionBinding(next, bound).also { bound = next }
        }
        override fun rollbackPreset(binding: PromptTemplateStore.SubmissionBinding): Boolean {
            bound = binding.previous
            return true
        }
        override fun unbindPrompt(conversationId: String): Boolean = true
        override suspend fun sendSupplement(
            runId: String,
            content: String,
            queueId: String,
            sourcePluginIds: Set<String>,
            sourcePluginRequestIds: Set<String>,
        ): ChatSubmissionDelivery.Outcome {
            sentSupplements += runId to queueId
            return supplementOutcome
        }
        override fun showToastRes(resId: Int, long: Boolean) = Unit
        override fun showToastText(text: String, long: Boolean) = Unit
        override fun resetLoadedAttachmentDrafts() = Unit
        override fun markAttachmentDraftLoaded(subject: ConversationSubject) = Unit
        override fun forgetAttachmentDraftLoaded(subject: ConversationSubject) = Unit
        override fun clearAttachmentDraft(subject: ConversationSubject) = Unit
        override fun saveAttachmentDraftChanges(subject: ConversationSubject, before: AgentChatHomeUiState, after: AgentChatHomeUiState) = Unit
        override suspend fun deleteAttachmentDraft(subject: ConversationSubject) = Unit
        override suspend fun restoreAttachmentDraft(
            subject: ConversationSubject,
            readCurrent: () -> AgentChatHomeUiState?,
            apply: (AgentChatHomeUiState) -> Unit,
        ) {
            val current = readCurrent() ?: return
            val transform = nextRestoreTransform ?: return
            apply(transform(current))
        }
        override fun attachImage(uri: String) = Unit
        override fun removePendingImage(id: String) = Unit
        override fun attachFiles(uris: List<String>) = Unit
        override fun attachFolder(uri: String) = Unit
        override fun attachFilePath(path: String) = Unit
        override fun removePendingFileReference(id: String) = Unit
        override fun attachSharedUris(request: IncomingShareRequest) = Unit
    }
}
