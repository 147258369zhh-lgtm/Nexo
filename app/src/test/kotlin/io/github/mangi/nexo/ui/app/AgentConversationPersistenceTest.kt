package io.github.mangi.nexo.ui.app

import androidx.room.support.getSupportWrapper
import io.github.mangi.nexo.application.conversation.AgentConversationPersistence
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.data.model.RoleplayMessageLink
import io.github.mangi.nexo.data.model.RoleplayMessageState
import io.github.mangi.nexo.data.model.RoleplayReplyRevision
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.ThinkingMessageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [36], qualifiers = "en-rUS")
class AgentConversationPersistenceTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun saveQueueDrainsBeforeRestoreAndAcknowledgesOnlyCommittedSnapshots() = runBlocking {
        val initial = snapshot(emptyMap())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        val queue = ConversationSaveQueue(context, scope, initial)
        try {
            val first = snapshot(mapOf("original" to state("original")))
            val persistedBeforeReceipt = java.util.concurrent.atomic.AtomicBoolean(false)
            val originalWrite = queue.enqueue(first, afterCommit = {
                persistedBeforeReceipt.set(kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }.conversationsById.containsKey("original"))
            }) { }
            val pausedAt = queue.pauseForRestore()
            assertTrue(!queue.enqueue(snapshot(mapOf("stale" to state("stale"))), afterCommit = {
                error("Paused snapshots cannot acknowledge")
            }) { }.await())
            pausedAt?.join()
            assertTrue(originalWrite.await())
            assertTrue(persistedBeforeReceipt.get())
            val restored = snapshot(mapOf("restored" to state("restored")))
            // Simulate the replace operation performed by archive import, with a known pre-restore baseline.
            AgentConversationPersistence(first).save(context, restored)
            assertEquals(setOf("restored"), AgentConversationStore.loadForUi(context).conversationsById.keys)
            queue.replaceRestoreBaseline(restored)
            queue.resumeAfterRestore()
            assertTrue(queue.enqueue(restored.copy(titles = mapOf("restored" to "Updated")), afterCommit = null) { }.await())
            val actual = AgentConversationStore.loadForUi(context)
            assertEquals(setOf("restored"), actual.conversationsById.keys)
            assertEquals("Updated", actual.titles["restored"])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun searchSuggestionsStayInLoadedConversationAndNeverReachMessageStorage() = runBlocking {
        val message = AgentMessageUi("search-answer", "正文与引用", searchSuggestionsHtml = listOf("<div>短期建议</div>"))
        val conversation = state("search").copy(messages = listOf(message))
        AgentConversationPersistence().save(context, snapshot(mapOf("search" to conversation)))
        val restored = AgentConversationStore.loadAllMessages(context, "search").filterIsInstance<AgentMessageUi>().single()
        assertEquals(message.content, restored.content)
        assertTrue(restored.searchSuggestionsHtml.isEmpty())
        val unloaded = AgentConversationStore.unloadConversation(conversation)
        assertTrue((unloaded.messages.single() as AgentMessageUi).searchSuggestionsHtml.isEmpty())
    }

    @Test
    fun startupLoadsCharacterSummariesAcrossBatchesIncludingChunkedCards() = runBlocking {
        val states = (0..33).associate { index ->
            val id = "character-$index"
            val card = if (index == 32) "x".repeat(20_000) else "{}"
            id to state(id).copy(roleplay = RoleplayBinding(id, card, "角色 $index"))
        }
        AgentConversationPersistence().save(context, snapshot(states))
        val restored = AgentConversationStore.loadForUi(context)
        val backgroundCharacter = restored.conversationsById.getValue("character-32")
        assertEquals("角色 32", backgroundCharacter.roleplay?.characterName ?: backgroundCharacter.conversationCharacterName)
        assertEquals(34, restored.conversationsById.values.count { it.roleplay != null || it.conversationCharacterName != null })
    }

    @Test
    fun invalidatedWindowIsNotAdoptedAsThePersistenceBaseline() = runBlocking {
        val persistence = AgentConversationPersistence()
        val original = state("active")
        val initial = snapshot(mapOf("active" to original))
        persistence.save(context, initial)
        installAudit()
        val rejected = original.copy(messages = original.messages.map {
            if (it is UserMessageUi) it.copy(content = "stale") else it
        })
        val adopted = persistence.adoptConversation("active", rejected, "active", 1L) { false }
        assertEquals(false, adopted)
        persistence.save(context, initial)
        assertEquals(0, events("conversation_messages", "active-user"))
        assertEquals(original.messages.filterIsInstance<UserMessageUi>().single(),
            AgentConversationStore.loadAllMessages(context, "active").filterIsInstance<UserMessageUi>().single())
    }

    @Test
    fun appendingOnlyWritesTheChangedConversationAndNewMessages() = runBlocking {
        val persistence = AgentConversationPersistence()
        val initial = snapshot(mapOf("active" to state("active"), "dormant" to state("dormant")))
        persistence.save(context, initial)
        installAudit()
        val active = initial.conversationsById.getValue("active")
        val addition = ConversationMessage(role = "user", content = "继续")
        val next = initial.copy(
            conversationsById = initial.conversationsById + ("active" to active.copy(
                messages = active.messages + UserMessageUi("new-user", "继续"),
                history = active.history + addition, journal = active.journal + addition,
                appliedRuntimeRunIds = listOf("applied-run"),
            )), updatedAt = initial.updatedAt + ("active" to 9L),
        )

        persistence.save(context, next)

        assertEquals(0, events("conversations", "dormant"))
        assertEquals(0, events("conversation_context_checkpoints", "dormant"))
        assertEquals(0, events("conversation_messages", "active-user"))
        assertEquals(0, events("conversation_messages", "active-thinking"))
        assertEquals(0, events("conversation_messages", "dormant-thinking"))
        assertEquals(1, events("conversation_messages", "new-user"))
        val rows = NexoDatabase.get(context).conversationDao().conversationEntities().associateBy { it.id }
        assertEquals(1L, rows.getValue("active").createdAt)
        assertEquals(9L, rows.getValue("active").updatedAt)
        val checkpoint = NexoDatabase.get(context).conversationDao().contextCheckpoint("active")!!
        assertEquals(next.conversationsById.getValue("active").history, AgentConversationCodec.decodeTranscript(checkpoint.historyJson))
        assertTrue("Identical history and journal should share one stored copy", checkpoint.journalJson.isEmpty())
        assertEquals(next.conversationsById.getValue("active").journal,
            AgentConversationStore.loadConversation(context, "active")!!.journal)
    }

    @Test
    fun selectionAndDraftChangesDoNotRewriteStoredContent() = runBlocking {
        val persistence = AgentConversationPersistence()
        val initial = snapshot(mapOf("active" to state("active"), "other" to state("other")))
        persistence.save(context, initial)
        installAudit()
        val next = initial.copy(selectedConversationId = "other", conversationsById = initial.conversationsById +
            ("active" to initial.conversationsById.getValue("active").copy(input = "尚未发送的草稿")))

        persistence.save(context, next)

        assertEquals(0, allEvents())
        assertEquals("other", NexoDatabase.get(context).conversationDao().state()?.selectedConversationId)
    }

    @Test
    fun contextCompressionDoesNotRewriteTheUnchangedJournalOrMessages() = runBlocking {
        val persistence = AgentConversationPersistence()
        val initial = snapshot(mapOf("active" to state("active")))
        persistence.save(context, initial)
        installAudit()
        val next = initial.copy(conversationsById = mapOf("active" to initial.conversationsById.getValue("active").copy(
            history = listOf(ConversationMessage(role = "assistant", content = "摘要", contextSummary = true)),
        )))

        persistence.save(context, next)

        assertEquals(0, chunkEvents("active", "journal"))
        assertEquals(0, events("conversation_messages", "active-thinking"))
        val restored = NexoDatabase.get(context).conversationDao().contextCheckpoint("active")!!
        assertEquals(initial.conversationsById.getValue("active").journal, AgentConversationCodec.decodeTranscript(restored.journalJson))
        assertEquals("摘要", AgentConversationCodec.decodeTranscript(restored.historyJson).single().content)
    }

    @Test
    fun aFailedTransactionRollsBackAndTheSameWriterCanRetry() = runBlocking {
        val persistence = AgentConversationPersistence()
        val initial = snapshot(mapOf("active" to state("active")))
        persistence.save(context, initial)
        val sql = NexoDatabase.get(context).getSupportWrapper()
        sql.execSQL("CREATE TRIGGER reject_test_message BEFORE INSERT ON conversation_messages " +
            "WHEN NEW.id = 'rejected-user' BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        val next = initial.copy(conversationsById = mapOf("active" to initial.conversationsById.getValue("active").copy(
            messages = initial.conversationsById.getValue("active").messages + UserMessageUi("rejected-user", "新消息"),
            history = listOf(ConversationMessage(role = "user", content = "新历史")),
            appliedRuntimeRunIds = listOf("new-run"),
        )), titles = mapOf("active" to "新标题"), updatedAt = mapOf("active" to 10L))
        var failed = false
        try { persistence.save(context, next) } catch (_: Exception) { failed = true }
        assertTrue(failed)
        val dao = NexoDatabase.get(context).conversationDao()
        assertEquals("active", dao.conversations().single().title)
        assertEquals(initial.conversationsById.getValue("active").history,
            AgentConversationCodec.decodeTranscript(dao.contextCheckpoint("active")!!.historyJson))
        assertEquals("[]", dao.conversations().single().appliedRuntimeRunIdsJson)
        sql.execSQL("DROP TRIGGER reject_test_message")

        persistence.save(context, next)

        assertEquals("新标题", dao.conversations().single().title)
        assertEquals(3, dao.messageCount("active"))
        assertEquals(next.conversationsById.getValue("active").history,
            AgentConversationCodec.decodeTranscript(dao.contextCheckpoint("active")!!.historyJson))
        assertEquals("[\"new-run\"]", dao.conversations().single().appliedRuntimeRunIdsJson)
    }

    @Test
    fun deletingAConversationCleansItsChunksAndPreservesOthers() = runBlocking {
        val persistence = AgentConversationPersistence()
        val initial = snapshot(mapOf("active" to state("active"), "deleted" to state("deleted")))
        persistence.save(context, initial)
        installAudit()

        persistence.save(context, initial.copy(conversationsById = initial.conversationsById - "deleted"))

        val dao = NexoDatabase.get(context).conversationDao()
        assertEquals(listOf("active"), dao.conversations().map { it.id })
        assertEquals(0, events("conversation_messages", "active-thinking"))
        val count = NexoDatabase.get(context).getSupportWrapper().query(
            "SELECT COUNT(*) FROM agent_text_chunks WHERE owner_id IN ('deleted', 'deleted-thinking')",
        ).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(0, count)
    }

    @Test
    fun restartAfterSavingAroundAStreamingPlaceholderKeepsEveryMessage() = runBlocking {
        // 空白流式占位不入库，运行中途保存会在 sort_index 中留下空洞；重启后列表被压紧。
        val running = state("active").copy(messages = listOf(
            UserMessageUi("user", "请求"),
            AgentMessageUi(id = "assistant-run", content = "", isStreaming = true, renderMarkdown = false),
            ThinkingMessageUi("thinking", "思考", false),
            ThinkingMessageUi("later", "继续思考", false),
        ))
        AgentConversationPersistence().save(context, snapshot(mapOf("active" to running)))

        val loaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        assertEquals(setOf("active"), loaded.unalignedConversationIds)
        val restored = loaded.conversationsById.getValue("active")
        AgentConversationPersistence(loaded).save(context, loaded.copy(conversationsById = mapOf("active" to
            restored.copy(messages = restored.messages + AgentMessageUi(id = "answer", content = "最终回答")))))

        val reloaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        assertEquals(listOf("user", "thinking", "later", "answer"),
            reloaded.conversationsById.getValue("active").messages.map { it.id })
        assertTrue(reloaded.unalignedConversationIds.isEmpty())
    }

    @Test
    fun appendingAndDeletingWithinATailWindowNeverRewritesTheUnloadedPrefix() = runBlocking {
        val messages = (0 until 300).map { UserMessageUi("user-$it", "消息-$it") }
        AgentConversationPersistence().save(context, snapshot(mapOf("active" to state("active").copy(messages = messages))))
        val loaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        val persistence = AgentConversationPersistence(loaded)
        val tail = loaded.conversationsById.getValue("active")
        assertEquals(172, tail.messageStartIndex)
        installAudit()

        val appended = tail.copy(messages = tail.messages + AgentMessageUi("new-answer", "新回答"))
        persistence.save(context, loaded.copy(conversationsById = mapOf("active" to appended)))

        assertEquals(0, events("conversation_messages", "user-0"))
        assertEquals(0, events("conversation_messages", "user-171"))
        assertEquals(messages + appended.messages.last(), AgentConversationStore.loadAllMessages(context, "active"))

        persistence.save(context, loaded.copy(conversationsById = mapOf("active" to appended.copy(messages = emptyList()))))

        assertEquals(messages.take(172), AgentConversationStore.loadAllMessages(context, "active"))
        assertEquals(0, events("conversation_messages", "user-171"))
    }

    @Test
    fun renamingAnUnloadedConversationPreservesItsMessagesAndContext() = runBlocking {
        val original = snapshot(mapOf("active" to state("active"), "dormant" to state("dormant")))
        AgentConversationPersistence().save(context, original)
        val dormantBefore = AgentConversationStore.loadConversation(context, "dormant")!!
        val loaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        assertTrue(!loaded.conversationsById.getValue("dormant").isConversationLoaded)
        installAudit()

        AgentConversationPersistence(loaded).save(context, loaded.copy(
            titles = loaded.titles + ("dormant" to "新名称"), updatedAt = loaded.updatedAt + ("dormant" to 20L),
        ))

        assertEquals(0, events("conversation_messages", "dormant-thinking"))
        assertEquals(0, events("conversation_context_checkpoints", "dormant"))
        val dormant = AgentConversationStore.loadConversation(context, "dormant")!!
        assertEquals(dormantBefore.messages, dormant.messages)
        assertEquals(dormantBefore.history, dormant.history)
        assertEquals("新名称", NexoDatabase.get(context).conversationDao().conversation("dormant")!!.title)
    }

    @Test
    fun adoptingAnEarlierPageDoesNotRewriteItsUnchangedRows() = runBlocking {
        val original = state("active").copy(messages = (0 until 200).map { UserMessageUi("user-$it", "消息-$it") })
        AgentConversationPersistence().save(context, snapshot(mapOf("active" to original)))
        val loaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        val persistence = AgentConversationPersistence(loaded)
        val state = loaded.conversationsById.getValue("active")
        val page = AgentConversationStore.loadEarlierMessages(context, "active", state.messageStartIndex)
        val expanded = state.copy(messages = page.messages + state.messages, messageStartIndex = page.startIndex,
            hasEarlierMessages = page.hasEarlierMessages)
        persistence.adoptConversation("active", expanded, loaded.titles.getValue("active"), loaded.updatedAt.getValue("active"))
        installAudit()

        persistence.save(context, loaded.copy(conversationsById = mapOf("active" to expanded)))

        assertEquals(0, allEvents())
        assertEquals(original.messages, AgentConversationStore.loadAllMessages(context, "active"))
    }

    @Test
    fun offscreenRoleplayRevisionsUpdateStoredRowsWithoutLoadingTheirMessageWindow() = runBlocking {
        val messages = (0 until 300).map { index ->
            if (index % 2 == 0) UserMessageUi("message-$index", "正文-$index")
            else AgentMessageUi("message-$index", "正文-$index")
        }
        val original = state("active").copy(
            messages = messages,
            roleplay = RoleplayBinding("character", "{}", "旅人"),
            roleplayMessages = RoleplayMessageState(links = messages.associate { it.id to RoleplayMessageLink(it.id) }),
        )
        AgentConversationPersistence().save(context, snapshot(mapOf("active" to original)))
        val loaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        val tail = loaded.conversationsById.getValue("active")
        assertEquals(172, tail.messageStartIndex)
        val editedContent = "修订".repeat(10_000)
        val revised = tail.copy(roleplayMessages = tail.roleplayMessages.copy(revisions = mapOf(
            "message-0" to RoleplayReplyRevision("正文-0", listOf("正文-0", editedContent), 1),
            "message-1" to RoleplayReplyRevision("正文-1", listOf("正文-1", "新回答"), 1),
        )))

        AgentConversationPersistence(loaded).save(context, loaded.copy(conversationsById = mapOf("active" to revised)))

        val allMessages = AgentConversationStore.loadAllMessages(context, "active")
        assertEquals(300, allMessages.size)
        assertEquals(UserMessageUi("message-0", editedContent, isEdited = true), allMessages[0])
        assertEquals(AgentMessageUi("message-1", "新回答"), allMessages[1])
        assertEquals(messages.drop(2), allMessages.drop(2))
        assertEquals(setOf("active"), AgentConversationStore.searchConversationIds(context, "新回答"))
    }

    @Test
    fun aNewOffscreenRevisionWithAMissingTargetRollsBackWithoutRejectingOldMetadata() = runBlocking {
        val original = state("active").copy(
            roleplay = RoleplayBinding("character", "{}", "旅人"),
            roleplayMessages = RoleplayMessageState(revisions = mapOf(
                "legacy-missing" to RoleplayReplyRevision("旧正文", listOf("旧正文"), 0),
            )),
        )
        AgentConversationPersistence().save(context, snapshot(mapOf("active" to original)))
        val loaded = kotlinx.coroutines.runBlocking { AgentConversationStore.loadForUi(context) }
        val persistence = AgentConversationPersistence(loaded)
        val current = loaded.conversationsById.getValue("active")
        val revised = current.copy(roleplayMessages = current.roleplayMessages.copy(revisions =
            current.roleplayMessages.revisions + ("missing-target" to RoleplayReplyRevision("原文", listOf("原文", "修改"), 1))))
        var failed = false
        try {
            persistence.save(context, loaded.copy(conversationsById = mapOf("active" to revised), titles = mapOf("active" to "不应提交")))
        } catch (_: IllegalStateException) {
            failed = true
        }

        assertTrue(failed)
        val restored = AgentConversationStore.loadConversation(context, "active")!!
        assertEquals(current.roleplayMessages, restored.roleplayMessages)
        assertEquals("active", NexoDatabase.get(context).conversationDao().conversation("active")!!.title)

        persistence.save(context, loaded.copy(titles = mapOf("active" to "合法改名")))
        assertEquals("合法改名", NexoDatabase.get(context).conversationDao().conversation("active")!!.title)
        assertEquals(current.roleplayMessages, AgentConversationStore.loadConversation(context, "active")!!.roleplayMessages)
    }

    private fun state(id: String): AgentChatHomeUiState {
        val history = listOf(ConversationMessage(role = "assistant", content = "历史".repeat(12_000)))
        return AgentChatHomeUiState(
            messages = listOf(UserMessageUi("$id-user", "请求"),
                ThinkingMessageUi("$id-thinking", "思考".repeat(12_000), false)),
            history = history, journal = history, input = "", isStreaming = false, thinkingEnabled = false,
        )
    }

    private fun snapshot(states: Map<String, AgentChatHomeUiState>) = AgentConversationStore.Snapshot(
        "active", states, states.keys.associateWith { it }, states.keys.associateWith { 1L },
    )

    private fun installAudit() {
        val sql = NexoDatabase.get(context).getSupportWrapper()
        sql.execSQL("CREATE TABLE mutation_log (table_name TEXT, owner_id TEXT, field TEXT)")
        for ((table, key) in mapOf("conversations" to "id", "conversation_messages" to "id", "conversation_context_checkpoints" to "conversation_id")) {
            for (operation in listOf("INSERT", "UPDATE", "DELETE")) {
                val row = if (operation == "DELETE") "OLD" else "NEW"
                sql.execSQL("CREATE TRIGGER audit_${table}_$operation AFTER $operation ON $table BEGIN " +
                    "INSERT INTO mutation_log VALUES ('$table', $row.$key, ''); END")
            }
        }
        for (operation in listOf("INSERT", "DELETE")) {
            val row = if (operation == "DELETE") "OLD" else "NEW"
            sql.execSQL("CREATE TRIGGER audit_chunks_$operation AFTER $operation ON agent_text_chunks BEGIN " +
                "INSERT INTO mutation_log VALUES ('agent_text_chunks', $row.owner_id, $row.field); END")
        }
    }

    private fun events(table: String, owner: String): Int =
        count("SELECT COUNT(*) FROM mutation_log WHERE table_name = ? AND owner_id = ?", arrayOf(table, owner))

    private fun chunkEvents(owner: String, field: String): Int =
        count("SELECT COUNT(*) FROM mutation_log WHERE table_name = 'agent_text_chunks' AND owner_id = ? AND field = ?", arrayOf(owner, field))

    private fun allEvents(): Int = count("SELECT COUNT(*) FROM mutation_log", emptyArray())

    private fun count(sql: String, args: Array<Any?>): Int = NexoDatabase.get(context).getSupportWrapper()
        .query(sql, args).use { it.moveToFirst(); it.getInt(0) }
}
