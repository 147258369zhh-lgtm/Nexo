package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.data.db.replaceMessageSuffix
import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.agent.model.ConversationHistoryStore
import io.github.mangi.nexo.data.db.loadBranchPrefix
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.data.model.RoleplayMessageState
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMetadata
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.ConversationSearchRepository
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import io.github.mangi.nexo.core.traceStartup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray

internal object AgentConversationStore {
    fun observeBranches(context: Context) = NexoDatabase.get(context.applicationContext).conversationDao().branchesFlow()

    fun observeBranchLinks(context: Context): Flow<List<ConversationBranchLink>> =
        NexoDatabase.get(context.applicationContext).conversationDao().observeBranchLinks()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    data class Snapshot(
        val selectedConversationId: String?,
        val conversationsById: Map<String, AgentChatUiState>,
        val titles: Map<String, String>,
        val updatedAt: Map<String, Long>,
        val pinnedIds: Set<String> = emptySet(),
        /**
         * 加载后列表下标与库中 sort_index 不一致的会话。流式占位等未入库消息会在排序中留下空洞，
         * 重启后列表被压紧；增量保存按下标截断后缀，这些会话必须先整段重写一次。
         */
        val unalignedConversationIds: Set<String> = emptySet(),
        val branchDrafts: List<ConversationBranchDraft> = emptyList(),
        val deletedConversationIds: Set<String> = emptySet(),
    )

    private val saveMutex = Mutex()

    /** Startup and reload are cancellable; do not block an IO worker on a nested runBlocking. */
    suspend fun loadForUi(context: Context): Snapshot = withContext(Dispatchers.IO) {
        loadSnapshot(context.applicationContext)
    }

    suspend fun save(
        context: Context,
        selectedConversationId: String?,
        conversationsById: Map<String, AgentChatUiState>,
        titles: Map<String, String>,
        updatedAt: Map<String, Long>,
        pinnedIds: Set<String> = emptySet(),
    ) = AgentConversationPersistence().save(
        context, Snapshot(selectedConversationId, conversationsById, titles, updatedAt, pinnedIds),
    )

    internal suspend fun saveChanges(
        context: Context,
        selectedConversationId: String?,
        current: Map<String, AgentConversationPersistence.Content>,
        previous: Map<String, AgentConversationPersistence.Content>,
        branchDrafts: List<ConversationBranchDraft> = emptyList(),
        deletedConversationIds: Set<String> = emptySet(),
    ) {
        val appContext = context.applicationContext
        saveMutex.withLock {
            withContext(Dispatchers.IO) {
                var phase = "read_metadata"
                try {
                    val queuedWrites = mutableMapOf<String, String?>()
                    val attachmentDrafts by lazy { ConversationAttachmentDrafts.get(appContext) }
                    for ((id, state) in current) {
                        if (state.isConversationLoaded && state.queuedMessages != previous[id]?.queuedMessages) {
                            phase = "encode_queued_messages"
                            queuedWrites[id] = ConversationQueuedMessages.encode(state.queuedMessages.map { it.toStoredMessage() }, attachmentDrafts)
                        }
                    }
                    val database = NexoDatabase.get(appContext)
                    val dao = database.conversationDao()
                    database.withTransaction {
                        dao.writeConversationSnapshot(
                            selectedConversationId, current, previous, branchDrafts, deletedConversationIds,
                            onPhase = { phase = it },
                        ) { id, state, old, createdAt ->
                            if (old == null || !state.sameMetadata(old)) {
                                phase = "encode_metadata"
                                val row = ConversationEntity(
                                    id = id, title = state.title,
                                    thinkingEnabled = state.reasoningEffort.enablesReasoning,
                                    reasoningEffort = state.reasoningEffort.wireValue,
                                    appliedRuntimeRunIdsJson = json.encodeToString(state.appliedRuntimeRunIds),
                                    roleplayJson = state.roleplay?.let { json.encodeToString(it) }.orEmpty(),
                                    revisionsJson = if (state.roleplayMessages == RoleplayMessageState()) "" else json.encodeToString(state.roleplayMessages),
                                    createdAt = createdAt ?: state.updatedAt.takeIf { it != 0L } ?: System.currentTimeMillis(),
                                    updatedAt = state.updatedAt.takeIf { it != 0L } ?: System.currentTimeMillis(),
                                    modelId = state.modelId,
                                    isPinned = state.isPinned,
                                )
                                phase = "write_metadata"
                                dao.insertConversations(listOf(row))
                            }
                            if (id in queuedWrites) {
                                phase = "write_queued_messages"
                                ConversationQueuedMessages.write(dao, id, queuedWrites[id])
                            }
                            ConversationHistoryStore.writeChanges(
                                dao, id, state.history, state.journal, old?.history, old?.journal,
                                onPhase = { phase = it },
                            )
                            if (old == null || old.messages != state.messages || old.messageStartIndex != state.messageStartIndex) {
                                dao.replaceMessageSuffix(
                                    id, state.messageStartIndex, state.messages, old?.messageStartIndex, old?.messages.orEmpty(),
                                    equivalent = { before, after, index ->
                                        before.toEntityOrNull(id, index) == after.toEntityOrNull(id, index)
                                    },
                                    encode = { message, index -> message.toEntityOrNull(id, index, appContext) },
                                    onPhase = { phase = it },
                                )
                            }
                            if (state.roleplay != null && state.roleplayMessages.revisions != old?.roleplayMessages?.revisions) {
                                val visibleIds = state.messages.mapTo(mutableSetOf()) { it.id }
                                for ((messageId, revision) in state.roleplayMessages.revisions) {
                                    if (messageId !in visibleIds && revision != old?.roleplayMessages?.revisions?.get(messageId)) {
                                        phase = "write_offscreen_revision"
                                        val updated = dao.updateMessageContent(id, messageId, revision.content)
                                        check(updated || old == null) { "Roleplay revision message missing" }
                                    }
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    AndroidAgentLogger.error(
                        "Agent conversation persistence failed: phase=$phase type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
                    )
                    throw failure
                }
            }
        }
    }

    private suspend fun loadSnapshot(context: Context): Snapshot {
        val dao = NexoDatabase.get(context).conversationDao()
        DraftRecovery.recover(context)
        val conversations = traceStartup("Nexo/conversation index") { dao.conversationIndex() }
        if (conversations.isEmpty()) {
            return Snapshot(
                selectedConversationId = null,
                conversationsById = emptyMap(),
                titles = emptyMap(),
                updatedAt = emptyMap(),
            )
        }

        val states = linkedMapOf<String, AgentChatUiState>()
        val titles = mutableMapOf<String, String>()
        val updatedAt = mutableMapOf<String, Long>()
        val pinnedIds = mutableSetOf<String>()
        dao.forEachConversationPreview(conversations) { conversation, preview, character ->
            val effort = ReasoningEffort.fromWireValue(conversation.reasoningEffort) ?: ReasoningEffort.DEFAULT
            states[conversation.id] = AgentChatUiState(
                messages = listOfNotNull(preview?.toMessageOrNull()),
                input = "", isStreaming = false, thinkingEnabled = effort.enablesReasoning,
                reasoningEffort = effort, modelId = conversation.modelId, isConversationLoaded = false,
                conversationCharacterName = character?.first, conversationCharacterAvatarPath = character?.second,
            )
            titles[conversation.id] = conversation.title.takeUnless { it == LEGACY_UNNAMED_TITLE }.orEmpty()
            updatedAt[conversation.id] = conversation.updatedAt
            if (conversation.isPinned) pinnedIds += conversation.id
        }

        val selected = dao.state()?.selectedConversationId
            ?.takeIf { it in states }
            ?: states.keys.first()
        val loaded = traceStartup("Nexo/selected conversation") { loadConversation(context, selected) }
        if (loaded != null) states[selected] = loaded.copy(
            workflowMode = GoalPlanNotepadStore.get(context).snapshot(selected).mode,
        )
        val unaligned = if (loaded != null &&
            dao.nextMessageIndex(selected) != loaded.messageStartIndex + loaded.messages.size
        ) setOf(selected) else emptySet()

        return Snapshot(
            selectedConversationId = selected,
            conversationsById = states,
            titles = titles,
            updatedAt = updatedAt,
            pinnedIds = pinnedIds,
            unalignedConversationIds = unaligned,
        )
    }

    data class MessagePage(
        val messages: List<AgentChatMessageUi>,
        val startIndex: Int,
        val hasEarlierMessages: Boolean,
    )

    suspend fun loadConversation(context: Context, conversationId: String): AgentChatUiState? = withContext(Dispatchers.IO) {
        val database = NexoDatabase.get(context.applicationContext)
        database.withTransaction {
            val dao = database.conversationDao()
            val conversation = dao.conversation(conversationId) ?: return@withTransaction null
            val page = loadMessagePage(dao, conversationId, Int.MAX_VALUE)
            val checkpoint = dao.contextCheckpointRow(conversationId)
            val (loadedHistory, journal) = traceStartup("Nexo/conversation execution history") {
                ConversationHistoryStore.load(dao, conversationId, checkpoint, MESSAGE_LOAD_PAGE_SIZE)
            }
            val state = AgentChatUiState(
                roleplay = conversation.roleplayJson.takeIf(String::isNotBlank)?.let { json.decodeFromString<RoleplayBinding>(it) },
                roleplayMessages = conversation.revisionsJson.takeIf(String::isNotBlank)?.let {
                    json.decodeFromString<RoleplayMessageState>(it)
                } ?: RoleplayMessageState(),
                // 相同内容的 checkpoint 只保存 history；journal 为空时对调用方回退到同一份历史。
                journal = journal.ifEmpty { loadedHistory },
                messages = page.messages,
                history = loadedHistory,
                queuedMessages = ConversationQueuedMessages.read(dao, conversationId, ConversationAttachmentDrafts.get(context)).map { it.toQueuedMessageUi() },
                appliedRuntimeRunIds = conversation.appliedRuntimeRunIdsJson.toStringList(),
                input = "", isStreaming = false,
                thinkingEnabled = conversation.reasoningEffortValue.enablesReasoning,
                reasoningEffort = conversation.reasoningEffortValue,
                modelId = conversation.modelId,
                messageStartIndex = page.startIndex,
                hasEarlierMessages = page.hasEarlierMessages,
            )
            RoleplayConversationReducer.decorate(state.copy(roleplayOriginalContents =
                dao.roleplayMessageContents(conversationId, RoleplayConversationReducer.requiredOriginalContentIds(state))))
        }
    }

    suspend fun loadEarlierMessages(context: Context, conversationId: String, before: Int): MessagePage =
        withContext(Dispatchers.IO) {
            val database = NexoDatabase.get(context.applicationContext)
            database.withTransaction { loadMessagePage(database.conversationDao(), conversationId, before) }
        }

    suspend fun loadRecentMessages(context: Context, conversationId: String): MessagePage =
        loadEarlierMessages(context, conversationId, Int.MAX_VALUE)

    /** Read-only navigation window; never replaces the persisted/live transcript suffix. */
    suspend fun questionWindow(context: Context, conversationId: String, messageId: String, page: Int = 0): List<AgentChatMessageUi> =
        withContext(Dispatchers.IO) {
            val database = NexoDatabase.get(context.applicationContext)
            val rows = database.withTransaction {
                database.conversationDao().questionWindowRows(conversationId, messageId, page)
            }
            // Keep JSON/content-part decoding out of Room's transaction queue, which is also
            // used to persist the ongoing run. The rows and chunks already form one snapshot.
            rows.mapNotNull { it.toMessageOrNull() }
        }

    fun shouldReleaseEarlierMessages(messageCount: Int): Boolean = messageCount > MESSAGE_LOAD_PAGE_SIZE * 3

    suspend fun loadRoleplayMessageContents(context: Context, conversationId: String, ids: Set<String>): Map<String, String> =
        withContext(Dispatchers.IO) {
            val database = NexoDatabase.get(context.applicationContext)
            database.withTransaction { database.conversationDao().roleplayMessageContents(conversationId, ids) }
        }

    private suspend fun loadMessagePage(dao: ConversationDao, conversationId: String, before: Int): MessagePage {
        val rows = dao.messagesBefore(conversationId, before, MESSAGE_LOAD_PAGE_SIZE)
        val startIndex = rows.firstOrNull()?.sortIndex ?: 0
        return MessagePage(rows.mapNotNull { it.toMessageOrNull() }, startIndex, dao.hasMessagesBefore(conversationId, startIndex))
    }

    suspend fun loadAllMessages(context: Context, conversationId: String): List<AgentChatMessageUi> =
        withContext(Dispatchers.IO) {
            val database = NexoDatabase.get(context.applicationContext)
            database.withTransaction {
                database.conversationDao().readTranscript(conversationId) { it.toMessageOrNull() }
            }
        }

    data class BranchSource(val messages: List<AgentChatMessageUi>, val positions: Map<String, Int>,
        val node: io.github.mangi.nexo.data.db.ConversationBranchEntity?,
        /** 已从第一条读到目标条，且真实库确认目标回复后没有同轮正文/工具。 */
        val verifiedPrefix: Boolean = false)

    suspend fun loadBranchSource(context: Context, id: String, messageId: String): BranchSource = withContext(Dispatchers.IO) {
        val db = NexoDatabase.get(context.applicationContext)
        db.withTransaction {
            val dao = db.conversationDao()
            val messages = mutableListOf<AgentChatMessageUi>()
            val positions = mutableMapOf<String, Int>()
            val node = dao.loadBranchPrefix(id, messageId, MESSAGE_LOAD_PAGE_SIZE) { row ->
                row.toMessageOrNull()?.let { messages += it; positions[it.id] = row.sortIndex }
            }
            check(messages.lastOrNull()?.id == messageId) { "BRANCH_SOURCE_MESSAGE_MISSING" }
            BranchSource(messages, positions, node, verifiedPrefix = true)
        }
    }

    suspend fun searchConversationIds(
        context: Context,
        query: String,
        matchingNoticeCodes: List<SystemNoticeCode> = emptyList(),
    ): Set<String> {
        if (query.isBlank()) return emptySet()
        val db = NexoDatabase.get(context.applicationContext)
        return ConversationSearchRepository(db, db.conversationDao()).search(query, matchingNoticeCodes.map { it.wireValue })
    }

    fun unloadConversation(state: AgentChatUiState): AgentChatUiState = state.copy(
        messages = listOfNotNull(state.messages.lastOrNull()?.let { message -> when (message) {
            is UserMessageUi -> message.copy(content = message.content.take(256), images = emptyList())
            is AgentMessageUi -> message.copy(
                content = message.content.take(256),
                searchSuggestionsHtml = emptyList(),
                contentParts = emptyList(),
            )
            is ThinkingMessageUi -> message.copy(content = message.content.take(256))
            is ToolActivityMessageUi -> message.copy(
                argumentsSummary = message.argumentsSummary.take(256), command = message.command?.take(256),
                resultSummary = message.resultSummary?.take(256),
            )
            else -> message
        } }),
        history = emptyList(), journal = emptyList(), roleplay = null, roleplayMessages = RoleplayMessageState(),
        appliedRuntimeRunIds = emptyList(), isConversationLoaded = false, messageStartIndex = 0, hasEarlierMessages = false,
        conversationCharacterName = state.roleplay?.characterName ?: state.conversationCharacterName,
        conversationCharacterAvatarPath = state.roleplay?.avatarPath ?: state.conversationCharacterAvatarPath,
        roleplayOriginalContents = emptyMap(),
    )

    private val ConversationMetadata.reasoningEffortValue: ReasoningEffort
        get() = ReasoningEffort.fromWireValue(reasoningEffort) ?: ReasoningEffort.DEFAULT

    private fun AgentChatMessageUi.toEntityOrNull(
        conversationId: String,
        sortIndex: Int,
        context: Context? = null,
    ): ConversationMessageEntity? =
        when (this) {
            is UserMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_USER,
                content = content,
                imagesJson = (if (context != null) MediaArtifactStore.externalizeImageRefs(context, images) else images).toJsonArrayString(),
                isEdited = isEdited,
                promptOptimizedContent = promptOptimizedContent,
                promptOptimizationAttempted = promptOptimizationAttempted,
                promptOptimizationPendingRunId = promptOptimizationPendingRunId,
            )

            is AgentMessageUi -> {
                if (content.isBlank() && isStreaming) {
                    null
                } else {
                    ConversationMessageEntity(
                        id = id,
                        conversationId = conversationId,
                        sortIndex = sortIndex,
                        type = TYPE_ASSISTANT,
                        content = content,
                        renderMarkdown = renderMarkdown,
                        contentPartsJson = io.github.mangi.nexo.data.repository.NexoContentParts.encode(contentParts, content, pending = isStreaming),
                        contextTokens = usage?.contextTokens,
                        inputTokens = usage?.inputTokens,
                        outputTokens = usage?.outputTokens,
                        reasoningTokens = usage?.reasoningTokens,
                        cachedTokens = usage?.cachedTokens,
                        durationMs = durationMs,
                        firstTextMs = firstTextMs,
                        modelName = modelName ?: upstreamRoute,
                    )
                }
            }

            is SystemNoticeMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_SYSTEM_NOTICE,
                content = code.wireValue,
                resultSummary = detail,
                argumentsSummary = when (code) {
                    SystemNoticeCode.ContextCompaction -> compactionSummary
                    SystemNoticeCode.ApprovalWaiting -> approvalId
                    else -> null
                },
                contextTokens = contextTokens,
                renderMarkdown = false,
            )

            is ThinkingMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_THINKING,
                content = content,
                elapsedSeconds = elapsedSeconds,
            )

            is ToolActivityMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_TOOL,
                content = command.orEmpty(),
                toolName = toolName,
                toolStatus = status.name,
                argumentsSummary = argumentsSummary,
                resultSummary = resultSummary,
                imageCount = imageCount,
                contentPartsJson = io.github.mangi.nexo.data.repository.NexoContentParts.encode(executionItemId?.let {
                    listOf(io.github.zhh_lgtm.nexo.kernel.api.ToolTracePart("$id:execution", io.github.zhh_lgtm.nexo.kernel.api.ItemId(it)))
                }.orEmpty()),
            )

            is ToolSummaryMessageUi -> ConversationMessageEntity(
                id = id,
                conversationId = conversationId,
                sortIndex = sortIndex,
                type = TYPE_TOOL_SUMMARY,
                content = "",
                toolsJson = tools.toJsonArrayString(),
            )

            else -> null
        }

    private fun ConversationMessageEntity.toMessageOrNull(): AgentChatMessageUi? =
        when (type) {
            TYPE_USER -> UserMessageUi(
                id = id,
                content = content,
                images = imagesJson.toStringList(),
                isEdited = isEdited,
                promptOptimizedContent = promptOptimizedContent,
                promptOptimizationAttempted = promptOptimizationAttempted,
                promptOptimizationPendingRunId = promptOptimizationPendingRunId,
            )

            TYPE_ASSISTANT -> AgentMessageUi(
                id = id,
                content = content,
                isStreaming = false,
                renderMarkdown = renderMarkdown ?: true,
                contentParts = io.github.mangi.nexo.data.repository.NexoContentParts.decode(contentPartsJson, id, content, renderMarkdown ?: true),
                usage = TokenUsageUi(
                    contextTokens = contextTokens,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    reasoningTokens = reasoningTokens,
                    cachedTokens = cachedTokens,
                ).takeUnless { it.isEmpty },
                durationMs = durationMs,
                firstTextMs = firstTextMs,
                modelName = modelName,
            )

            TYPE_SYSTEM_NOTICE -> SystemNoticeCode.fromWireValue(content)?.let { code ->
                SystemNoticeMessageUi(
                    id = id,
                    code = code,
                    detail = resultSummary,
                    compactionSummary = argumentsSummary?.takeIf { code == SystemNoticeCode.ContextCompaction },
                    approvalId = argumentsSummary?.takeIf { code == SystemNoticeCode.ApprovalWaiting },
                    contextTokens = contextTokens,
                )
            }

            TYPE_THINKING -> ThinkingMessageUi(
                id = id,
                content = content,
                isStreaming = false,
                elapsedSeconds = elapsedSeconds,
                collapsed = true,
            )

            TYPE_TOOL -> ToolActivityMessageUi(
                id = id,
                toolName = toolName.orEmpty(),
                status = toolStatus.orEmpty().toToolStatus(),
                argumentsSummary = argumentsSummary.orEmpty(),
                command = content.takeIf(String::isNotBlank),
                resultSummary = resultSummary,
                imageCount = imageCount,
                executionItemId = io.github.mangi.nexo.data.repository.NexoContentParts.decode(contentPartsJson, id, "")
                    .filterIsInstance<io.github.zhh_lgtm.nexo.kernel.api.ToolTracePart>().firstOrNull()?.itemId?.value,
            )

            TYPE_TOOL_SUMMARY -> ToolSummaryMessageUi(
                id = id,
                tools = toolsJson.toStringList(),
            )

            else -> null
        }

    private fun String.toToolStatus(): ToolActivityStatusUi =
        runCatching { ToolActivityStatusUi.valueOf(this) }.getOrNull()
            ?.let { status ->
                if (status == ToolActivityStatusUi.Running) ToolActivityStatusUi.Unknown else status
            }
            ?: ToolActivityStatusUi.Unknown

    private fun List<String>.toJsonArrayString(): String =
        JSONArray().also { array ->
            forEach { array.put(it) }
        }.toString()

    private fun String.toStringList(): List<String> =
        runCatching {
            val array = JSONArray(this)
            buildList {
                for (index in 0 until array.length()) {
                    array.optString(index).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }.getOrDefault(emptyList())

    private const val TYPE_USER = "user"
    private const val TYPE_ASSISTANT = "assistant"
    private const val TYPE_SYSTEM_NOTICE = "system_notice"
    private const val TYPE_THINKING = "thinking"
    private const val TYPE_TOOL = "tool"
    private const val TYPE_TOOL_SUMMARY = "tool_summary"
    private const val LEGACY_UNNAMED_TITLE = "新对话"
}
