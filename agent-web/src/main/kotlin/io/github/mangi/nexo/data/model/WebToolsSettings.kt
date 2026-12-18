package io.github.mangi.nexo.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class WebToolBackend {
    BUILTIN,
    DEEPSEEK,
    CUSTOM,
}

@Serializable
enum class WebHttpMethod {
    POST,
    GET,
}

@Serializable
data class DeepSeekWebConfig(
    val baseUrl: String = DEFAULT_BASE_URL,
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://api.deepseek.com"
    }
}

@Serializable
data class CustomWebSearchConfig(
    val method: WebHttpMethod = WebHttpMethod.POST,
    val url: String = "",
    val headersText: String = "",
    val bodyTemplate: String = DEFAULT_BODY_TEMPLATE,
    val resultsPath: String = DEFAULT_RESULTS_PATH,
    val titleField: String = DEFAULT_TITLE_FIELD,
    val urlField: String = DEFAULT_URL_FIELD,
    val snippetField: String = DEFAULT_SNIPPET_FIELD,
) {
    companion object {
        const val DEFAULT_BODY_TEMPLATE = """{"query": {{query_json}}, "count": {{count}}}"""
        const val DEFAULT_RESULTS_PATH = "results"
        const val DEFAULT_TITLE_FIELD = "title"
        const val DEFAULT_URL_FIELD = "url"
        const val DEFAULT_SNIPPET_FIELD = "snippet"
    }
}

@Serializable
data class CustomWebFetchConfig(
    val method: WebHttpMethod = WebHttpMethod.POST,
    val url: String = "",
    val headersText: String = "",
    val bodyTemplate: String = DEFAULT_BODY_TEMPLATE,
    val contentField: String = DEFAULT_CONTENT_FIELD,
    val titleField: String = DEFAULT_TITLE_FIELD,
) {
    companion object {
        const val DEFAULT_BODY_TEMPLATE = """{"url": {{url_json}}}"""
        const val DEFAULT_CONTENT_FIELD = "content"
        const val DEFAULT_TITLE_FIELD = "title"
    }
}

@Serializable
data class WebToolsSettings(
    val searchBackend: WebToolBackend = WebToolBackend.BUILTIN,
    val fetchBackend: WebToolBackend = WebToolBackend.BUILTIN,
    val deepSeek: DeepSeekWebConfig = DeepSeekWebConfig(),
    val customSearch: CustomWebSearchConfig = CustomWebSearchConfig(),
    val customFetch: CustomWebFetchConfig = CustomWebFetchConfig(),
    val deepSeekAccountId: String? = null,
    val customFetchSearchAccountOrigin: String? = null,
)

@Serializable
data class WebToolsCredentials(
    val deepSeekApiKey: String = "",
    val customSearchApiKey: String = "",
    val customFetchApiKey: String = "",
) {
    override fun toString() = "WebToolsCredentials(redacted)"
}

data class WebToolsRuntimeConfig(
    val searchBackend: WebToolBackend = WebToolBackend.BUILTIN,
    val fetchBackend: WebToolBackend = WebToolBackend.BUILTIN,
    val deepSeekBaseUrl: String = DeepSeekWebConfig.DEFAULT_BASE_URL,
    val deepSeekApiKey: String = "",
    val customSearch: CustomWebSearchConfig = CustomWebSearchConfig(),
    val customSearchApiKey: String = "",
    val customFetch: CustomWebFetchConfig = CustomWebFetchConfig(),
    val customFetchApiKey: String = "",
    val customFetchAccountUnavailable: Boolean = false,
) {
    override fun toString() = "WebToolsRuntimeConfig(redacted)"
}
