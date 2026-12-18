package io.github.mangi.nexo.fork.a2a

import kotlin.math.abs

enum class ImGatewayChannel(val wireValue: String, val labelZh: String) {
    FEISHU("feishu", "飞书"),
    TELEGRAM("telegram", "Telegram"),
    WEBHOOK("webhook", "Webhook"),
    ;

    val secretAlias: String get() = "im-gw-secret-$wireValue"

    companion object {
        fun fromWireValue(value: String?): ImGatewayChannel? =
            if (value.isNullOrBlank()) null
            else entries.firstOrNull {
                it.wireValue.equals(value.trim(), ignoreCase = true) ||
                    it.name.equals(value.trim(), ignoreCase = true)
            }
    }
}

data class ImGatewayConfigSnapshot(
    val enabled: Boolean = false,
    val activeChannel: ImGatewayChannel = ImGatewayChannel.WEBHOOK,
    val enabledChannels: Set<ImGatewayChannel> = emptySet(),
    val allowedSendersByChannel: Map<ImGatewayChannel, Set<String>> = emptyMap(),
    val allowedChatsByChannel: Map<ImGatewayChannel, Set<String>> = emptyMap(),
    val outboundWebhookUrl: String? = null,
    val artifactRelayEnabled: Boolean = false,
    val configuredSecretChannels: Set<ImGatewayChannel> = emptySet(),
) {
    val totalAllowlistedSenders: Int get() = allowedSendersByChannel.values.sumOf { it.size }
    fun allowedSenders(channel: ImGatewayChannel): Set<String> = allowedSendersByChannel[channel].orEmpty()
    fun allowedChats(channel: ImGatewayChannel): Set<String> = allowedChatsByChannel[channel].orEmpty()
    fun isChannelEnabled(channel: ImGatewayChannel): Boolean = enabled && channel in enabledChannels
    fun hasVerificationSecret(channel: ImGatewayChannel): Boolean = channel in configuredSecretChannels

    /** Fail-closed allowlist: sender must match; if chats are configured, chat must also match. */
    fun isSenderAllowed(channel: ImGatewayChannel, senderId: String, chatId: String? = null): Boolean {
        val cleanSender = senderId.trim()
        if (cleanSender.isEmpty()) return false
        val senders = allowedSendersByChannel[channel].orEmpty()
        if (senders.isEmpty() || cleanSender !in senders) return false
        val chats = allowedChatsByChannel[channel].orEmpty()
        if (chats.isEmpty()) return true
        val cleanChat = chatId?.trim().orEmpty()
        return cleanChat.isNotEmpty() && cleanChat in chats
    }
}

sealed interface ImReplayCheckResult {
    data object Accepted : ImReplayCheckResult
    data class Rejected(val code: String, val message: String) : ImReplayCheckResult
}

/** Bounded thread-safe replay-nonce cache enforcing a ±300s (5-minute) timestamp window. */
class ImReplayNonceCache(
    private val maxSkewSeconds: Long = DEFAULT_WINDOW_SECONDS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1_000L },
) {
    init {
        require(maxSkewSeconds in 1L..3_600L) { "maxSkewSeconds must be in 1..3600" }
        require(maxEntries in 16..65_536) { "maxEntries must be in 16..65536" }
    }

    private val lock = Any()
    private val seen = LinkedHashMap<String, Long>(minOf(maxEntries, 256))

    fun checkAndRecord(channel: ImGatewayChannel, timestampSeconds: Long, nonce: String): ImReplayCheckResult {
        val cleanNonce = nonce.trim()
        if (cleanNonce.length !in MIN_NONCE_LENGTH..MAX_NONCE_LENGTH) {
            return ImReplayCheckResult.Rejected(CODE_INVALID_NONCE, "Invalid replay nonce length")
        }
        val nowSeconds = clockSeconds()
        if (timestampSeconds <= 0L || abs(nowSeconds - timestampSeconds) > maxSkewSeconds) {
            return ImReplayCheckResult.Rejected(
                CODE_TIMESTAMP_OUT_OF_WINDOW,
                "Request timestamp outside allowed ±${maxSkewSeconds}s window",
            )
        }
        val key = "${channel.wireValue}\u0000$cleanNonce"
        val expiresAt = timestampSeconds + maxSkewSeconds
        synchronized(lock) {
            val existing = seen[key]
            if (existing != null) {
                if (existing >= nowSeconds) {
                    return ImReplayCheckResult.Rejected(CODE_REPLAY_DETECTED, "Duplicate IM message/nonce rejected")
                }
                seen.remove(key)
            }
            if (seen.size >= maxEntries) {
                val it = seen.entries.iterator()
                while (it.hasNext()) if (it.next().value < nowSeconds) it.remove()
            }
            while (seen.size >= maxEntries) {
                val eldest = seen.keys.firstOrNull() ?: break
                seen.remove(eldest)
            }
            seen[key] = expiresAt
        }
        return ImReplayCheckResult.Accepted
    }

    fun size(): Int = synchronized(lock) { seen.size }
    fun clear() = synchronized(lock) { seen.clear() }

    companion object {
        const val DEFAULT_WINDOW_SECONDS: Long = 300L
        const val DEFAULT_MAX_ENTRIES: Int = 4_096
        const val MIN_NONCE_LENGTH: Int = 4
        const val MAX_NONCE_LENGTH: Int = 160
        const val CODE_INVALID_NONCE: String = "IM_REPLAY_INVALID_NONCE"
        const val CODE_TIMESTAMP_OUT_OF_WINDOW: String = "IM_TIMESTAMP_OUT_OF_WINDOW"
        const val CODE_REPLAY_DETECTED: String = "IM_REPLAY_DETECTED"
    }
}

interface ImGatewayConfigProvider {
    fun snapshot(): ImGatewayConfigSnapshot
    fun loadVerificationSecret(channel: ImGatewayChannel): String?
    fun checkAndRecordReplay(channel: ImGatewayChannel, timestampSeconds: Long, nonce: String): ImReplayCheckResult
}

class InMemoryImGatewayConfigProvider(
    initialSnapshot: ImGatewayConfigSnapshot = ImGatewayConfigSnapshot(),
    initialSecrets: Map<ImGatewayChannel, String> = emptyMap(),
    private val replayCache: ImReplayNonceCache = ImReplayNonceCache(),
) : ImGatewayConfigProvider {
    @Volatile private var currentSnapshot: ImGatewayConfigSnapshot = initialSnapshot
    private val secrets = LinkedHashMap<ImGatewayChannel, String>(initialSecrets)

    @Synchronized
    fun update(snapshot: ImGatewayConfigSnapshot) {
        currentSnapshot = snapshot.copy(configuredSecretChannels = secrets.keys.toSet())
    }

    @Synchronized
    fun setSecret(channel: ImGatewayChannel, secret: String?) {
        val clean = secret?.trim().orEmpty()
        if (clean.isEmpty()) secrets.remove(channel) else secrets[channel] = clean
        currentSnapshot = currentSnapshot.copy(configuredSecretChannels = secrets.keys.toSet())
    }

    @Synchronized
    override fun snapshot(): ImGatewayConfigSnapshot =
        currentSnapshot.copy(configuredSecretChannels = secrets.keys.toSet())

    @Synchronized
    override fun loadVerificationSecret(channel: ImGatewayChannel): String? =
        secrets[channel]?.takeIf(String::isNotBlank)

    override fun checkAndRecordReplay(channel: ImGatewayChannel, timestampSeconds: Long, nonce: String) =
        replayCache.checkAndRecord(channel, timestampSeconds, nonce)
}
