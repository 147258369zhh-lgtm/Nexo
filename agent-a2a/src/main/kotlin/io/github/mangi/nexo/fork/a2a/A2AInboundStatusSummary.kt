package io.github.mangi.nexo.fork.a2a

/**
 * Builds the status message a remote peer may read. Input content is local-only: heuristic
 * redaction cannot reliably identify personal information or arbitrary secrets.
 */
object A2AInboundStatusSummary {
    private const val MAX_MESSAGE_CHARS = 600
    private const val MAX_QUESTION_CHARS = 360
    private const val INPUT_REQUIRED_MESSAGE = "需要设备所有者提供输入。"

    private val secretPatterns = listOf(
        Regex("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{6,}"),
        Regex("(?i)\\b(?:sk|pk|rk|ghp|gho|ghs|ghu|glpat|xox[abposr]|ak|aiza|dsh)[-_][A-Za-z0-9_-]{6,}"),
        Regex(
            "(?i)\\b(?:api[-_]?key|access[-_]?token|refresh[-_]?token|token|secret|password|passwd|" +
                "authorization|credential)s?\\b\\s*[:=]\\s*\\S+",
        ),
        Regex("\\b[A-Fa-f0-9]{32,}\\b"),
        Regex("\\b[A-Za-z0-9+/=_-]{40,}\\b"),
    )

    fun inputRequired(): String = INPUT_REQUIRED_MESSAGE

    fun authorizationRequired(reason: String): String {
        val safeReason = summarize(reason, MAX_QUESTION_CHARS)
        return (
            if (safeReason.isBlank()) {
                "Authorization required: the device owner must approve work this task cannot perform."
            } else {
                "Authorization required: $safeReason"
            }
            ).take(MAX_MESSAGE_CHARS)
    }

    /** Bounded, single-line text with credential-shaped values removed. */
    fun summarize(text: String, limit: Int): String {
        var value = text.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
        secretPatterns.forEach { pattern -> value = pattern.replace(value, "[redacted]") }
        value = value.replace(Regex("\\s+"), " ").trim()
        if (value.length > limit) value = value.take(limit).trimEnd() + "…"
        return value
    }
}
