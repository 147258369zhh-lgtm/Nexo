package io.github.mangi.nexo.agent.model

/** Merge a delivered run once, retaining ownership and privacy across compaction and replay. */
object RuntimeHistoryMerge {
    data class Result(
        val history: List<ConversationMessage>,
        val journal: List<ConversationMessage>,
        val appliedRunIds: List<String>,
    )

    fun apply(
        previous: List<ConversationMessage>,
        journal: List<ConversationMessage>,
        appliedRunIds: List<String>,
        runId: String,
        additions: List<ConversationMessage>,
        snapshot: AgentContextSnapshot?,
        retainPendingSupplements: Boolean,
        onDeviceOnly: Boolean?,
        userMessages: () -> Sequence<ConversationMessage>,
    ): Result? {
        if (runId in appliedRunIds) return null
        val validSnapshot = snapshot?.takeIf { it.operationId == runId }
        val accepted = userMessages().filter { it.messageId.startsWith("user-$runId-supplement-") }.toList()
        val restricted = onDeviceOnly == true || additions.any { it.onDeviceOnly == true ||
            (it.role == "user" && it.onDeviceOnly == null && AuxiliaryHistoryPrivacy.legacyUserRequiresDevice(it)) } ||
            validSnapshot?.messages.orEmpty().any { it.historyRunId == runId && it.onDeviceOnly == true } ||
            accepted.any { AuxiliaryHistoryPrivacy.legacyUserRequiresDevice(ConversationMessage("user", it.content)) }
        fun tag(message: ConversationMessage) =
            if ((!restricted && onDeviceOnly == null) || (message.historyRunId.isNotEmpty() && message.historyRunId != runId)) message
            else message.copy(historyRunId = runId, onDeviceOnly = restricted)
        fun protectOwner(message: ConversationMessage) =
            if (restricted && (message.historyRunId == runId || message.messageId == "user-$runId" ||
                    message.messageId.startsWith("user-$runId-supplement-")))
                tag(message) else message
        val original = previous.map(::protectOwner)
        val attributed = additions.map(::tag)
        val consumedSupplements = maxOf(additions.count { it.role == "user" }, validSnapshot?.consumedSupplementCount ?: 0)
        val pendingSupplements = if (!retainPendingSupplements) emptyList() else accepted
            .sortedBy { it.messageId.substringAfterLast('-').toIntOrNull() ?: 0 }
            .drop(consumedSupplements)
            .map { tag(AgentConversationCodec.durableUserMessage(it.content, emptyList()).copy(messageId = it.messageId)) }
        val history = if (validSnapshot != null) {
            val currentTurns = previous.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 }
            val extra = (currentTurns - validSnapshot.consumedUserTurns).coerceAtLeast(0)
            val users = previous.indices.filter { previous[it].role == "user" }
            val laterHistory = if (extra > 0) previous.drop(users.takeLast(extra).first()) else emptyList()
            // 快照与 transcript 独立落盘；崩溃时仍须接上快照之后已完成的批次。
            val covered = validSnapshot.consumedTranscriptMessages ?: additions.size
            require(covered in 0..additions.size || additions.isEmpty()) { "Invalid context transcript boundary" }
            validSnapshot.messages.map(::protectOwner) + attributed.drop(covered) + laterHistory.map(::protectOwner) + pendingSupplements
        } else original + attributed + pendingSupplements
        return Result(
            history = history,
            journal = journal.ifEmpty { previous }.map(::protectOwner) + attributed + pendingSupplements,
            appliedRunIds = appliedRunIds + runId,
        )
    }
}
