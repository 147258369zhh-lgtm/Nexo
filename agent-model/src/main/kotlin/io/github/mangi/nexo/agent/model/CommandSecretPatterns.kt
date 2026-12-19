package io.github.mangi.nexo.agent.model

/** Match the same inline secrets for trace redaction and portable configuration export. */
object CommandSecretPatterns {
    internal val SENSITIVE_ASSIGNMENT = Regex(
        """(?i)\b([A-Z0-9_]*(?:API[_-]?KEY|ACCESS[_-]?TOKEN|AUTH[_-]?TOKEN|TOKEN|PASSWORD|PASSWD|SECRET)[A-Z0-9_]*)\s*=\s*(?:"[^"]*"|'[^']*'|[^\s;&|]+)"""
    )
    internal val SENSITIVE_JSON_VALUE = Regex(
        """(?i)("[A-Z0-9_]*(?:API[_-]?KEY|ACCESS[_-]?TOKEN|AUTH[_-]?TOKEN|TOKEN|PASSWORD|PASSWD|SECRET)[A-Z0-9_]*"\s*:\s*)("(?:\\.|[^"\\])*"|[^,}\s]+)"""
    )
    internal val BEARER_VALUE = Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9._~+/-]+=*""")
    internal val SENSITIVE_FLAG = Regex(
        """(?i)(--?(?:password|passwd|token|api[-_]?key|secret)(?:\s*=\s*|\s+))(?:"[^"]*"|'[^']*'|[^\s;&|]+)"""
    )
    internal val SENSITIVE_HEADER = Regex(
        """(?i)\b(Authorization|Proxy-Authorization|X-Api-Key)(\s*:\s*)[^'"\r\n;&|]+"""
    )

    fun containsInlineSecret(value: String): Boolean =
        SENSITIVE_ASSIGNMENT.containsMatchIn(value) || SENSITIVE_FLAG.containsMatchIn(value) ||
            SENSITIVE_HEADER.containsMatchIn(value) || BEARER_VALUE.containsMatchIn(value) ||
            SENSITIVE_JSON_VALUE.containsMatchIn(value)
}
