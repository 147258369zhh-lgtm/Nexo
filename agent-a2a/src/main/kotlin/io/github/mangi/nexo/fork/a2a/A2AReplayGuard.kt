package io.github.mangi.nexo.fork.a2a

import kotlin.math.abs

/**
 * Pure-Kotlin anti-replay guard for authenticated A2A inbound requests.
 *
 * - Enforces `X-A2A-Timestamp` (epoch seconds) within `±maxSkewSeconds` (default ±300s).
 * - Enforces per-peer unique `X-A2A-Nonce` backed by a bounded thread-safe ring
 *   (default 4,096 entries, expired-first eviction).
 * - Backward-compatible on loopback-only calls when headers are omitted, strictly validated
 *   whenever headers are present, and mandatory whenever the endpoint is externally exposed.
 */
class A2AReplayGuard(
    private val maxSkewSeconds: Long = DEFAULT_MAX_SKEW_SECONDS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1_000L },
) {
    init {
        require(maxSkewSeconds in 1L..3_600L) { "maxSkewSeconds must be in 1..3600" }
        require(maxEntries in 16..65_536) { "maxEntries must be in 16..65536" }
    }

    sealed interface ReplayCheckResult {
        data object Accepted : ReplayCheckResult

        data class Rejected(
            val code: String,
            val message: String,
        ) : ReplayCheckResult
    }

    private val lock = Any()
    // Maps "<peerId>\u0000<nonce>" -> expiryEpochSeconds in insertion order.
    private val seenNonces = LinkedHashMap<String, Long>(minOf(maxEntries, 256))

    fun validate(
        peerId: String,
        timestampHeader: String?,
        nonceHeader: String?,
        requireHeaders: Boolean,
    ): ReplayCheckResult {
        val rawTimestamp = timestampHeader?.trim().orEmpty()
        val rawNonce = nonceHeader?.trim().orEmpty()
        val bothAbsent = rawTimestamp.isEmpty() && rawNonce.isEmpty()

        if (bothAbsent) {
            return if (requireHeaders) {
                ReplayCheckResult.Rejected(
                    code = CODE_HEADERS_REQUIRED,
                    message = "Missing required $HEADER_TIMESTAMP and $HEADER_NONCE headers",
                )
            } else {
                ReplayCheckResult.Accepted
            }
        }
        if (rawTimestamp.isEmpty() || rawNonce.isEmpty()) {
            return ReplayCheckResult.Rejected(
                code = CODE_INCOMPLETE_HEADERS,
                message = "Both $HEADER_TIMESTAMP and $HEADER_NONCE must be supplied together",
            )
        }

        val timestampSeconds = rawTimestamp.toLongOrNull()
            ?: return ReplayCheckResult.Rejected(
                code = CODE_INVALID_TIMESTAMP,
                message = "Malformed $HEADER_TIMESTAMP header",
            )
        val nowSeconds = clockSeconds()
        if (abs(nowSeconds - timestampSeconds) > maxSkewSeconds) {
            return ReplayCheckResult.Rejected(
                code = CODE_TIMESTAMP_SKEW,
                message = "Request timestamp outside allowed ±${maxSkewSeconds}s window",
            )
        }

        if (rawNonce.length !in MIN_NONCE_LENGTH..MAX_NONCE_LENGTH || !NONCE_PATTERN.matches(rawNonce)) {
            return ReplayCheckResult.Rejected(
                code = CODE_INVALID_NONCE,
                message = "Malformed $HEADER_NONCE header",
            )
        }

        val scopedPeer = peerId.trim().ifEmpty { "anonymous" }
        val compositeKey = "$scopedPeer\u0000$rawNonce"
        val expiresAtSeconds = timestampSeconds + maxSkewSeconds

        synchronized(lock) {
            val existingExpiry = seenNonces[compositeKey]
            if (existingExpiry != null) {
                if (existingExpiry >= nowSeconds) {
                    return ReplayCheckResult.Rejected(
                        code = CODE_NONCE_REUSED,
                        message = "Duplicate A2A request nonce rejected",
                    )
                }
                seenNonces.remove(compositeKey)
            }

            if (seenNonces.size >= maxEntries) {
                evictExpiredLocked(nowSeconds)
            }
            while (seenNonces.size >= maxEntries) {
                val eldestKey = seenNonces.keys.firstOrNull() ?: break
                seenNonces.remove(eldestKey)
            }

            seenNonces[compositeKey] = expiresAtSeconds
        }
        return ReplayCheckResult.Accepted
    }

    fun trackedEntryCount(): Int = synchronized(lock) { seenNonces.size }

    fun clear() = synchronized(lock) { seenNonces.clear() }

    private fun evictExpiredLocked(nowSeconds: Long) {
        val iterator = seenNonces.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value < nowSeconds) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val HEADER_TIMESTAMP: String = "X-A2A-Timestamp"
        const val HEADER_NONCE: String = "X-A2A-Nonce"
        const val DEFAULT_MAX_SKEW_SECONDS: Long = 300L
        const val DEFAULT_MAX_ENTRIES: Int = 4_096
        const val MIN_NONCE_LENGTH: Int = 8
        const val MAX_NONCE_LENGTH: Int = 128

        const val CODE_HEADERS_REQUIRED: String = "REPLAY_HEADERS_REQUIRED"
        const val CODE_INCOMPLETE_HEADERS: String = "REPLAY_INCOMPLETE_HEADERS"
        const val CODE_INVALID_TIMESTAMP: String = "REPLAY_INVALID_TIMESTAMP"
        const val CODE_TIMESTAMP_SKEW: String = "REPLAY_TIMESTAMP_OUT_OF_WINDOW"
        const val CODE_INVALID_NONCE: String = "REPLAY_INVALID_NONCE"
        const val CODE_NONCE_REUSED: String = "REPLAY_NONCE_REUSED"

        private val NONCE_PATTERN: Regex = Regex("^[A-Za-z0-9._:-]+$")
    }
}
