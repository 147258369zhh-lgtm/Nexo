package io.github.mangi.nexo.data.db

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The caller provides the Room transaction that makes the validation and rows one snapshot. */
suspend fun ConversationDao.loadBranchPrefix(
    id: String, messageId: String, pageSize: Int, onRow: (ConversationMessageEntity) -> Unit,
): ConversationBranchEntity? {
    require(pageSize > 0)
    val target = branchPoint(id, messageId) ?: error("BRANCH_SOURCE_MESSAGE_MISSING")
    check(target.type == "user" || target.type == "assistant") { "BRANCH_INVALID_POINT" }
    check(messagePrefixCount(id, target.sortIndex) <= 32_000) { "BRANCH_HISTORY_TOO_LARGE" }
    if (target.type == "assistant") {
        check(!hasReplyContinuation(id, target.sortIndex, nextUserMessageIndex(id, target.sortIndex))) {
            "BRANCH_INTERMEDIATE_REPLY"
        }
    }
    var count = 0
    var after = Int.MIN_VALUE.toLong() - 1
    var characters = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val rows = messagePrefixRowsPage(id, after, target.sortIndex, pageSize).map { restoreMessage(it) }
        rows.forEach { row ->
            characters += row.content.length.toLong() + row.imagesJson.length + row.argumentsSummary.orEmpty().length +
                row.resultSummary.orEmpty().length + row.toolsJson.length
        }
        count += rows.size
        check(count <= 32_000 && characters <= 16L * 1024 * 1024) { "BRANCH_HISTORY_TOO_LARGE" }
        rows.forEach(onRow)
        if (rows.size < pageSize) break
        after = rows.last().sortIndex.toLong()
    }
    return branch(id)
}
