package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.agent.runtime.AgentConversationIdentity.storedArchiveConversationIds
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.nexo.agent.runtime.AgentRunArchiveStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.NexoBackupOptions
import io.github.mangi.nexo.data.repository.NexoBackupProgress
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.ConversationFolderUi
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.mangi.nexo.ui.model.contentMatches
import io.github.mangi.nexo.application.conversation.ChatConversationSearch
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

internal data class ConversationSearchArchiveUiState(
    val searchQuery: String = "",
    val archiveViewOpen: Boolean = false,
    val activeCount: Int = 0,
    val archivedCount: Int = 0,
)

/**
 * Narrow StateFlow store owning sidebar summary projection, active/archived partitioning,
 * full-text search across loaded & persisted conversations, external archive imports,
 * Markdown export, and backup export/import coordination.
 */
internal class ConversationSearchArchiveStore(
    private val scope: CoroutineScope,
    initialSelectedConversationId: String?,
    private val defaultThinkingEnabled: Boolean,
    private val gateway: SearchArchiveGateway,
    private val projectSummaries: ((SystemNoticeCode) -> String) -> List<ConversationSummaryUi>,
    private val readConversationsById: () -> Map<String, AgentChatHomeUiState>,
    private val readSelectedConversationId: () -> String?,
    private val readConversationTitles: () -> Map<String, String>,
    private val readSidebarFolders: () -> List<ConversationFolderUi>,
    private val readLoadMutex: () -> Mutex,
    private val readPersister: () -> ConversationSnapshotPersister,
    private val selectConversation: (String) -> Unit,
    private val withLoadedConversations: suspend (Set<String>, suspend () -> Boolean) -> Boolean,
    private val updateConversation: (String, AgentChatHomeUiState, Boolean) -> Unit,
    private val putConversationTitle: (String, String) -> Unit,
    private val putUpdatedAt: (String, Long) -> Unit,
    private val persistConversations: () -> Deferred<Boolean>,
    private val reloadAfterBackup: suspend () -> Unit,
    private val isLocallyBusy: () -> Boolean,
    private val activeRunIdForConversation: (String) -> String?,
    private val registerReplayRun: (String, String) -> Boolean,
    private val applyRunEvent: (String, AgentEvent) -> Unit,
    private val applyRunResult: (String, AgentRuntimeWire.RunResult) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val mainImmediateDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private var activeSummaries = emptyList<ConversationSummaryUi>()
    private var archivedSummaries = emptyList<ConversationSummaryUi>()

    private val initialPane = ConversationPaneUiState(
        conversations = emptyList(),
        selectedConversationId = initialSelectedConversationId,
        searchQuery = "",
    )
    private val _paneState = MutableStateFlow(initialPane)
    val paneState: StateFlow<ConversationPaneUiState> = _paneState.asStateFlow()

    var conversationPaneState by mutableStateOf(initialPane)
        private set

    private val _archiveState = MutableStateFlow(ConversationSearchArchiveUiState())
    val archiveState: StateFlow<ConversationSearchArchiveUiState> = _archiveState.asStateFlow()

    private val conversationSearch = ChatConversationSearch(
        scope = scope,
        currentText = { conversationPaneState.searchQuery },
        onMatchesChanged = ::publishConversationSearch,
        searchPersisted = { query ->
            gateway.searchPersisted(
                query,
                SystemNoticeCode.entries.filter { noticeText(it).contains(query, ignoreCase = true) },
            )
        },
        searchLoaded = ::searchLoadedConversationContent,
        onPersistedError = { failure ->
            AndroidAgentLogger.warn("Agent conversation search failed: type=${failure.safeLogType()}")
        },
    )

    fun noticeText(code: SystemNoticeCode): String = gateway.noticeText(code)

    fun updateSearchQuery(query: String) {
        updatePaneState(conversationPaneState.copy(searchQuery = query))
        conversationSearch.submit(query, readConversationsById())
    }

    fun setConversationArchiveViewOpen(open: Boolean) {
        if (open) updateSearchQuery("")
        updatePaneState(conversationPaneState.copy(archiveViewOpen = open))
    }

    fun setSelectedConversationId(conversationId: String?) {
        if (conversationPaneState.selectedConversationId == conversationId) return
        updatePaneState(conversationPaneState.copy(selectedConversationId = conversationId))
    }

    fun resetForBackup(selectedConversationId: String?) {
        conversationSearch.clear()
        updatePaneState(
            conversationPaneState.copy(
                selectedConversationId = selectedConversationId,
                searchQuery = "",
            ),
        )
    }

    fun refreshConversationSummaries() {
        val summaries = projectSummaries(::noticeText)
        activeSummaries = summaries.filterNot(ConversationSummaryUi::isArchived)
        archivedSummaries = summaries.filter(ConversationSummaryUi::isArchived)
            .sortedByDescending(ConversationSummaryUi::updatedAtMillis)
        publishConversationSearch()
        conversationSearch.refreshLoaded(readConversationsById())
    }

    fun publishConversationSearch() {
        fun filter(rows: List<ConversationSummaryUi>): List<ConversationSummaryUi> =
            conversationSearch.filter(rows, ConversationSummaryUi::id, ConversationSummaryUi::title, ConversationSummaryUi::preview)

        updatePaneState(
            conversationPaneState.copy(
                selectedConversationId = readSelectedConversationId(),
                conversations = filter(activeSummaries),
                unfilteredConversations = activeSummaries,
                archivedConversations = filter(archivedSummaries),
                folders = readSidebarFolders(),
            ),
        )
    }

    private suspend fun searchLoadedConversationContent(
        query: String,
        snapshot: Map<String, AgentChatHomeUiState>,
    ): Set<String> {
        val notices = SystemNoticeCode.entries.associateWith(::noticeText)
        return withContext(defaultDispatcher) {
            val searchContext = coroutineContext
            buildSet {
                snapshot.forEach { (id, state) ->
                    searchContext.ensureActive()
                    if (state.contentMatches(query, notices::getValue, searchContext::ensureActive)) add(id)
                }
            }
        }
    }

    fun archiveConversation(conversationId: String) {
        if (conversationId !in readConversationsById()) return
        scope.launch(ioDispatcher) { gateway.archiveConversation(conversationId) }
    }

    fun restoreConversation(conversationId: String) {
        if (conversationId !in readConversationsById()) return
        scope.launch(ioDispatcher) { gateway.restoreConversation(conversationId) }
    }

    suspend fun importArchivedExternalRuns() {
        val archivedRuns = withContext(ioDispatcher) { gateway.listArchivedExternalRuns() }
        if (archivedRuns.isEmpty()) return

        for (archivedRun in archivedRuns) {
            val payload = AgentExternalArchivePayload.from(archivedRun.handoff.payload) ?: continue
            // 每次独立归档的自动任务结果只在用户点开通知/手动查看时按需导入，不自动进入会话列表。
            if (isIsolatedScheduledArchive(archivedRun, payload)) continue
            val candidateIds = storedArchiveConversationIds(archivedRun.handoff.source, payload.conversationKey)
            val saved = withLoadedConversations(candidateIds.toSet()) {
                val importedRunId = withContext(mainDispatcher) {
                    importExternalRun(archivedRun, payload, candidateIds).also { refreshConversationSummaries() }
                } ?: return@withLoadedConversations true
                if (!withContext(mainDispatcher) { persistConversations() }.await()) return@withLoadedConversations false
                gateway.removeArchivedExternalRun(importedRunId)
                true
            }
            if (!saved) break
        }
    }

    suspend fun openAssistantConversation(conversationKey: String): Boolean =
        openArchivedConversation(AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE, conversationKey)

    /** 打开外部入口按 [source] 与 [conversationKey] 归档的会话；先导入尚未入库的归档结果。 */
    suspend fun openArchivedConversation(source: String, conversationKey: String): Boolean {
        if (source.isBlank() || conversationKey.isBlank()) return false
        importArchivedExternalRunByKey(source, conversationKey)
        importArchivedExternalRuns()
        return withContext(mainImmediateDispatcher) {
            val conversations = readConversationsById()
            val conversationId = storedArchiveConversationIds(source, conversationKey)
                .firstOrNull(conversations::containsKey) ?: return@withContext false
            selectConversation(conversationId)
            true
        }
    }

    private fun isIsolatedScheduledArchive(
        archivedRun: AgentRunArchiveStore.ArchivedRun,
        payload: AgentExternalArchivePayload,
    ): Boolean {
        if (archivedRun.handoff.source != AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE) return false
        val context = io.github.mangi.nexo.fork.tasks.ScheduledTaskRunContext.fromAdapterPayload(payload.adapterPayload)
        val mode = context?.sessionMode ?: io.github.mangi.nexo.fork.tasks.AutomationSessionMode.ISOLATED
        return mode == io.github.mangi.nexo.fork.tasks.AutomationSessionMode.ISOLATED
    }

    /** 按归档键精确导入一条外部归档（用于隔离归档的按需打开）。 */
    private suspend fun importArchivedExternalRunByKey(source: String, conversationKey: String) {
        val archivedRuns = withContext(ioDispatcher) { gateway.listArchivedExternalRuns() }
        if (archivedRuns.isEmpty()) return
        val archivedRun = archivedRuns.firstOrNull { archivedRun ->
            archivedRun.handoff.source == source &&
                AgentExternalArchivePayload.from(archivedRun.handoff.payload)?.conversationKey == conversationKey
        } ?: return
        val payload = AgentExternalArchivePayload.from(archivedRun.handoff.payload) ?: return
        val candidateIds = storedArchiveConversationIds(source, conversationKey)
        withLoadedConversations(candidateIds.toSet()) {
            val importedRunId = withContext(mainDispatcher) {
                importExternalRun(archivedRun, payload, candidateIds).also { refreshConversationSummaries() }
            } ?: return@withLoadedConversations true
            if (!withContext(mainDispatcher) { persistConversations() }.await()) return@withLoadedConversations false
            gateway.removeArchivedExternalRun(importedRunId)
            true
        }
    }

    internal fun importExternalRun(
        archivedRun: AgentRunArchiveStore.ArchivedRun,
        payload: AgentExternalArchivePayload,
        candidateIds: List<String>,
    ): String? {
        val runId = archivedRun.result.runId.ifBlank { archivedRun.handoff.id }
        if (runId.isBlank()) return null
        val conversations = readConversationsById()
        for (id in candidateIds) {
            val state = conversations[id] ?: continue
            if (AgentRuntimeHistoryReducer.wasApplied(state, runId) || state.messages.any {
                    it is AgentMessageUi && !it.isStreaming &&
                        (it.id == "assistant-$runId" || it.id.startsWith("assistant-$runId-"))
                }
            ) return runId
        }
        val conversationId = candidateIds.firstOrNull(conversations::containsKey) ?: candidateIds.first()
        val archivedEffort = payload.reasoningEffort
            ?: payload.thinkingEnabled?.let(ReasoningEffort::fromLegacy)
            ?: ReasoningEffort.fromLegacy(defaultThinkingEnabled)
        val existingState = conversations[conversationId] ?: emptyChatState(
            archivedEffort.enablesReasoning,
        ).copy(reasoningEffort = archivedEffort)
        if (readConversationTitles()[conversationId].isNullOrBlank()) {
            putConversationTitle(conversationId, payload.title)
        }
        if (activeRunIdForConversation(conversationId) != null || !registerReplayRun(runId, conversationId)) return null
        updateConversation(
            conversationId,
            existingState.copy(
                input = "",
                isStreaming = true,
                thinkingEnabled = archivedEffort.enablesReasoning,
                reasoningEffort = archivedEffort,
                pendingImages = emptyList(),
                messages = existingState.messages +
                    UserMessageUi(
                        id = "user-$runId",
                        content = payload.userText,
                        images = archivedRun.userImagePreviews,
                    ) +
                    AgentMessageUi(
                        id = "assistant-$runId",
                        content = "",
                        isStreaming = true,
                        renderMarkdown = false,
                    ),
            ),
            true,
        )
        archivedRun.events.forEach { event -> applyRunEvent(runId, event) }
        payload.supplements.forEach { supplement ->
            applyRunEvent(runId, AgentEvent.UserSupplementReceived(supplement.index, supplement.text, supplement.queueId))
        }
        applyRunResult(runId, archivedRun.result)
        putUpdatedAt(conversationId, archivedRun.createdAt)
        return runId
    }

    suspend fun exportConversationMarkdown(conversationId: String): String? {
        if (conversationId !in readConversationsById()) return null
        if (!persistConversations().await()) error(gateway.persistenceFailedMessage())
        val title = readConversationTitles()[conversationId]?.takeIf { it.isNotBlank() }
            ?: gateway.unnamedTitle()
        return withContext(ioDispatcher) {
            ConversationMarkdownExporter.export(
                title = title,
                messages = gateway.loadAllMessages(conversationId),
                labels = gateway.exportLabels(::noticeText),
            )
        }
    }

    suspend fun exportBackup(
        output: OutputStream,
        password: String? = null,
        onProgress: (NexoBackupProgress) -> Unit = {},
        options: NexoBackupOptions = NexoBackupOptions(),
    ): NexoBackupSummary = gateway.exportBackup(
        output = output,
        password = password,
        onProgress = onProgress,
        options = options,
        isLocallyBusy = { withContext(mainImmediateDispatcher) { isLocallyBusy() } },
        awaitPendingSaves = { readPersister().awaitPending() },
    )

    suspend fun importBackup(
        input: InputStream,
        password: String? = null,
        onPhase: (String) -> Unit = {},
    ): NexoBackupSummary = gateway.importBackup(
        input = input,
        password = password,
        onPhase = onPhase,
        isLocallyBusy = { withContext(mainImmediateDispatcher) { isLocallyBusy() } },
        pauseForRestore = { readPersister().pauseForRestore() },
        resumeAfterRestore = { readPersister().resumeAfterRestore() },
        loadMutex = readLoadMutex(),
        reloadAfterBackup = reloadAfterBackup,
        persistFallback = { persistConversations() },
    )

    suspend fun importEtaBackup(input: InputStream, password: String? = null, onPhase: (String) -> Unit = {}): NexoBackupSummary = gateway.importEtaBackup(
        input = input, password = password, onPhase = onPhase,
        isLocallyBusy = { withContext(mainImmediateDispatcher) { isLocallyBusy() } },
        pauseForRestore = { readPersister().pauseForRestore() },
        resumeAfterRestore = { readPersister().resumeAfterRestore() },
        loadMutex = readLoadMutex(), reloadAfterBackup = reloadAfterBackup,
        persistFallback = { persistConversations() },
    )
    private fun updatePaneState(next: ConversationPaneUiState) {
        conversationPaneState = next
        _paneState.value = next
        _archiveState.value = ConversationSearchArchiveUiState(
            searchQuery = next.searchQuery,
            archiveViewOpen = next.archiveViewOpen,
            activeCount = activeSummaries.size,
            archivedCount = archivedSummaries.size,
        )
    }
}
