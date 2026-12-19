package io.github.mangi.nexo.hook.breeno

import io.github.mangi.nexo.agent.model.ConversationMessage
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

internal data class BreenoTextRequest(
    val runId: String,
    val text: String,
    val imageSnapshot: BreenoRequestImages.Snapshot,
    val recordId: String,
    val originalRecordId: String,
    val sessionId: String,
    val roomId: String,
    val history: List<ConversationMessage> = emptyList(),
    val thinkingEnabledOverride: Boolean? = null,
    val queryPayload: String? = null,
    val queryClientResult: String? = null,
)

internal data class BreenoTextRequestPayload(
    val userText: String,
    val adapterPayload: JSONObject,
)

internal data class BreenoHistoryInsertResult(
    val saved: Boolean,
    val uniqueId: String?,
) {
    companion object {
        val FAILED = BreenoHistoryInsertResult(saved = false, uniqueId = null)
    }
}

/** Shared bounded in-memory trackers for Breeno request deduplication, room claiming, and ACK recovery. */
internal object BreenoHookTrackers {
    const val INJECTED_MARKER_KEY = "nexoAgent"
    const val AGENT_REQUEST_DEDUP_WINDOW_MS = 12_000L
    const val CLAIMED_ROOM_TTL_MS = 120_000L
    const val INJECTED_ANSWER_TTL_MS = 45_000L
    const val NATIVE_DIRECTIVE_SUPPRESS_TTL_MS = 120_000L
    private const val CDM_IMAGE_CACHE_ENTRIES = 16
    private const val CDM_IMAGE_CACHE_ALIASES = 48
    private const val CDM_IMAGE_CACHE_ESTIMATED_CHARS = 2L * 1024L * 1024L
    private const val CDM_IMAGE_CACHE_TTL_MS = 30_000L
    private const val HANDLED_RUN_ID_CAPACITY = 64
    private const val HANDLED_RUN_ID_TTL_MS = 12L * 60L * 60L * 1000L
    private const val PENDING_ACK_CAPACITY = 32
    private const val PENDING_ACK_RESCAN_ATTEMPTS = 3

    val cdmImageCache = BreenoRequestImages.SnapshotCache(
        maxEntries = CDM_IMAGE_CACHE_ENTRIES,
        maxAliases = CDM_IMAGE_CACHE_ALIASES,
        maxEstimatedChars = CDM_IMAGE_CACHE_ESTIMATED_CHARS,
        ttlMillis = CDM_IMAGE_CACHE_TTL_MS,
    )
    val pendingClientImageCache = BreenoRequestImages.SnapshotCache(
        maxEntries = CDM_IMAGE_CACHE_ENTRIES,
        maxAliases = CDM_IMAGE_CACHE_ALIASES,
        maxEstimatedChars = CDM_IMAGE_CACHE_ESTIMATED_CHARS,
        ttlMillis = CDM_IMAGE_CACHE_TTL_MS,
    )
    val handledRuntimeRunIds = BoundedRunIdSet(
        capacity = HANDLED_RUN_ID_CAPACITY,
        ttlMillis = HANDLED_RUN_ID_TTL_MS,
    )
    val acknowledgeableRuntimeRunIds = BoundedRunIdSet(
        capacity = HANDLED_RUN_ID_CAPACITY,
        ttlMillis = HANDLED_RUN_ID_TTL_MS,
    )
    val pendingRuntimeAcks = PendingAckState(
        capacity = PENDING_ACK_CAPACITY,
        rescanAttempts = PENDING_ACK_RESCAN_ATTEMPTS,
    )
    val historyPersistenceInFlight = BoundedRunIdSet(
        capacity = HANDLED_RUN_ID_CAPACITY,
        ttlMillis = HANDLED_RUN_ID_TTL_MS,
    )
    val startedAgentRequests = ConcurrentHashMap<String, Long>()
    val claimedAgentRooms = ConcurrentHashMap<String, Long>()
    val injectedAnswerSignatures = ConcurrentHashMap<String, Long>()

    @Volatile
    var lastBreenoThinkingEnabledOverride: Boolean? = null

    fun newCompactId(): String = UUID.randomUUID().toString().replace("-", "")

    fun markRunDelivered(runId: String): Boolean = runId.isBlank() || handledRuntimeRunIds.add(runId)

    fun markAgentRequestStarted(key: String): Boolean {
        val now = System.currentTimeMillis()
        pruneTimedMap(startedAgentRequests, now, AGENT_REQUEST_DEDUP_WINDOW_MS)
        val previous = startedAgentRequests.putIfAbsent(key, now)
        return previous == null || now - previous > AGENT_REQUEST_DEDUP_WINDOW_MS
    }

    fun agentRequestKey(request: BreenoTextRequest, prompt: String): String {
        val anchor = request.roomId
            .ifBlank { request.recordId }
            .ifBlank { request.originalRecordId }
            .ifBlank { request.sessionId }
        return breenoRequestDedupKey(
            anchor = anchor.ifBlank { "global" },
            prompt = prompt.trim(),
        )
    }

    fun rememberClaimedAgentRoom(roomId: String) {
        val now = System.currentTimeMillis()
        pruneTimedMap(claimedAgentRooms, now, CLAIMED_ROOM_TTL_MS)
        claimedAgentRooms[roomId] = now
    }

    fun isClaimedAgentRoom(roomId: String, ttlMs: Long = CLAIMED_ROOM_TTL_MS): Boolean {
        val now = System.currentTimeMillis()
        pruneTimedMap(claimedAgentRooms, now, ttlMs)
        val claimedAt = claimedAgentRooms[roomId] ?: return false
        return now - claimedAt <= ttlMs
    }

    fun rememberInjectedAnswer(request: BreenoTextRequest, content: String) {
        val roomId = request.roomId.ifBlank { return }
        val now = System.currentTimeMillis()
        pruneTimedMap(injectedAnswerSignatures, now, INJECTED_ANSWER_TTL_MS)
        injectedAnswerSignatures[answerSignature(roomId, content)] = now
    }

    fun isOwnInjectedAnswer(roomId: String, content: String): Boolean {
        val now = System.currentTimeMillis()
        pruneTimedMap(injectedAnswerSignatures, now, INJECTED_ANSWER_TTL_MS)
        val injectedAt = injectedAnswerSignatures[answerSignature(roomId, content)] ?: return false
        return now - injectedAt <= INJECTED_ANSWER_TTL_MS
    }

    private fun answerSignature(roomId: String, content: String): String =
        "$roomId:${content.length}:${content.hashCode()}"

    private fun pruneTimedMap(map: ConcurrentHashMap<String, Long>, now: Long, ttlMs: Long) {
        map.entries.removeIf { (_, createdAt) -> now - createdAt > ttlMs }
        if (map.size > 256) map.clear()
    }
}

internal class PendingAckState(
    private val capacity: Int,
    private val rescanAttempts: Int,
) {
    init {
        require(capacity > 0)
        require(rescanAttempts > 0)
    }

    enum class EnqueueResult {
        ADDED,
        DUPLICATE,
        OVERFLOW,
    }

    private val pendingRunIds = LinkedHashSet<String>()
    private var remainingRescanAttempts = 0

    @Synchronized
    fun enqueue(runId: String): EnqueueResult {
        require(runId.isNotBlank())
        if (runId in pendingRunIds) return EnqueueResult.DUPLICATE
        if (pendingRunIds.size >= capacity) {
            remainingRescanAttempts = maxOf(remainingRescanAttempts, rescanAttempts)
            return EnqueueResult.OVERFLOW
        }
        pendingRunIds += runId
        return EnqueueResult.ADDED
    }

    @Synchronized
    fun poll(): String? {
        val iterator = pendingRunIds.iterator()
        if (!iterator.hasNext()) return null
        return iterator.next().also { iterator.remove() }
    }

    @Synchronized
    fun requestRescan() {
        remainingRescanAttempts = maxOf(remainingRescanAttempts, rescanAttempts)
    }

    @Synchronized
    fun takeRescanRequest(): Boolean {
        if (remainingRescanAttempts == 0) return false
        remainingRescanAttempts--
        return true
    }

    @Synchronized
    fun clearRescanRequests() {
        remainingRescanAttempts = 0
    }

    @Synchronized
    fun pendingCount(): Int = pendingRunIds.size

    @Synchronized
    fun hasWork(): Boolean = pendingRunIds.isNotEmpty() || remainingRescanAttempts > 0
}

internal class BoundedRunIdSet(
    private val capacity: Int,
    private val ttlMillis: Long = Long.MAX_VALUE,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    init {
        require(capacity > 0)
        require(ttlMillis > 0L)
    }

    private val runIds = LinkedHashMap<String, Long>(capacity, 0.75f, true)

    @Synchronized
    fun add(runId: String): Boolean {
        require(runId.isNotBlank())
        val now = nowMillis()
        purgeExpired(now)
        if (runIds[runId] != null) {
            runIds[runId] = now
            return false
        }
        if (runIds.size >= capacity) {
            val iterator = runIds.entries.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        runIds[runId] = now
        return true
    }

    @Synchronized
    fun contains(runId: String): Boolean {
        purgeExpired(nowMillis())
        return runIds.containsKey(runId)
    }

    @Synchronized
    fun remove(runId: String) {
        runIds.remove(runId)
    }

    @Synchronized
    fun size(): Int {
        purgeExpired(nowMillis())
        return runIds.size
    }

    private fun purgeExpired(now: Long) {
        val iterator = runIds.entries.iterator()
        while (iterator.hasNext()) {
            val recordedAt = iterator.next().value
            if (now >= recordedAt && now - recordedAt >= ttlMillis) {
                iterator.remove()
            }
        }
    }
}

internal fun breenoRequestDedupKey(anchor: String, prompt: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.updateFramed(anchor)
    digest.updateFramed(prompt)
    val bytes = digest.digest()
    val chars = CharArray(bytes.size * 2)
    val hex = "0123456789abcdef"
    bytes.forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        chars[index * 2] = hex[value ushr 4]
        chars[index * 2 + 1] = hex[value and 0x0f]
    }
    return chars.concatToString()
}

internal class BoundedRetryBudget(private val maxAttempts: Int) {
    private val attempts = AtomicInteger(0)

    init {
        require(maxAttempts > 0)
    }

    fun tryAcquire(): Boolean {
        while (true) {
            val current = attempts.get()
            if (current >= maxAttempts) return false
            if (attempts.compareAndSet(current, current + 1)) return true
        }
    }

    fun reset() {
        attempts.set(0)
    }
}

private fun MessageDigest.updateFramed(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    update((bytes.size ushr 24).toByte())
    update((bytes.size ushr 16).toByte())
    update((bytes.size ushr 8).toByte())
    update(bytes.size.toByte())
    update(bytes)
}

internal class TaskAdmissionGate {
    private val latch = CountDownLatch(1)
    private val state = AtomicInteger(WAITING)

    fun admit() {
        if (state.compareAndSet(WAITING, ADMITTED)) {
            latch.countDown()
        }
    }

    fun cancel() {
        if (state.compareAndSet(WAITING, CANCELLED)) {
            latch.countDown()
        }
    }

    fun awaitAdmission(): Boolean =
        try {
            latch.await()
            state.get() == ADMITTED
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    private companion object {
        const val WAITING = 0
        const val ADMITTED = 1
        const val CANCELLED = 2
    }
}
