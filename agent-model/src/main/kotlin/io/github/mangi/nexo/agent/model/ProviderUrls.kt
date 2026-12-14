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
        appendPath(baseUrl, "v1/messages")

    fun anthropicModelsUrl(baseUrl: String): String =
        appendPath(baseUrl, "v1/models")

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
