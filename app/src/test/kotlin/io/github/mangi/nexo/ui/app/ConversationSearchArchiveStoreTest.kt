package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.runtime.AgentRunArchiveStore
import io.github.mangi.nexo.data.repository.NexoBackupOptions
import io.github.mangi.nexo.data.repository.NexoBackupProgress
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.ConversationModeUi
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.UserMessageUi
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationSearchArchiveStoreTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun activeVsArchivedPartitioningAndArchiveOpenClearsSearch() {
        val conversations = mapOf(
            "active-1" to chatWith("hello alpha"),
            "active-2" to chatWith("kotlin refactor"),
            "arch-old" to chatWith("older archived"),
            "arch-new" to chatWith("newer archived"),
        )
        val summaries = listOf(
            summary("active-1", "Alpha Chat", "hello alpha", updatedAt = 100L, archived = false),
            summary("active-2", "Refactor Plan", "kotlin refactor", updatedAt = 200L, archived = false),
            summary("arch-old", "Old Archive", "older archived", updatedAt = 50L, archived = true),
            summary("arch-new", "New Archive", "newer archived", updatedAt = 300L, archived = true),
        )
        val gateway = FakeSearchArchiveGateway()
        val store = createStore(conversations, summaries, gateway)

        store.refreshConversationSummaries()
        assertEquals(listOf("active-1", "active-2"), store.paneState.value.conversations.map { it.id })
        assertEquals(listOf("arch-new", "arch-old"), store.paneState.value.archivedConversations.map { it.id })
        assertEquals(2, store.archiveState.value.activeCount)
        assertEquals(2, store.archiveState.value.archivedCount)

        // Filter matches title/preview and updates both StateFlow and Compose snapshot.
        store.updateSearchQuery("Refactor")
        assertEquals("Refactor", store.archiveState.value.searchQuery)
        assertEquals(listOf("active-2"), store.paneState.value.conversations.map { it.id })
        assertEquals(listOf("active-2"), store.conversationPaneState.conversations.map { it.id })

        // Opening archive view clears the search query and restores full lists.
        store.setConversationArchiveViewOpen(true)
        assertTrue(store.archiveState.value.archiveViewOpen)
        assertEquals("", store.archiveState.value.searchQuery)
        assertEquals("", store.paneState.value.searchQuery)
        assertEquals(listOf("active-1", "active-2"), store.paneState.value.conversations.map { it.id })
    }

    @Test
    fun fullTextSearchMatchesLoadedBodyContentAndPersistedResults() = runBlocking {
        val conversations = mapOf(
            "c1" to AgentChatHomeUiState(
                messages = listOf(
                    UserMessageUi("u1", "deeply nested secret token XYZ-99"),
                    AgentMessageUi("a1", "short reply"),
                ),
                input = "",
                isStreaming = false,
                thinkingEnabled = false,
            ),
            "c2" to chatWith("ordinary message"),
        )
        val summaries = listOf(
            summary("c1", "Chat One", "short reply", updatedAt = 10L, archived = false),
            summary("c2", "Chat Two", "ordinary message", updatedAt = 20L, archived = false),
        )
        val gateway = FakeSearchArchiveGateway(persistedMatches = mapOf("persisted-only" to setOf("c2")))
        val store = createStore(conversations, summaries, gateway)
        store.refreshConversationSummaries()

        store.updateSearchQuery("XYZ-99")
        awaitCondition { store.paneState.value.conversations.map { it.id } == listOf("c1") }

        store.updateSearchQuery("persisted-only")
        awaitCondition { store.paneState.value.conversations.map { it.id } == listOf("c2") }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(15)
        }
        assertTrue("Condition did not settle within ${timeoutMs}ms", predicate())
    }

    @Test
    fun markdownExportGuardsMissingConversationAndPersistenceFailure() = runBlocking {
        val conversations = mapOf("c1" to chatWith("Export body"))
        val gateway = FakeSearchArchiveGateway(
            messagesByConversation = mapOf(
                "c1" to listOf(
                    UserMessageUi("u1", "Question text"),
                    AgentMessageUi("a1", "Answer text"),
                ),
            ),
        )
        var persistResult = true
        val store = createStore(
            conversations = conversations,
            summaries = listOf(summary("c1", "Export Title", "Export body", updatedAt = 1L, archived = false)),
            gateway = gateway,
            titles = mapOf("c1" to "Export Title"),
            persistConversations = { CompletableDeferred(persistResult) },
        )

        // Missing conversation returns null without throwing.
        assertNull(store.exportConversationMarkdown("missing"))

        // Failed persistence throws explicit error.
        persistResult = false
        val failure = runCatching { store.exportConversationMarkdown("c1") }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("persist failed", failure?.message)

        // Successful persistence exports formatted markdown.
        persistResult = true
        val markdown = store.exportConversationMarkdown("c1")
        assertFalse(markdown.isNullOrBlank())
        assertTrue(markdown!!.contains("Export Title"))
        assertTrue(markdown.contains("Question text"))
        assertTrue(markdown.contains("Answer text"))
    }

    private fun createStore(
        conversations: Map<String, AgentChatHomeUiState>,
        summaries: List<ConversationSummaryUi>,
        gateway: FakeSearchArchiveGateway,
        titles: Map<String, String> = emptyMap(),
        persistConversations: () -> Deferred<Boolean> = { CompletableDeferred(true) },
    ): ConversationSearchArchiveStore = ConversationSearchArchiveStore(
        scope = scope,
        initialSelectedConversationId = conversations.keys.firstOrNull(),
        defaultThinkingEnabled = false,
        gateway = gateway,
        projectSummaries = { summaries },
        readConversationsById = { conversations },
        readSelectedConversationId = { conversations.keys.firstOrNull() },
        readConversationTitles = { titles },
        readSidebarFolders = { emptyList() },
        readLoadMutex = { Mutex() },
        readPersister = { error("not needed in pure search test") },
        selectConversation = {},
        withLoadedConversations = { _, block -> block() },
        updateConversation = { _, _, _ -> },
        putConversationTitle = { _, _ -> },
        putUpdatedAt = { _, _ -> },
        persistConversations = persistConversations,
        reloadAfterBackup = {},
        isLocallyBusy = { false },
        activeRunIdForConversation = { null },
        registerReplayRun = { _, _ -> true },
        applyRunEvent = { _, _ -> },
        applyRunResult = { _, _ -> },
        ioDispatcher = Dispatchers.Unconfined,
        defaultDispatcher = Dispatchers.Unconfined,
        mainDispatcher = Dispatchers.Unconfined,
        mainImmediateDispatcher = Dispatchers.Unconfined,
    )

    private fun chatWith(text: String) = AgentChatHomeUiState(
        messages = listOf(UserMessageUi("u-$text", text)),
        input = "",
        isStreaming = false,
        thinkingEnabled = false,
    )

    private fun summary(id: String, title: String, preview: String, updatedAt: Long, archived: Boolean) =
        ConversationSummaryUi(
            id = id,
            title = title,
            preview = preview,
            timeLabel = "now",
            updatedAtMillis = updatedAt,
            mode = ConversationModeUi.Chat,
            isArchived = archived,
        )

    private class FakeSearchArchiveGateway(
        private val persistedMatches: Map<String, Set<String>> = emptyMap(),
        private val messagesByConversation: Map<String, List<AgentChatMessageUi>> = emptyMap(),
    ) : SearchArchiveGateway {
        override suspend fun searchPersisted(query: String, matchingNoticeCodes: List<SystemNoticeCode>): Set<String> =
            persistedMatches[query].orEmpty()
        override suspend fun archiveConversation(conversationId: String) = Unit
        override suspend fun restoreConversation(conversationId: String) = Unit
        override suspend fun listArchivedExternalRuns(): List<AgentRunArchiveStore.ArchivedRun> = emptyList()
        override suspend fun removeArchivedExternalRun(runId: String) = Unit
        override suspend fun loadAllMessages(conversationId: String): List<AgentChatMessageUi> =
            messagesByConversation[conversationId].orEmpty()
        override fun noticeText(code: SystemNoticeCode): String = code.name
        override fun unnamedTitle(): String = "Unnamed"
        override fun persistenceFailedMessage(): String = "persist failed"
        override fun exportLabels(noticeText: (SystemNoticeCode) -> String) = ConversationMarkdownExporter.Labels(
            user = "User",
            assistant = "Assistant",
            thinking = "Thinking",
            toolLineFormat = "%s (%s)",
            toolsLineFormat = "Tools: %s",
            argumentsFormat = "Args: %s",
            resultFormat = "Result: %s",
            imagesFormat = "Images: %d",
            toolStatusRunning = "running",
            toolStatusSuccess = "ok",
            toolStatusFailed = "fail",
            toolStatusUnknown = "unknown",
            noticeStopped = "stopped",
            noticeEmptyResult = "empty",
            noticeModelRetry = "retry",
            noticeRuntimeFailed = "failed",
            noticeInterrupted = "interrupted",
            noticeApprovalWaiting = "waiting for approval",
        )
        override suspend fun exportBackup(
            output: OutputStream,
            password: String?,
            onProgress: (NexoBackupProgress) -> Unit,
            options: NexoBackupOptions,
            isLocallyBusy: suspend () -> Boolean,
            awaitPendingSaves: suspend () -> Unit,
        ): NexoBackupSummary = error("unused")
        override suspend fun importEtaBackup(
            input: InputStream,
            password: String?,
            onPhase: (String) -> Unit,
            isLocallyBusy: suspend () -> Boolean,
            pauseForRestore: () -> Job?,
            resumeAfterRestore: () -> Unit,
            loadMutex: Mutex,
            reloadAfterBackup: suspend () -> Unit,
            persistFallback: suspend () -> Unit,
        ): NexoBackupSummary = error("unused")
        override suspend fun importBackup(
            input: InputStream,
            password: String?,
            onPhase: (String) -> Unit,
            isLocallyBusy: suspend () -> Boolean,
            pauseForRestore: () -> Job?,
            resumeAfterRestore: () -> Unit,
            loadMutex: Mutex,
            reloadAfterBackup: suspend () -> Unit,
            persistFallback: suspend () -> Unit,
        ): NexoBackupSummary = error("unused")
    }
}
