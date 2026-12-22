package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import org.json.JSONArray

data class ProviderRequest(
    val config: ModelConfig,
    val messages: JSONArray,
    val tools: JSONArray,
    val sessionId: String = java.util.UUID.randomUUID().toString(),
    val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    val budgetOutputTokenCeiling: Int? = null,
    val contextOutputTokenCeiling: Int? = null,
    /** Stable for this provider call and reused by AgentModelRetry; each new model round gets a new ID. */
    val requestId: String = java.util.UUID.randomUUID().toString(),
    val retryWithAnthropicAdaptiveThinking: Boolean = false,
    val isEmptyCompletionReplay: Boolean = false,
    val assembly: io.github.mangi.nexo.agent.prompt.PromptManifest? = null,
    val thinkingRecovery: Boolean = false,
    val gatewayManaged: Boolean = false,
    val onGatewayRetry: (() -> Unit)? = null,
    val onModelSwitch: ((ModelSwitch) -> Unit)? = null,
) {
    val effectiveConfig: ModelConfig get() {
        val connected = ProviderConnectionProfile.forAuthMode(config.authMode)?.let { profile ->
            config.copy(
                baseUrl = profile.baseUrl,
                providerType = profile.providerType,
                providerSourceType = profile.sourceType,
                openAiEndpointMode = profile.endpointMode,
                apiKey = "",
            )
        } ?: config
        return if (!purpose.allowsTools) {
            connected.copy(hostedWebSearchEnabled = false, extraBodyJson = "", customBody = emptyList())
        } else connected
    }
    val effectiveTools: JSONArray
        get() = if (purpose.allowsTools && config.supportsTools) {
            AgentToolSchema.sanitizeFunctionCatalog(tools)
        } else {
            JSONArray()
        }
}
