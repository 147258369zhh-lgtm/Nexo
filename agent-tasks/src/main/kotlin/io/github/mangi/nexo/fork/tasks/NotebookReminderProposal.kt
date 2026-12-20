package io.github.mangi.nexo.fork.tasks

import org.json.JSONObject

/**
 * When permission mode != FULL_ACCESS (or auto-reminders disabled), route extracted
 * reminders into the Proactive Proposal Inbox instead of silently dropping them.
 */
suspend fun ProactiveProposalStore.emitNotebookReminderProposal(
    noteId: String,
    quote: String,
    dueAt: Long?,
    zoneId: String,
): ProactiveProposalEntity? {
    val cleanQuote = quote.trim()
    if (cleanQuote.isEmpty()) return null
    val payload = JSONObject()
        .put("noteId", noteId)
        .put("quote", cleanQuote.take(200))
        .put("zoneId", zoneId)
        .apply { if (dueAt != null) put("dueAt", dueAt) }
        .toString()
    val dedup = "notebook:$noteId:${dueAt ?: 0L}:${cleanQuote.hashCode()}"
    val draft = ProactiveProposalDraft(
        dedupKey = dedup,
        category = ProactiveProposalCategory.NOTEBOOK,
        urgency = ProactiveProposalUrgency.NORMAL,
        title = "笔记提醒建议",
        shortSummary = cleanQuote.take(12),
        actionType = ProactiveActions.ACTION_CREATE_REMINDER_TASK,
        actionPayloadJson = payload,
        ttlMs = 72L * 60L * 60L * 1_000L,
        cooldownMs = 12L * 60L * 60L * 1_000L,
    )
    return runCatching {
        submit(draft, allowHeadsUpNotification = false).proposal
    }.getOrNull()
}
