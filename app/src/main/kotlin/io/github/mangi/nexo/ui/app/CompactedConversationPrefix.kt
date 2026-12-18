package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.model.ConversationMessage

/** Keep an active compacted prefix only when it can be aligned to a known raw message. */
internal object CompactedConversationPrefix {
    fun atBoundary(
        active: List<ConversationMessage>,
        rawThroughBoundary: List<ConversationMessage>,
        includeBoundary: Boolean,
    ): List<ConversationMessage>? {
        val boundary = rawThroughBoundary.lastOrNull() ?: return null
        if (rawThroughBoundary.any { it.contextSummary || it.compactedUserTurns != 0 }) return null
        // Legacy entries without stable IDs must be an unambiguous exact match in both histories.
        val matches: (ConversationMessage) -> Boolean = { message ->
            message.role == boundary.role && !message.contextSummary &&
                if (boundary.messageId.isNotBlank()) message.messageId == boundary.messageId
                else message.content == boundary.content && message.contentJson == boundary.contentJson
        }
        if (rawThroughBoundary.count(matches) != 1) return null
        val index = active.indices.filter { matches(active[it]) }.singleOrNull() ?: return null
        val candidate = active.take(if (includeBoundary) index + 1 else index)
        val raw = if (includeBoundary) rawThroughBoundary else rawThroughBoundary.dropLast(1)
        val rawUsers = raw.filter { it.role == "user" }
        var consumed = 0
        var compacted = false
        for (message in candidate) {
            if (message.contextSummary) {
                val covered = message.compactedUserTurns
                val through = message.summaryThroughUserTurn
                if (covered < 0 || through < covered || through > rawUsers.size - consumed) return null
                consumed += covered
                compacted = true
            } else {
                if (message.compactedUserTurns != 0) return null
                if (message.role == "user") {
                    val original = rawUsers.getOrNull(consumed++) ?: return null
                    if (original.messageId.isNotBlank() && message.messageId.isNotBlank()) {
                        if (original.messageId != message.messageId) return null
                    } else if (original.content != message.content || original.contentJson != message.contentJson) {
                        return null
                    }
                }
            }
        }
        return candidate.takeIf {
            compacted && consumed == rawUsers.size && AgentConversationBranchPlanner.closedTools(it)
        }
    }
}
