package io.github.zhh_lgtm.nexo.run

/** Chat composer queue rules. The caller owns run admission and publishes the resulting state. */
class ChatMessageQueue<T : Any>(
    private val itemId: (T) -> String,
    private val isInterrupt: (T) -> Boolean,
    private val markInterrupt: (T, Boolean) -> T,
) {
    data class Selection<T : Any>(val queue: List<T>, val candidate: T?)

    fun enqueue(queue: List<T>, item: T): List<T> =
        if (isInterrupt(item)) listOf(item) + resetInterrupts(queue) else queue + item

    /** When idle, select without removing the item; a new run may still reject it. */
    fun promoteToInterrupt(
        queue: List<T>,
        id: String,
        isStreaming: Boolean,
        isCompacting: Boolean,
    ): Selection<T> {
        if (isCompacting) return Selection(queue, null)
        val target = queue.firstOrNull { itemId(it) == id } ?: return Selection(queue, null)
        if (!isStreaming) return Selection(queue, target)
        val promoted = markInterrupt(target, true)
        return Selection(listOf(promoted) + resetInterrupts(queue.filterNot { itemId(it) == id }), promoted)
    }

    fun recall(queue: List<T>, id: String): Selection<T> {
        val target = queue.firstOrNull { itemId(it) == id } ?: return Selection(queue, null)
        return Selection(queue.filterNot { itemId(it) == id }, target)
    }

    fun remove(queue: List<T>, id: String): List<T> =
        if (queue.none { itemId(it) == id }) queue else queue.filterNot { itemId(it) == id }

    fun clearInterruptFlags(queue: List<T>): List<T> =
        if (queue.none(isInterrupt)) queue else resetInterrupts(queue)

    /** A user stop demotes any interrupt and leaves all messages queued for manual action. */
    fun nextToSendAfterRun(queue: List<T>, stoppedByUser: Boolean): Selection<T> =
        if (stoppedByUser) Selection(clearInterruptFlags(queue), null) else Selection(queue, queue.firstOrNull())

    private fun resetInterrupts(queue: List<T>): List<T> = queue.map { markInterrupt(it, false) }
}

/** Restores a recalled draft over unsent composer text and attachments. */
data class ChatQueueDraft<I, F>(
    val text: String,
    val images: List<I>,
    val files: List<F>,
    val selectedSkillIds: List<String>,
) {
    fun restoreOver(
        currentText: String,
        currentImages: List<I>,
        currentFiles: List<F>,
        imageId: (I) -> String,
        fileId: (F) -> String,
    ): ChatQueueDraft<I, F> = copy(
        text = when {
            currentText.isBlank() -> text
            text.isBlank() -> currentText
            else -> currentText.trimEnd() + "\n" + text
        },
        images = (currentImages + images).distinctBy(imageId),
        files = (currentFiles + files).distinctBy(fileId),
    )
}
