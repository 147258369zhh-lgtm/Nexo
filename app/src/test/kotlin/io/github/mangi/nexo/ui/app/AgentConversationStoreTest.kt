package io.github.mangi.nexo.ui.app

import androidx.room.support.getSupportWrapper
import io.github.mangi.nexo.application.conversation.RoleplayConversationReducer
import io.github.mangi.nexo.application.conversation.AgentConversationPersistence
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.data.model.RoleplayMessageLink
import io.github.mangi.nexo.data.model.RoleplayMessageState
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.QueuedMessageUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.mangi.nexo.ui.model.ThinkingMessageUi
import io.github.mangi.nexo.ui.model.TokenUsageUi
import io.github.mangi.nexo.ui.model.ToolActivityMessageUi
import io.github.mangi.nexo.ui.model.ToolActivityStatusUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.zhh_lgtm.nexo.kernel.api.AgentFileReference
import io.github.zhh_lgtm.nexo.kernel.api.FileReferenceKind
import io.github.zhh_lgtm.nexo.kernel.api.PendingFileReferenceDraft
import io.github.zhh_lgtm.nexo.kernel.api.PendingImageDraft
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [36], qualifiers = "en-rUS")
class AgentConversationStoreTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val shadow = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
        shadow.declareActionUnbindable(io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.ACTION_BIND)
        shadow.setUnbindServiceCallsOnServiceDisconnected(false)
        shadow.declareComponentUnbindable(
            android.content.ComponentName(context, "androidx.room.MultiInstanceInvalidationService"),
        )
        DatabaseRegistry.deleteAllForTests(context)
        io.github.mangi.nexo.config.Prefs.initLocal(context)
        SettingsDataStore.init(context)
        io.github.mangi.nexo.data.repository.ProviderRepository.init(
            context, io.github.mangi.nexo.data.repository.testProviderApiKeyCipher(),
        )
        io.github.mangi.nexo.data.repository.AgentMemoryRepository.init(context)
    }

    @Test
    fun compactionMarkersKeepTheirOwnSummaryAfterDatabaseReopen() = runBlocking {
        val id = "compaction"
        val markers = listOf("本次摘要", "本轮微压缩").mapIndexed { index, summary ->
            SystemNoticeMessageUi("assistant-run-compaction-$index", SystemNoticeCode.ContextCompaction,
                detail = "压缩完成", compactionSummary = summary)
        }
        val state = AgentChatHomeUiState(messages = markers, input = "", isStreaming = false, thinkingEnabled = false)
        AgentConversationStore.save(context, id, mapOf(id to state), mapOf(id to "Chat"), mapOf(id to 1L))
        NexoDatabase.closeForTests()
        assertEquals(markers, checkNotNull(AgentConversationStore.loadConversation(context, id)).messages)
    }

    @Test
    fun queuedMessagesSurviveDatabaseReopenWithOwnedAttachmentsAndAreConsumedWithUserMessage() = runBlocking {
        val id = "queued-conversation"
        val image = "data:image/png;base64,AQID"
        val file = PendingFileReferenceDraft("file-id", AgentFileReference(
            "report.txt", File(context.filesDir, "report.txt").absolutePath, FileReferenceKind.File,
        ))
        val item = QueuedMessageUi(
            "queue-item", "repeat".repeat(4_000),
            listOf(PendingImageDraft("image-id", image, image, "image/png")),
            listOf(file), true, listOf("skill-id"),
        )
        val initial = AgentChatHomeUiState(
            input = "", messages = emptyList(), isStreaming = true, thinkingEnabled = false, queuedMessages = listOf(item),
        )
        fun snapshot(state: AgentChatHomeUiState) =
            AgentConversationStore.Snapshot(id, mapOf(id to state), mapOf(id to "Queued"), mapOf(id to 1L))

        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(initial))
        NexoDatabase.closeForTests()
        val restored = checkNotNull(AgentConversationStore.loadConversation(context, id))
        val queued = restored.queuedMessages.single()
        val owned = checkNotNull(android.net.Uri.parse(queued.pendingImages.single().uri).path)
        assertTrue(File(owned).readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(item.copy(pendingImages = queued.pendingImages), queued)

        val accepted = UserMessageUi("user-${queued.id}", queued.content)
        persistence.save(context, snapshot(restored.copy(queuedMessages = emptyList(), messages = listOf(accepted))))
        NexoDatabase.closeForTests()
        val consumed = checkNotNull(AgentConversationStore.loadConversation(context, id))
        assertTrue(consumed.queuedMessages.isEmpty())
        assertEquals(accepted, consumed.messages.single())
    }

    @Test
    fun restoredSnapshotInheritsRestrictionFromOriginalJournal() = runBlocking {
        val initial = ConversationMessage("user", "private-attachment-index", messageId = "custom-queue-id")
        val answer = ConversationMessage("assistant", "private conclusion")
        val visible = ConversationMessage("user", "公开的另一项任务")
        val journal = listOf(initial, answer, ConversationMessage("user", "仅本机处理",
            messageId = "user-old-supplement-1"), visible)
        val history = listOf(initial, answer, ConversationMessage("assistant", "旧压缩摘要", contextSummary = true), visible)
        val state = AgentChatHomeUiState(messages = listOf(UserMessageUi(initial.messageId, initial.content)),
            input = "", isStreaming = false, thinkingEnabled = false, journal = journal, history = history)
        AgentConversationStore.save(context, "privacy", mapOf("privacy" to state), mapOf("privacy" to "test"), mapOf("privacy" to 1L))
        val restored = checkNotNull(AgentConversationStore.loadConversation(context, "privacy"))
        assertEquals(listOf(visible), io.github.mangi.nexo.agent.model.ChatHistoryPrivacy.cloudHistory(restored.history))
        assertEquals(history.map { it.content }, restored.history.map { it.content })
        assertEquals(journal, restored.journal)
    }

    @Test
    fun detachCharacterSurvivesDatabaseReopenWithSelectedReplyAndOriginalJournal() = runBlocking {
        val id = "detached"
        val original = ConversationMessage("assistant", "原始回答", messageId = "reply")
        val role = AgentChatHomeUiState(
            messages = listOf(AgentMessageUi(original.messageId, original.content)),
            input = "", isStreaming = false, thinkingEnabled = false,
            journal = listOf(original), history = listOf(original),
            roleplay = RoleplayBinding("character", "{}", "旅人"),
            roleplayMessages = RoleplayMessageState(links = mapOf(original.messageId to RoleplayMessageLink(original.messageId))),
        )
        val edited = requireNotNull(RoleplayConversationReducer.edit(role, original.messageId, "用户修订的回答"))
        fun snapshot(state: AgentChatHomeUiState) =
            AgentConversationStore.Snapshot(id, mapOf(id to state), mapOf(id to "旅人"), mapOf(id to 1L))
        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(edited))
        persistence.save(context, snapshot(requireNotNull(RoleplayConversationReducer.detach(edited))))
        NexoDatabase.closeForTests()
        val reopened = checkNotNull(AgentConversationStore.loadConversation(context, id))
        assertEquals(null, reopened.roleplay)
        assertEquals(listOf(original), reopened.journal)
        assertEquals("用户修订的回答", reopened.history.single().content)
        assertEquals("用户修订的回答", (reopened.messages.single() as AgentMessageUi).content)
        assertFalse((reopened.messages.single() as AgentMessageUi).characterEditable)
        assertEquals(edited.roleplayMessages.revisions, reopened.roleplayMessages.revisions)
    }

    @Test
    fun repeatedSavePreservesRoleBindingRevisionsPendingRewriteAndOriginalJournal() = runBlocking {
        val original = ConversationMessage(
            role = "assistant", content = "原始回答", messageId = "assistant-role-1",
        )
        val binding = RoleplayBinding(
            characterId = "character-1",
            cardSnapshotJson = CharacterCardCodec.encodeJson(CharacterCardCodec.create("旅人")),
            characterName = "旅人", userName = "朋友", userDescription = "同行的伙伴",
        )
        val state = AgentChatHomeUiState(
            messages = listOf(AgentMessageUi(id = original.messageId, content = original.content, isStreaming = false)),
            input = "", isStreaming = false, thinkingEnabled = false,
            journal = listOf(original), history = listOf(original), roleplay = binding,
            roleplayMessages = RoleplayMessageState(
                links = mapOf(original.messageId to RoleplayMessageLink(original.messageId)),
                pendingRewrites = mapOf("rewrite-in-flight" to original.messageId),
            ),
        )
        var role = RoleplayConversationReducer.edit(state, original.messageId, "用户修订的回答")!!
        repeat(2) {
            AgentConversationStore.save(
                context, "role", mapOf("role" to role, "ordinary" to AgentChatHomeUiState(
                    messages = listOf(UserMessageUi(id = "ordinary-user", content = "查看电量")),
                    input = "", isStreaming = false, thinkingEnabled = false,
                )), mapOf("role" to "旅人", "ordinary" to "查看电量"), mapOf("role" to 1L, "ordinary" to 2L),
            )
            val restored = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
            role = restored.conversationsById.getValue("role")
            assertEquals(binding, role.roleplay)
            assertEquals(listOf(original), role.journal)
            assertEquals("用户修订的回答", role.history.single().content)
            assertEquals("rewrite-in-flight", role.roleplayMessages.pendingRewrites.keys.single())
            assertEquals(listOf("原始回答", "用户修订的回答"), role.roleplayMessages.revisions.getValue(original.messageId).candidates)
            assertEquals(2, (role.messages.single() as AgentMessageUi).candidateCount)
            assertEquals(null, restored.conversationsById.getValue("ordinary").roleplay)
            assertTrue(restored.conversationsById.getValue("ordinary").roleplayMessages.revisions.isEmpty())
        }
        val switched = RoleplayConversationReducer.select(role, original.messageId, 0)!!
        assertEquals("原始回答", switched.history.single().content)
        assertEquals(listOf(original), switched.journal)
    }

    @Test
    fun saveAndLoadPreservesConversations() {
        val conversation = AgentChatHomeUiState(
            messages = listOf(
                UserMessageUi(
                    id = "user-1",
                    content = "看一下当前屏幕",
                    isEdited = true,
                ),
                ThinkingMessageUi(
                    id = "thinking-1",
                    content = "需要先观察屏幕",
                    isStreaming = false,
                    elapsedSeconds = 3,
                    collapsed = true,
                ),
                ToolActivityMessageUi(
                    id = "tool-1",
                    toolName = "run_command",
                    status = ToolActivityStatusUi.Success,
                    argumentsSummary = "执行命令 · Android · root",
                    command = "pm list packages | head",
                    resultSummary = "ok=true, chars=100",
                    imageCount = 1,
                ),
                AgentMessageUi(
                    id = "assistant-1",
                    content = "| 项目 | 内容 |\n| --- | --- |\n| 电量 | 88% |",
                    isStreaming = false,
                    renderMarkdown = true,
                    usage = TokenUsageUi(
                        contextTokens = 100,
                        inputTokens = 30,
                        outputTokens = 40,
                        reasoningTokens = 20,
                        cachedTokens = 10,
                    ),
                    durationMs = 3_200L,
                    firstTextMs = 600L,
                    modelName = "gemini-2.5-pro",
                ),
            ),
            history = listOf(
                io.github.mangi.nexo.agent.model.ConversationMessage(
                    role = "user",
                    content = "看一下当前屏幕",
                ),
                io.github.mangi.nexo.agent.model.ConversationMessage(
                    role = "assistant",
                    content = "",
                    reasoningContent = "需要先观察屏幕",
                    toolCallsJson = """[{"id":"toolu_1","type":"function","function":{"name":"observe_screen","arguments":"{}"}}]""",
                ),
                io.github.mangi.nexo.agent.model.ConversationMessage(
                    role = "tool",
                    content = "{\"ok\":true}",
                    toolCallId = "toolu_1",
                ),
                io.github.mangi.nexo.agent.model.ConversationMessage(
                    role = "assistant",
                    content = "| 项目 | 内容 |\n| --- | --- |\n| 电量 | 88% |",
                ),
            ),
            input = "不应该保存草稿",
            isStreaming = true,
            thinkingEnabled = true,
            reasoningEffort = ReasoningEffort.HIGH,
        )

        runBlocking {
            AgentConversationStore.save(
                context = context,
                selectedConversationId = "conv-1",
                conversationsById = mapOf("conv-1" to conversation),
                titles = mapOf("conv-1" to "屏幕分析"),
                updatedAt = mapOf("conv-1" to 1234L),
            )
        }

        val snapshot = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }

        assertEquals("conv-1", snapshot.selectedConversationId)
        assertEquals("屏幕分析", snapshot.titles.getValue("conv-1"))
        assertEquals(1234L, snapshot.updatedAt.getValue("conv-1"))
        val restored = snapshot.conversationsById.getValue("conv-1")
        assertEquals("", restored.input)
        assertFalse(restored.isStreaming)
        assertTrue(restored.thinkingEnabled)
        assertEquals(ReasoningEffort.HIGH, restored.reasoningEffort)
        assertEquals(conversation.messages, restored.messages)
        assertEquals(conversation.history, restored.history)
    }

    @Test
    fun optimizedPromptIsHiddenUntilTheMatchingRunDispatchesAndSurvivesReopening() = runBlocking {
        val original = "把这段原文发给当前模型"
        val optimized = "保持这些条件，整理为清晰的请求。".repeat(5_000)
        val message = UserMessageUi(
            id = "user-queue-1", content = original,
            promptOptimizedContent = optimized, promptOptimizationAttempted = true,
            promptOptimizationPendingRunId = "chat-run-1",
        )
        val history = listOf(
            ConversationMessage(role = "user", content = "earlier", messageId = "user-older"),
            ConversationMessage(
                role = "user", messageId = message.id,
                contentJson = """[{"type":"text","text":"$original"},{"type":"text","text":"[原始附件]"}]""",
            ),
        )
        var state = AgentChatHomeUiState(
            messages = listOf(message), history = history, journal = history,
            input = "", isStreaming = false, thinkingEnabled = false,
        )
        suspend fun saveAndLoad(): AgentChatHomeUiState {
            AgentConversationStore.save(
                context, "conv", mapOf("conv" to state), mapOf("conv" to "Chat"), mapOf("conv" to 1L),
            )
            return requireNotNull(AgentConversationStore.loadConversation(context, "conv"))
        }

        state = saveAndLoad()
        val recovered = state.messages.single() as UserMessageUi
        assertEquals(message, recovered)
        assertEquals(null, recovered.sentOptimizedPrompt)
        assertTrue(state === ChatPromptDispatch.confirm(state, "different-run"))
        assertFalse(ChatPromptDispatch.acknowledgesPrompt(AgentEvent.RunStarted(0, 0, 0, false)))
        assertFalse(ChatPromptDispatch.acknowledgesPrompt(AgentEvent.ProviderRequestStarted(1)))
        assertFalse(ChatPromptDispatch.acknowledgesPrompt(AgentEvent.ProviderResponseStarted(1, 401)))
        assertTrue(ChatPromptDispatch.acknowledgesPrompt(AgentEvent.ProviderResponseStarted(1, 200)))

        state = ChatPromptDispatch.confirm(state, "chat-run-1")
        assertTrue(state === ChatPromptDispatch.confirm(state, "chat-run-1"))
        state = saveAndLoad()
        val visible = state.messages.single() as UserMessageUi
        assertEquals(original, visible.content)
        assertEquals(optimized, visible.sentOptimizedPrompt)
        assertTrue(visible.promptOptimizationAttempted)
        assertEquals(history.first(), state.history.first())
        val parts = AgentConversationCodec.toJsonObject(state.history.last()).getJSONArray("content")
        assertEquals(optimized, parts.getJSONObject(0).getString("text"))
        assertEquals("[原始附件]", parts.getJSONObject(1).getString("text"))
        assertEquals(state.history, state.journal.ifEmpty { state.history })
    }

    @Test
    fun saveAndLoadPreservesSemanticSystemNoticesWithoutTranslatedContent() {
        val notice = SystemNoticeMessageUi(
            id = "assistant-run-1-1",
            code = SystemNoticeCode.RuntimeFailed,
            detail = "upstream timeout",
        )
        val approval = SystemNoticeMessageUi("assistant-run-2-approval", SystemNoticeCode.ApprovalWaiting,
            approvalId = "approval-2")
        runBlocking {
            AgentConversationStore.save(
                context = context,
                selectedConversationId = "conv-notice",
                conversationsById = mapOf(
                    "conv-notice" to AgentChatHomeUiState(
                        messages = listOf(notice, approval),
                        input = "",
                        isStreaming = false,
                        thinkingEnabled = false,
                    ),
                ),
                titles = mapOf("conv-notice" to ""),
                updatedAt = mapOf("conv-notice" to 1L),
            )
        }

        val snapshot = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        assertEquals("", snapshot.titles.getValue("conv-notice"))
        assertEquals(
            listOf(notice, approval),
            snapshot.conversationsById.getValue("conv-notice").messages,
        )
    }

    @Test
    fun conversationModelBindingRoundTripsAndChangeAloneIsPersisted() = runBlocking {
        val user = UserMessageUi(id = "user-1", content = "你好")
        val base = AgentChatHomeUiState(
            messages = listOf(user), input = "", isStreaming = false, thinkingEnabled = false,
            reasoningEffort = ReasoningEffort.OFF,
        )
        val persistence = AgentConversationPersistence()
        fun snapshot(state: AgentChatHomeUiState) = AgentConversationStore.Snapshot(
            selectedConversationId = "conv-a",
            conversationsById = mapOf("conv-a" to state, "conv-b" to base),
            titles = mapOf("conv-a" to "A", "conv-b" to "B"),
            updatedAt = mapOf("conv-a" to 1L, "conv-b" to 1L),
        )
        persistence.save(context, snapshot(base.copy(modelId = "model-x")))
        assertEquals("model-x", kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }.conversationsById.getValue("conv-a").modelId)

        persistence.save(context, snapshot(base.copy(modelId = "model-y")))
        val restored = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }.conversationsById
        assertEquals("model-y", restored.getValue("conv-a").modelId)
        assertEquals(null, restored.getValue("conv-b").modelId)
    }

    @Test
    fun unknownStoredEffortFallsBackToDefault() {
        runBlocking {
            NexoDatabase.get(context).conversationDao().replaceAll(
                conversations = listOf(
                    ConversationEntity(
                        id = "conv-unknown",
                        title = "Unknown",
                        thinkingEnabled = false,
                        reasoningEffort = "future_effort",
                        createdAt = 1L,
                        updatedAt = 1L,
                    )
                ),
                messages = emptyList(),
                state = ConversationStateEntity(selectedConversationId = "conv-unknown"),
            )
        }

        val restored = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
            .conversationsById
            .getValue("conv-unknown")

        assertEquals(ReasoningEffort.DEFAULT, restored.reasoningEffort)
        assertTrue(restored.thinkingEnabled)
    }

    @Test
    fun initialLoadKeepsOnlyTheSelectedMessageWindowAndEarlierPagesRemainComplete() {
        val longContent = "x".repeat(20_000)
        val primaryMessages = buildList {
            add(UserMessageUi(id = "conv-0-user-long", content = longContent))
            repeat(130) { index ->
                add(
                    AgentMessageUi(
                        id = "conv-0-assistant-$index",
                        content = "assistant-$index",
                        isStreaming = false,
                    )
                )
            }
        }
        val conversations = buildMap {
            put(
                "conv-0",
                AgentChatHomeUiState(
                    messages = primaryMessages,
                    input = "",
                    isStreaming = false,
                    thinkingEnabled = false,
                )
            )
            repeat(59) { index ->
                val id = "conv-${index + 1}"
                put(
                    id,
                    AgentChatHomeUiState(
                        messages = listOf(UserMessageUi(id = "$id-user", content = "message-$id")),
                        input = "",
                        isStreaming = false,
                        thinkingEnabled = false,
                    )
                )
            }
        }
        val titles = conversations.keys.associateWith { id -> "title-$id" }
        val updatedAt = conversations.keys.associateWith { id -> id.removePrefix("conv-").toLong() }

        runBlocking {
            AgentConversationStore.save(
                context = context,
                selectedConversationId = "conv-0",
                conversationsById = conversations,
                titles = titles,
                updatedAt = updatedAt,
            )
        }

        val snapshot = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }

        assertEquals(60, snapshot.conversationsById.size)
        val restored = snapshot.conversationsById.getValue("conv-0")
        assertEquals(128, restored.messages.size)
        assertEquals(3, restored.messageStartIndex)
        assertTrue(restored.hasEarlierMessages)
        assertEquals("assistant-129", (restored.messages.last() as AgentMessageUi).content)
        assertTrue(snapshot.conversationsById.filterKeys { it != "conv-0" }.values.none { it.isConversationLoaded })
        val earlier = runBlocking { AgentConversationStore.loadEarlierMessages(context, "conv-0", restored.messageStartIndex) }
        assertEquals(0, earlier.startIndex)
        assertFalse(earlier.hasEarlierMessages)
        assertEquals(primaryMessages, earlier.messages + restored.messages)
        assertEquals(longContent, (earlier.messages.first() as UserMessageUi).content)
        assertEquals(primaryMessages, runBlocking { AgentConversationStore.loadAllMessages(context, "conv-0") })
    }

    @Test
    fun unopenedConversationOnlyReadsItsBoundedPreview() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(
            ConversationEntity("active", "当前", false, createdAt = 1L, updatedAt = 2L),
            ConversationEntity("dormant", "未打开", false, revisionsJson = "invalid deferred revisions",
                createdAt = 1L, updatedAt = 1L),
        ))
        dao.insertMessages(listOf(ConversationMessageEntity("dormant-last", "dormant", 0, "assistant", "内容".repeat(20_000))))
        dao.insertState(ConversationStateEntity(selectedConversationId = "active"))

        val dormant = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }.conversationsById.getValue("dormant")

        assertFalse(dormant.isConversationLoaded)
        assertTrue(dormant.history.isEmpty())
        assertTrue(dormant.journal.isEmpty())
        assertEquals(256, (dormant.messages.single() as AgentMessageUi).content.length)
    }

    @Test
    fun unloadedCharacterKeepsItsIdentityWithoutRetainingTheCard() = runBlocking {
        val base = AgentChatHomeUiState(messages = emptyList(), input = "", isStreaming = false, thinkingEnabled = false)
        val role = base.copy(roleplay = RoleplayBinding(
            characterId = "character", cardSnapshotJson = "角色😀".repeat(20_000), characterName = "旅人",
            avatarPath = "/test/avatar.png", userDescription = "很长的用户设定".repeat(5_000),
        ))
        AgentConversationStore.save(context, "active", mapOf("active" to base, "role" to role),
            mapOf("active" to "当前", "role" to "旅人"), mapOf("active" to 2L, "role" to 1L))

        val placeholder = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }.conversationsById.getValue("role")

        assertFalse(placeholder.isConversationLoaded)
        assertEquals(null, placeholder.roleplay)
        assertEquals("旅人", placeholder.conversationCharacterName)
        assertEquals("/test/avatar.png", placeholder.conversationCharacterAvatarPath)
        val unloaded = AgentConversationStore.unloadConversation(role)
        assertEquals(null, unloaded.roleplay)
        assertEquals("旅人", unloaded.conversationCharacterName)
        assertEquals("/test/avatar.png", unloaded.conversationCharacterAvatarPath)
    }

    @Test
    fun searchFindsUnloadedChunkBoundariesAndTreatsSqlWildcardsLiterally() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(
            ConversationEntity("literal", "文字", false, createdAt = 1L, updatedAt = 1L),
            ConversationEntity("other", "另一条", false, createdAt = 1L, updatedAt = 2L),
        ))
        dao.insertMessages(listOf(
            ConversationMessageEntity("literal-message", "literal", 0, "assistant", "x".repeat(16_381) + "跨越边界 100%_done"),
            ConversationMessageEntity("other-message", "other", 0, "assistant", "100xxfinished"),
        ))

        assertEquals(setOf("literal"), AgentConversationStore.searchConversationIds(context, "跨越边界"))
        assertEquals(setOf("literal"), AgentConversationStore.searchConversationIds(context, "%_"))
        assertEquals(setOf("literal"), AgentConversationStore.searchConversationIds(context, "DONE"))
        assertEquals(emptySet<String>(), AgentConversationStore.searchConversationIds(context, "eta:chunks"))
        assertEquals(emptySet<String>(), AgentConversationStore.searchConversationIds(context, "[]"))
    }

    @Test
    fun searchRetainsUnicodeCaseFoldingAndQueriesSpanningManyChunks() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(
            ConversationEntity("unicode", "文字", false, createdAt = 1L, updatedAt = 1L),
            ConversationEntity("large", "长文字", false, createdAt = 1L, updatedAt = 2L),
            ConversationEntity("folded", "兼容字符", false, createdAt = 1L, updatedAt = 3L),
        ))
        val query = "开始" + "a".repeat(60_000) + "结束"
        dao.insertMessages(listOf(
            ConversationMessageEntity("unicode-message", "unicode", 0, "assistant", "äpfel"),
            ConversationMessageEntity("large-message", "large", 0, "assistant", "前缀$query 后缀"),
            ConversationMessageEntity("folded-message", "folded", 0, "assistant", "İKſ"),
        ))

        assertEquals(setOf("unicode"), AgentConversationStore.searchConversationIds(context, "ÄPFEL"))
        assertEquals(setOf("large"), AgentConversationStore.searchConversationIds(context, query))
        assertEquals(setOf("folded"), AgentConversationStore.searchConversationIds(context, "iks"))
    }

    @Test
    fun searchIncludesMatchingLocalizedNoticeCodesFromEarlierMessages() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(ConversationEntity("notice", "标题", false, createdAt = 1L, updatedAt = 1L)))
        dao.insertMessages(listOf(
            ConversationMessageEntity("old-notice", "notice", 0, "system_notice", SystemNoticeCode.Interrupted.wireValue),
            ConversationMessageEntity("new-message", "notice", 1, "assistant", "新的回答"),
        ))

        assertEquals(setOf("notice"), AgentConversationStore.searchConversationIds(context, "已中断", listOf(SystemNoticeCode.Interrupted)))
    }

    @Test
    fun savePreservesCompleteContextAndDisplayedMessages() {
        val displayedContent = "展示消息-${"d".repeat(120_000)}"
        val history = buildList {
            repeat(20) { index ->
                add(
                    ConversationMessage(
                        role = "assistant",
                        content = "历史-$index-${"h".repeat(20_000)}",
                    )
                )
            }
            add(ConversationMessage(role = "user", content = "最新上下文"))
        }

        runBlocking {
            AgentConversationStore.save(
                context = context,
                selectedConversationId = "conv-large",
                conversationsById = mapOf(
                    "conv-large" to AgentChatHomeUiState(
                        messages = listOf(
                            UserMessageUi(id = "user-large", content = displayedContent)
                        ),
                        history = history,
                        input = "",
                        isStreaming = false,
                        thinkingEnabled = false,
                    )
                ),
                titles = mapOf("conv-large" to "长对话"),
                updatedAt = mapOf("conv-large" to 1L),
            )
        }

        val checkpoint = runBlocking {
            NexoDatabase.get(context)
                .conversationDao()
                .contextCheckpoint("conv-large")!!
        }
        val restored = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
            .conversationsById
            .getValue("conv-large")

        assertTrue(checkpoint.historyJson.length > 96_000)
        assertEquals(history, restored.history)
        assertEquals(history, restored.journal)
        assertEquals(displayedContent, (restored.messages.single() as UserMessageUi).content)
        assertEquals("最新上下文", restored.history.last().content)
    }

    @Test
    fun loadIgnoresLegacyHistoryColumnAndFallsBackToMessageRows() {
        runBlocking {
            val dao = NexoDatabase.get(context).conversationDao()
            dao.insertConversations(
                listOf(
                    ConversationEntity(
                        id = "conv-legacy-large",
                        title = "旧长对话",
                        thinkingEnabled = false,
                        historyJson = "x".repeat(2_500_000),
                        createdAt = 1L,
                        updatedAt = 1L,
                    )
                )
            )
            dao.insertMessages(
                listOf(
                    ConversationMessageEntity(
                        id = "legacy-user",
                        conversationId = "conv-legacy-large",
                        sortIndex = 0,
                        type = "user",
                        content = "从消息记录恢复",
                    )
                )
            )
        }

        val restored = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
            .conversationsById
            .getValue("conv-legacy-large")

        assertEquals("从消息记录恢复", restored.history.single().content)
        assertEquals("从消息记录恢复", (restored.messages.single() as UserMessageUi).content)
    }

    @Test
    fun loadKeepsDatabaseEmptyUntilFirstMessageIsSent() {
        val snapshot = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }

        assertTrue(snapshot.conversationsById.isEmpty())
        assertEquals(null, snapshot.selectedConversationId)
    }

    @Test
    fun characterGreetingIsLocalAndOrdinaryNewConversationReturnsToNexo() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })
            val binding = RoleplayBinding(
                "local-character", CharacterCardCodec.encodeJson(CharacterCardCodec.create("旅人")),
                "旅人", userName = "小林",
            )
            state.startCharacterConversation(binding, "你好，{{user}}，我是{{char}}。")
            assertFalse(state.homeState.isStreaming)
            assertEquals("你好，小林，我是旅人。", (state.homeState.messages.single() as AgentMessageUi).content)
            assertEquals(binding, state.homeState.roleplay)
            assertTrue(state.homeState.appliedRuntimeRunIds.isEmpty())
            assertTrue(state.homeState.roleplayMessages.pendingRewrites.isEmpty())

            state.createConversation()
            assertEquals(null, state.homeState.roleplay)
            assertTrue(state.homeState.history.isEmpty())
            assertTrue(state.homeState.messages.isEmpty())
            assertFalse(state.homeState.isStreaming)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun creatingConversationKeepsEmptyStateOutOfHistoryAndDatabase() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val state = AgentAppState(context, scope, kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) })

            val initial = requireNotNull(state.conversationPaneState.selectedConversationId)
            state.createConversation()
            val first = requireNotNull(state.conversationPaneState.selectedConversationId)
            state.createConversation()
            val second = requireNotNull(state.conversationPaneState.selectedConversationId)
            assertEquals(3, setOf(initial, first, second).size)
            assertEquals(second, state.sessionBranchStore.state.value.selectedConversationId)
            assertTrue(state.conversationPaneState.conversations.isEmpty())
            assertTrue(
                runBlocking {
                    NexoDatabase.get(context).conversationDao().conversations().isEmpty()
                }
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun savingEmptySnapshotClearsPreviouslyPersistedConversations() {
        runBlocking {
            AgentConversationStore.save(
                context = context,
                selectedConversationId = "conv-1",
                conversationsById = mapOf(
                    "conv-1" to AgentChatHomeUiState(
                        messages = listOf(UserMessageUi(id = "user-1", content = "hello")),
                        input = "",
                        isStreaming = false,
                        thinkingEnabled = false,
                    )
                ),
                titles = mapOf("conv-1" to "hello"),
                updatedAt = mapOf("conv-1" to 1L),
            )
            val empty = AgentConversationStore.Snapshot(null, emptyMap(), emptyMap(), emptyMap())
            // An uninitialized writer cannot infer a deletion from a transient empty UI.
            AgentConversationPersistence().save(context, empty)
            val baseline = AgentConversationStore.loadForUi(context)
            assertEquals(setOf("conv-1"), baseline.conversationsById.keys)
            // Once the writer knows conv-1, removing it from the UI is a real deletion.
            AgentConversationPersistence(baseline).save(context, empty)
        }

        val snapshot = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        assertTrue(snapshot.conversationsById.isEmpty())
        assertEquals(null, snapshot.selectedConversationId)
    }

    @Test
    fun pinnedConversationsRoundTripAcrossLoadedAndUnloadedStates() {
        runBlocking {
            val persistence = AgentConversationPersistence()
            val firstSnapshot = AgentConversationStore.Snapshot(
                selectedConversationId = "conv-1",
                conversationsById = mapOf(
                    "conv-1" to AgentChatHomeUiState(
                        messages = listOf(UserMessageUi(id = "user-1", content = "第一条")),
                        input = "",
                        isStreaming = false,
                        thinkingEnabled = false,
                    ),
                    "conv-2" to AgentChatHomeUiState(
                        messages = listOf(UserMessageUi(id = "user-2", content = "第二条")),
                        input = "",
                        isStreaming = false,
                        thinkingEnabled = false,
                    ),
                ),
                titles = mapOf("conv-1" to "会话一", "conv-2" to "会话二"),
                updatedAt = mapOf("conv-1" to 2L, "conv-2" to 1L),
                pinnedIds = setOf("conv-1"),
            )
            persistence.save(context, firstSnapshot)

            val loaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
            assertEquals(setOf("conv-1"), loaded.pinnedIds)

            // conv-2 处于未展开（isConversationLoaded = false）状态时切换置顶，也应正确写回数据库。
            val secondPersistence = AgentConversationPersistence(loaded)
            secondPersistence.save(
                context,
                loaded.copy(pinnedIds = setOf("conv-2")),
            )

            val reloaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
            assertEquals(setOf("conv-2"), reloaded.pinnedIds)
        }
    }

    @Test
    fun liveCheckpointDoesNotStoreIdenticalHistoryAndJournalTwice() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(ConversationEntity("dedupe", "去重", false, createdAt = 1L, updatedAt = 1L)))
        val transcript = AgentConversationCodec.encodeTranscriptForStorage(listOf(
            ConversationMessage(role = "assistant", content = "相同内容", messageId = "assistant-1"),
        ))

        dao.updateContextCheckpoint("dedupe", transcript, transcript)

        val row = dao.contextCheckpointRow("dedupe")!!
        assertTrue(row.journalJson.isEmpty())
        assertEquals(transcript, dao.contextCheckpoint("dedupe")!!.historyJson)
    }

    @Test
    fun partialCheckpointWritesCompareEqualSizedUnicodeByContentAndPreserveUnchangedChunks() = runBlocking {
        val database = NexoDatabase.get(context)
        val dao = database.conversationDao()
        val id = "partial-checkpoint"
        dao.insertConversations(listOf(ConversationEntity(id, "Partial checkpoint", false, createdAt = 1L, updatedAt = 1L)))
        fun transcript(text: String) = AgentConversationCodec.encodeTranscriptForStorage(listOf(
            ConversationMessage(role = "assistant", content = "文🙂".repeat(30_000) + text),
        ))
        val original = transcript("A")
        val correction = transcript("B")
        dao.updateContextCheckpoint(id, original, original)
        val shared = dao.contextCheckpointRow(id)!!
        dao.updateContextCheckpoint(id, original, null)
        assertEquals(shared, dao.contextCheckpointRow(id))

        dao.updateContextCheckpoint(id, correction, null)
        val split = dao.contextCheckpointRow(id)!!
        assertEquals(split.historyJson, split.journalJson) // Same reference shape, different bytes.
        assertEquals(original, dao.contextCheckpoint(id)!!.journalJson)
        assertEquals(correction, dao.contextCheckpoint(id)!!.historyJson)

        // A journal-only update can share the existing history without rewriting any history chunk.
        val sql = database.getSupportWrapper()
        for (operation in listOf("INSERT", "UPDATE", "DELETE")) {
            val row = if (operation == "DELETE") "OLD" else "NEW"
            sql.execSQL("CREATE TEMP TRIGGER preserve_history_$operation BEFORE $operation ON agent_text_chunks " +
                "WHEN $row.owner_id = '$id' AND $row.field = 'history' BEGIN SELECT RAISE(ABORT, 'unexpected history write'); END")
        }
        dao.updateContextCheckpoint(id, null, correction)
        val merged = dao.contextCheckpointRow(id)!!
        assertTrue(merged.journalJson.isEmpty())
        assertEquals(correction, dao.contextCheckpoint(id)!!.historyJson)
        assertTrue(dao.textChunks("conversation_context_checkpoints", id, "journal", 1, 0).isEmpty())
    }

    @Test
    fun incrementalPersistencePreservesBackgroundInsertedConversations() = runBlocking {
        val dao = NexoDatabase.get(context).conversationDao()
        val uiState = AgentChatHomeUiState(
            messages = listOf(UserMessageUi(id = "u1", content = "hello")),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
        )
        val initial = AgentConversationStore.Snapshot(
            selectedConversationId = "ui-conv",
            conversationsById = mapOf("ui-conv" to uiState),
            titles = mapOf("ui-conv" to "主会话"),
            updatedAt = mapOf("ui-conv" to 10L),
        )
        dao.insertConversations(listOf(ConversationEntity("external", "background", false, createdAt = 1L, updatedAt = 1L)))
        AgentConversationPersistence().save(context, initial)
        assertTrue(dao.conversationExists("external"))
        dao.deleteConversation("external")
        val persistence = AgentConversationPersistence(initial)
        persistence.save(context, initial)

        // Simulate a background proactive/digest worker writing a new conversation directly to Room.
        dao.insertConversations(
            listOf(ConversationEntity("bg-digest", "每日简报", false, createdAt = 20L, updatedAt = 20L)),
        )

        // Saving UI state must NOT wipe the background conversation absent from UI memory.
        val renamed = initial.copy(titles = mapOf("ui-conv" to "主会话（已更新）"), updatedAt = mapOf("ui-conv" to 30L))
        persistence.save(context, renamed)
        val idsAfterUpdate = dao.conversationEntities().map { it.id }.toSet()
        assertTrue("bg-digest must be preserved", "bg-digest" in idsAfterUpdate)
        assertTrue("ui-conv" in idsAfterUpdate)

        // Explicitly removing ui-conv from UI state deletes ONLY ui-conv, keeping bg-digest intact.
        persistence.save(
            context,
            AgentConversationStore.Snapshot(
                selectedConversationId = null,
                conversationsById = emptyMap(),
                titles = emptyMap(),
                updatedAt = emptyMap(),
            ),
        )
        val idsAfterDelete = dao.conversationEntities().map { it.id }.toSet()
        assertEquals(setOf("bg-digest"), idsAfterDelete)
    }
}
