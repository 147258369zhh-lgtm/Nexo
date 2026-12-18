package io.github.mangi.nexo.fork.conversations

import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import android.content.Context

internal object ConversationExtensionRepository : ConversationOrganizationStore<ConversationExtensionDatabase>(
    { context -> ConversationExtensionDatabase.get(context) },
    ConversationExtensionDatabase::conversationExtensionDao,
) {
    suspend fun compactionBinding(context: Context, conversationId: String): io.github.mangi.nexo.data.model.ModelRoleBinding? =
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .extension(conversationId)
            ?.let { extension ->
                extension.compactionModelId?.let { modelId ->
                    io.github.mangi.nexo.data.model.ModelRoleBinding(
                        modelId = modelId,
                        providerId = extension.compactionProviderId,
                    )
                }
            }

    suspend fun setCompactionBinding(
        context: Context,
        conversationId: String,
        binding: io.github.mangi.nexo.data.model.ModelRoleBinding?,
        now: Long = System.currentTimeMillis(),
    ) {
        val updated = ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .setCompactionBinding(conversationId, binding?.modelId, binding?.providerId, now)
        if (updated == 0) throw ConversationFolderException("CONVERSATION_NOT_FOUND")
    }

    suspend fun scanSemanticCandidatesNow(
        context: Context,
        now: Long = System.currentTimeMillis(),
        includeIdle: Boolean = false,
    ): ConversationArchiveScanner.SemanticScanResult {
        val db = ConversationExtensionDatabase.get(context)
        val runtime = AgentRuntimeClient(context, AndroidAgentLogger)
        return ConversationArchiveScanner(
            db, db.conversationExtensionDao(), db.conversationDao(), SemanticConversationArchiveClassifier(),
        ) {
            activeArchiveConversationIds(runtime.queryActiveRunsSuspend())
        }.scan(context, now, includeIdle)
    }
}

internal fun activeArchiveConversationIds(query: AgentRuntimeClient.ActiveRunsQuery): Set<String> =
    when (query) {
        is AgentRuntimeClient.ActiveRunsQuery.Known -> query.runs.mapTo(hashSetOf()) { it.conversationId }
        AgentRuntimeClient.ActiveRunsQuery.Unavailable -> error("RUNTIME_PRESENCE_UNAVAILABLE")
    }
