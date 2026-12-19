package io.github.mangi.nexo.fork.tasks

fun isTransientRuntimeFailure(code: String, message: String): Boolean {
    if (code == "RUNTIME_STOPPED" || code == RUNTIME_RESULT_UNCONFIRMED) return false
    if (code in setOf("TRANSIENT_NETWORK", "NETWORK_ERROR", "RATE_LIMITED", "SERVICE_UNAVAILABLE", "GATEWAY_TIMEOUT")) {
        return true
    }
    val lower = message.lowercase()
    return lower.contains("unable to resolve host") ||
        lower.contains("failed to connect") ||
        lower.contains("connection reset") ||
        lower.contains("sockettimeout") ||
        lower.contains("timed out") ||
        lower.contains("http 429") ||
        lower.contains("http 502") ||
        lower.contains("http 503") ||
        lower.contains("http 504") ||
        lower.contains("网络不可用") ||
        lower.contains("网络连接") ||
        lower.contains("请求超时")
}

fun AgentTaskExecutionRequest.dispatchedApprovalId(): String? =
    continuationInput?.trim()?.takeIf { it.startsWith("approved:auto-appr-") }?.removePrefix("approved:")

fun AgentTaskExecutionRequest.resumePrompt(): String =
    continuationInput?.takeIf(String::isNotBlank)?.let { input ->
        "$prompt\n\n<user_continuation>\n${input.take(12_000)}\n</user_continuation>"
    } ?: prompt
