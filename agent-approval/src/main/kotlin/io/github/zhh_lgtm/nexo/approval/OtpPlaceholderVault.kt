package io.github.zhh_lgtm.nexo.approval

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory per-run OTP placeholder vault (pure Kotlin, zero Android imports, never persisted to DB).
 *
 * - Default `read_sms_code(display_to_user=false)` mints `{{OTP_1}}` so the model never sees real digits.
 * - Keystroke handlers resolve `{{OTP_n}}` right before injection without leaking digits back to model/logs.
 * - `display_to_user=true` registers real digits for persistence scrubbing so transcripts/DB never store them.
 * - Strict 5-minute TTL + cleared immediately when the run finishes.
 */
class OtpPlaceholderVault(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    class KeystrokeResolution internal constructor(
        val resolvedText: String,
        val containedOtpPlaceholder: Boolean,
        val resolvedCount: Int = 0,
        val expiredPlaceholders: List<String> = emptyList(),
        private val resolvedCodes: Set<String> = emptySet(),
    ) {
        fun redactEcho(text: String): String =
            resolvedCodes.sortedByDescending { it.length }.fold(text) { value, code ->
                value.replace(code, REDACTED_OTP_TOKEN)
            }
    }

    private data class SecretEntry(
        val placeholder: String,
        val secret: String,
        val expiresAtMs: Long,
    )

    private class RunBucket {
        val counter = AtomicInteger(0)
        val placeholders = ConcurrentHashMap<String, SecretEntry>()
        val scrubSecrets = ConcurrentHashMap.newKeySet<String>()
    }

    private val runs = ConcurrentHashMap<String, RunBucket>()

    fun mintPlaceholder(
        runId: String,
        realCode: String,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): String {
        val cleanRunId = runId.trim().ifEmpty { DEFAULT_RUN_ID }
        val cleanCode = realCode.trim()
        require(cleanCode.isNotEmpty()) { "OTP code must not be blank" }
        require(ttlMs > 0L) { "ttlMs must be positive" }

        purgeExpired(cleanRunId)
        val bucket = runs.computeIfAbsent(cleanRunId) { RunBucket() }
        val index = bucket.counter.incrementAndGet()
        val placeholder = "{{OTP_$index}}"
        val expiresAt = clock() + ttlMs
        bucket.placeholders[placeholder] = SecretEntry(placeholder, cleanCode, expiresAt)
        bucket.scrubSecrets.add(cleanCode)
        return placeholder
    }

    fun registerDisplaySecret(
        runId: String,
        realCode: String,
        ttlMs: Long = DEFAULT_TTL_MS,
    ) {
        val cleanRunId = runId.trim().ifEmpty { DEFAULT_RUN_ID }
        val cleanCode = realCode.trim()
        if (cleanCode.isEmpty()) return
        val bucket = runs.computeIfAbsent(cleanRunId) { RunBucket() }
        bucket.scrubSecrets.add(cleanCode)
        // Also track expiry via hidden marker entry if needed for cleanup, while keeping scrub active until clearRun.
        val key = "__display_${bucket.counter.incrementAndGet()}"
        bucket.placeholders[key] = SecretEntry(key, cleanCode, clock() + ttlMs.coerceAtLeast(1L))
    }

    fun resolveForKeystroke(runId: String, input: String): KeystrokeResolution {
        if (input.isEmpty() || !PLACEHOLDER_PATTERN.containsMatchIn(input)) {
            return KeystrokeResolution(
                resolvedText = input,
                containedOtpPlaceholder = false,
            )
        }
        val cleanRunId = runId.trim().ifEmpty { DEFAULT_RUN_ID }
        val bucket = runs[cleanRunId]
        val now = clock()
        var resolvedCount = 0
        val expired = mutableListOf<String>()
        val resolvedCodes = mutableSetOf<String>()
        val replaced = PLACEHOLDER_PATTERN.replace(input) { match ->
            val token = match.value
            val entry = bucket?.placeholders?.get(token)
            when {
                entry == null -> {
                    expired += token
                    token
                }
                now >= entry.expiresAtMs -> {
                    bucket.placeholders.remove(token)
                    expired += token
                    token
                }
                else -> {
                    resolvedCount += 1
                    resolvedCodes.add(entry.secret)
                    entry.secret
                }
            }
        }
        return KeystrokeResolution(
            resolvedText = replaced,
            containedOtpPlaceholder = true,
            resolvedCount = resolvedCount,
            expiredPlaceholders = expired,
            resolvedCodes = resolvedCodes,
        )
    }

    fun containsPlaceholder(text: String): Boolean = PLACEHOLDER_PATTERN.containsMatchIn(text)

    fun redactForPersistence(text: String, runId: String? = null): String {
        if (text.isEmpty()) return text
        var result = text
        val secrets = mutableSetOf<String>()
        if (!runId.isNullOrBlank()) {
            runs[runId.trim()]?.let { bucket ->
                secrets.addAll(bucket.scrubSecrets)
                bucket.placeholders.values.forEach { secrets.add(it.secret) }
            }
        } else {
            runs.values.forEach { bucket ->
                secrets.addAll(bucket.scrubSecrets)
                bucket.placeholders.values.forEach { secrets.add(it.secret) }
            }
        }
        secrets.filter { it.isNotEmpty() }
            .sortedByDescending { it.length }
            .forEach { secret ->
                if (result.contains(secret)) {
                    result = result.replace(secret, REDACTED_OTP_TOKEN)
                }
            }
        return result
    }

    fun clearRun(runId: String) {
        val cleanRunId = runId.trim().ifEmpty { DEFAULT_RUN_ID }
        runs.remove(cleanRunId)
    }

    fun purgeExpired(runId: String? = null) {
        val now = clock()
        val targets = if (runId != null) listOfNotNull(runs[runId.trim().ifEmpty { DEFAULT_RUN_ID }]) else runs.values.toList()
        for (bucket in targets) {
            bucket.placeholders.entries.removeIf { (_, entry) -> now >= entry.expiresAtMs }
        }
    }

    fun activePlaceholderCount(runId: String): Int {
        val cleanRunId = runId.trim().ifEmpty { DEFAULT_RUN_ID }
        purgeExpired(cleanRunId)
        val bucket = runs[cleanRunId] ?: return 0
        return bucket.placeholders.keys.count { it.startsWith("{{OTP_") }
    }

    fun clearAll() {
        runs.clear()
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 5L * 60L * 1000L
        const val DEFAULT_RUN_ID: String = "_default"
        const val REDACTED_OTP_TOKEN: String = "[REDACTED_OTP]"
        private val PLACEHOLDER_PATTERN = Regex("""\{\{OTP_\d+\}\}""")

        fun isSinglePlaceholder(text: String): Boolean = PLACEHOLDER_PATTERN.matches(text)

        val Default: OtpPlaceholderVault = OtpPlaceholderVault()
    }
}
