package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.ConversationMessage
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 会话内 Subagent 实例上下文缓存，供主 Agent 通过 `resume` 续接已有的 Subagent。
 */
object SubagentSessionStore {
    private const val MAX_CONVERSATIONS = 16
    private const val MAX_AGENTS_PER_CONVERSATION = 16
    private const val MAX_HISTORY_MESSAGES = 64
    private const val MAX_HISTORY_CHARS = 1_000_000L

    class Entry(
        val subagentId: String,
        val profile: SubagentProfile,
        @Volatile var history: List<ConversationMessage> = emptyList(),
        val running: AtomicBoolean = AtomicBoolean(false),
    )

    private class ConversationBucket {
        val entries = object : LinkedHashMap<String, Entry>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
                size > MAX_AGENTS_PER_CONVERSATION && eldest?.value?.running?.get() != true
        }
    }

    interface Persistence {
        fun load(conversationKey: String, subagentId: String): Entry?
        fun save(conversationKey: String, entry: Entry)
    }

    private val lock = Any()
    private var persistence: Persistence? = null

    fun configurePersistence(storage: Persistence) = synchronized(lock) {
        if (persistence == null) {
            // Preserve sessions created before the Android host was initialized.
            buckets.forEach { (conversation, bucket) ->
                bucket.entries.values.forEach { storage.save(conversation, it) }
            }
            buckets.clear()
            persistence = storage
        }
    }
    internal fun resetPersistenceForTest() = synchronized(lock) {
        persistence = null
        active.clear()
        buckets.clear()
    }

    // Running attempts must outlive eviction of the conversation's resumable history.
    private val active = mutableMapOf<Pair<String, String>, Entry>()
    private val buckets = object : LinkedHashMap<String, ConversationBucket>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ConversationBucket>?,
        ): Boolean = size > MAX_CONVERSATIONS
    }

    fun create(conversationKey: String, profile: SubagentProfile): Entry = synchronized(lock) {
        val id = "sub_${UUID.randomUUID().toString().replace("-", "")}"
        val entry = Entry(subagentId = id, profile = profile, running = AtomicBoolean(true))
        active[conversationKey to id] = entry
        entry
    }

    fun get(conversationKey: String, subagentId: String): Entry? = synchronized(lock) {
        active[conversationKey to subagentId]
            ?: persistence?.load(conversationKey, subagentId)
            ?: buckets[conversationKey]?.entries?.get(subagentId)
    }

    fun resume(conversationKey: String, previous: Entry): Entry? = synchronized(lock) {
        val id = previous.subagentId
        if (active.containsKey(conversationKey to id)) return null
        val storage = persistence
        val stored = if (storage != null) {
            storage.load(conversationKey, id) ?: return null
        } else {
            val cached = buckets[conversationKey]?.entries ?: return null
            if (cached[id] !== previous) return null
            cached.remove(id) ?: return null
        }
        Entry(id, stored.profile, stored.history, AtomicBoolean(true)).also {
            active[conversationKey to id] = it
        }
    }

    fun complete(
        conversationKey: String,
        attempt: Entry,
        updatedHistory: List<ConversationMessage>,
    ) {
        var start = updatedHistory.size
        var chars = 0L
        for (index in updatedHistory.lastIndex downTo maxOf(0, updatedHistory.size - MAX_HISTORY_MESSAGES)) {
            val message = updatedHistory[index]
            chars += message.content.length.toLong() + message.contentJson.length + message.toolCallsJson.length + message.reasoningContent.length
            if (chars > MAX_HISTORY_CHARS) break
            start = index
        }
        // A retained turn must include its user message; never resume with an orphaned tool result.
        val boundary = (start until updatedHistory.size).firstOrNull { updatedHistory[it].role == "user" }
        val bounded = if (start == 0) updatedHistory.toList()
        else boundary?.let { updatedHistory.subList(it, updatedHistory.size).toList() }.orEmpty()
        synchronized(lock) {
            if (active[conversationKey to attempt.subagentId] !== attempt) return
            attempt.history = bounded
            releaseRunning(conversationKey, attempt)
        }
    }

    fun releaseRunning(conversationKey: String, attempt: Entry) {
        synchronized(lock) {
            if (active[conversationKey to attempt.subagentId] !== attempt) return
            try {
                val storage = persistence
                if (storage != null) storage.save(conversationKey, attempt)
                else buckets.getOrPut(conversationKey) { ConversationBucket() }.entries[attempt.subagentId] = attempt
            } finally {
                active.remove(conversationKey to attempt.subagentId)
                attempt.running.set(false)
            }
        }
    }
}
