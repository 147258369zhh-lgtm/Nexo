package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationStateEntity
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationDraft
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class TaskExecutionHistory<DB : RoomDatabase>(
    private val storage: (Context) -> AutomationEventStore,
    private val receipts: (Context) -> TaskReceiptStore,
    private val wakeupPlan: (Context) -> TaskWakeupPlan,
    private val openCore: (Context) -> DB,
    private val conversations: (DB) -> ConversationDao,
) {
    suspend fun build(
        context: Context,
        runId: String,
    ): TaskExecutionTraceReport? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val db = storage(app)
        val dao = db.tasks
        val (run, definition, events) = db.owner.withTransaction {
            val run = dao.run(runId) ?: return@withTransaction null
            Triple(run, dao.definition(run.definitionId), dao.events(runId))
        } ?: return@withContext null
        val savedOutput = run.resultRef?.takeIf { run.state == AgentTaskState.SUCCEEDED && it.isNotBlank() }
            ?.let { receipts(app).read(it, run.id)?.content }
        TaskTraceProjection.buildFromEntities(run, definition, events, savedOutput, wakeupPlan(app))
    }

    suspend fun buildContinueInChatDraft(
        context: Context,
        runId: String,
    ): ContinueInChatDraft? = build(context, runId)?.let { TaskTraceProjection.draft(it) }

    /**
     * Creates a new conversation seeded with a draft for the given scheduled task run so the user
     * can review and continue the task interactively in chat.
     */
    suspend fun continueInChat(
        context: Context,
        runId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): ContinueInChatResult? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val draft = buildContinueInChatDraft(app, runId) ?: return@withContext null
        val conversationId = "task-followup-${UUID.randomUUID()}"
        val db = openCore(app)
        db.withTransaction {
            val dao = conversations(db)
            dao.insertConversations(
                listOf(
                    ConversationEntity(
                        id = conversationId,
                        title = draft.title,
                        thinkingEnabled = false,
                        createdAt = nowMs,
                        updatedAt = nowMs,
                    ),
                ),
            )
            dao.insertState(ConversationStateEntity(selectedConversationId = conversationId))
        }
        val draftRepo = ConversationDraftRepository.get(app)
        val lease = draftRepo.open(ConversationSubject.chat(conversationId))
        draftRepo.save(lease, ConversationDraft(draft.prompt)).await()
        ContinueInChatResult(conversationId = conversationId, draft = draft)
    }
}
