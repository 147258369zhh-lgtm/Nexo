package io.github.mangi.nexo.agent.model

object ProviderUrls {
    fun normalizeBaseUrl(baseUrl: String): String =
        baseUrl.trim().trimEnd('/')

    fun openAiChatCompletionsUrl(baseUrl: String): String =
        appendEndpoint(baseUrl, "chat/completions")

    fun openAiResponsesUrl(baseUrl: String): String =
        appendEndpoint(baseUrl, "responses")

    fun openAiModelsUrl(baseUrl: String): String =
        appendEndpoint(baseUrl, "models")

    fun anthropicMessagesUrl(baseUrl: String): String =
        anthropicEndpoint(baseUrl, "messages")

    fun anthropicModelsUrl(baseUrl: String): String =
        anthropicEndpoint(baseUrl, "models")

    private fun anthropicEndpoint(baseUrl: String, endpoint: String): String {
        val raw = baseUrl.trim()
        val url = raw.substringBefore('#').substringBefore('?')
        val base = normalizeBaseUrl(url)
        val versioned = when {
            base.endsWith("/v1/messages") || base.endsWith("/v1/models") -> base.substringBeforeLast('/')
            base.endsWith("/v1") -> base
            else -> "$base/v1"
        }
        return "$versioned/$endpoint" + raw.substring(url.length)
    }

    fun geminiInteractionsUrl(baseUrl: String): String =
        appendPath(baseUrl, "interactions")

    fun geminiModelsUrl(baseUrl: String): String =
        appendPath(baseUrl, "models")

    private fun appendPath(baseUrl: String, path: String): String =
        "${normalizeBaseUrl(baseUrl)}/${path.trimStart('/')}"

    private fun appendEndpoint(baseUrl: String, path: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        val base = listOf("/chat/completions", "/responses", "/models")
            .firstOrNull { normalized.endsWith(it, ignoreCase = true) }
            ?.let { normalized.dropLast(it.length) }
            ?: normalized
        return "$base/${path.trimStart('/')}"
    }
}
