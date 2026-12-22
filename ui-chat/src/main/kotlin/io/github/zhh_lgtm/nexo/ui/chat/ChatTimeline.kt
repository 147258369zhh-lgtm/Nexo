package io.github.zhh_lgtm.nexo.ui.chat

/** Presentation facts supplied by the host while messages and persistence retain their existing types. */
interface ChatTimelineMessageFields<in T : Any> {
    fun id(message: T): String
    fun kind(message: T): ChatTimelineMessageKind
    fun isStreaming(message: T): Boolean
}

enum class ChatTimelineMessageKind {
    USER, ASSISTANT, THINKING, TOOL, OTHER;

    internal val isWorkProcess: Boolean get() = this == THINKING || this == TOOL
    internal val canStream: Boolean get() = this == ASSISTANT || this == THINKING
}

sealed interface AgentTimelineEntry<out T : Any> {
    val key: String

    data class Message<T : Any>(
        override val key: String,
        val message: T,
    ) : AgentTimelineEntry<T>

    data class WorkProcess<T : Any>(
        override val key: String,
        val messages: List<T>,
        val group: String? = null,
    ) : AgentTimelineEntry<T>
}

/**
 * 投影层只替换真正变化的消息实例；工作过程分组若成员实例全部未变，就复用上一版条目，
 * 让已结束的分组在正文流式刷新时保持参数同一性并跳过重组。
 */
fun <T : Any> List<T>.toTimelineEntries(
    fields: ChatTimelineMessageFields<T>,
    previous: List<AgentTimelineEntry<T>> = emptyList(),
    workGroups: Map<String, String?> = emptyMap(),
): List<AgentTimelineEntry<T>> = buildList {
    val previousWorkByMessageId = buildMap {
        for (entry in previous) {
            if (entry is AgentTimelineEntry.WorkProcess) {
                for (message in entry.messages) put(fields.id(message), entry)
            }
        }
    }
    val workMessages = mutableListOf<T>()

    fun flushWorkProcess() {
        if (workMessages.isEmpty()) return
        // 历史页可能从同一工作过程的中间开始；前插补齐后保留已显示分组的身份和滚动锚点。
        val firstId = fields.id(workMessages.first())
        val group = workGroups[firstId]
        val messageIds = workMessages.mapTo(HashSet(), fields::id)
        val previousEntry = workMessages.firstNotNullOfOrNull { previousWorkByMessageId[fields.id(it)] }
            ?.takeIf { entry -> entry.group == group && entry.messages.all { fields.id(it) in messageIds } }
        val key = previousEntry?.key ?: "work-$firstId"
        val reusable = previousEntry?.takeIf { entry ->
            entry.messages.size == workMessages.size &&
                entry.messages.indices.all { index -> entry.messages[index] === workMessages[index] }
        }
        add(reusable ?: AgentTimelineEntry.WorkProcess(key = key, messages = workMessages.toList(), group = group))
        workMessages.clear()
    }

    this@toTimelineEntries.forEach { message ->
        if (fields.kind(message).isWorkProcess) {
            if (workMessages.isNotEmpty() && workGroups[fields.id(workMessages.last())] != workGroups[fields.id(message)]) {
                flushWorkProcess()
            }
            workMessages += message
        } else {
            flushWorkProcess()
            add(AgentTimelineEntry.Message(fields.id(message), message))
        }
    }
    flushWorkProcess()
}

class ChatTimelineProjection<T : Any> internal constructor(
    internal val messages: List<T>,
    internal val workGroups: Map<String, String?>,
    val entries: List<AgentTimelineEntry<T>>,
    // A same-ID tail replacement cannot change timeline keys, indexes or user questions.
    val structure: List<AgentTimelineEntry<T>> = entries,
    val streamingMessageIds: Set<String>,
)

/** Reuse the structural projection when only existing streaming messages change. */
fun <T : Any> projectChatTimeline(
    messages: List<T>,
    workGroups: Map<String, String?>,
    previous: ChatTimelineProjection<T>?,
    fields: ChatTimelineMessageFields<T>,
): ChatTimelineProjection<T> {
    if (previous != null && workGroups == previous.workGroups && messages.size == previous.messages.size) {
        val prior = previous.messages
        if (messages is TailOverlayList && prior is TailOverlayList && messages.prefix === prior.prefix) {
            val tail = messages.tail
            val old = prior.tail
            val id = fields.id(tail)
            if (id == fields.id(old) && fields.kind(tail).let { it.canStream && it == fields.kind(old) }) {
                val last = previous.entries.last()
                val updated = when (last) {
                    is AgentTimelineEntry.Message -> last.copy(message = tail)
                    is AgentTimelineEntry.WorkProcess -> last.copy(messages = last.messages.withTimelineTail(tail))
                }
                val ids = previous.streamingMessageIds
                return ChatTimelineProjection(
                    messages, workGroups, previous.entries.withTimelineTail(updated), previous.structure,
                    when {
                        fields.isStreaming(tail) == fields.isStreaming(old) -> ids
                        fields.isStreaming(tail) -> ids + id
                        else -> ids - id
                    },
                )
            }
        }
        val changed = HashMap<String, T>()
        var compatible = true
        for (index in messages.indices) {
            val current = messages[index]
            val old = previous.messages[index]
            if (current === old) continue
            if (fields.id(current) != fields.id(old) || fields.kind(current) != fields.kind(old) ||
                !fields.kind(current).canStream || !(fields.isStreaming(old) || fields.isStreaming(current))) {
                compatible = false
                break
            }
            changed[fields.id(current)] = current
        }
        if (compatible) {
            val entries = previous.entries.map { entry ->
                when (entry) {
                    is AgentTimelineEntry.Message -> changed[entry.key]?.let { entry.copy(message = it) } ?: entry
                    is AgentTimelineEntry.WorkProcess -> {
                        if (entry.messages.none { fields.id(it) in changed }) entry
                        else entry.copy(messages = entry.messages.map { changed[fields.id(it)] ?: it })
                    }
                }
            }
            val ids = previous.streamingMessageIds
            val updatedIds = if (changed.all { (id, item) -> fields.isStreaming(item) == (id in ids) }) ids
                else messages.streamingIds(fields)
            return ChatTimelineProjection(messages, workGroups, entries, previous.structure, updatedIds)
        }
    }
    return ChatTimelineProjection(
        messages,
        workGroups,
        messages.toTimelineEntries(fields, previous?.entries.orEmpty(), workGroups),
        streamingMessageIds = messages.streamingIds(fields),
    )
}

private fun <T> List<T>.withTimelineTail(tail: T): List<T> =
    TailOverlayList((this as? TailOverlayList)?.prefix ?: subList(0, lastIndex), tail)

private fun <T : Any> List<T>.streamingIds(fields: ChatTimelineMessageFields<T>): Set<String> =
    mapNotNullTo(mutableSetOf()) { message ->
        if (fields.isStreaming(message)) fields.id(message) else null
    }

/**
 * 一轮对话（两条用户消息之间）里最后一条 Agent 正文视为最终结果，其余为中间步骤。
 * 流式传输期间当前轮次尚未结束，最后一轮不标记，等传输结束后复制按钮才出现；
 * 之前已结束轮次的最终结果不受影响。
 */
fun <T : Any> resolveFinalResultMessageIds(
    messages: List<T>,
    fields: ChatTimelineMessageFields<T>,
    isStreaming: Boolean = false,
): Set<String> {
    val ids = LinkedHashSet<String>()
    var lastAgentMessageId: String? = null
    messages.forEach { message ->
        when (fields.kind(message)) {
            ChatTimelineMessageKind.USER -> {
                lastAgentMessageId?.let(ids::add)
                lastAgentMessageId = null
            }
            ChatTimelineMessageKind.ASSISTANT -> lastAgentMessageId = fields.id(message)
            else -> Unit
        }
    }
    if (!isStreaming) {
        lastAgentMessageId?.let(ids::add)
    }
    return ids
}
