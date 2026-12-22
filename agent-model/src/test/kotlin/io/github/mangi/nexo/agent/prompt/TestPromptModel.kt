package io.github.mangi.nexo.agent.prompt

internal data class TestPromptModel(
    override val providerId: String,
    override val model: String,
    override val systemPrompt: String,
    override val providerSourceType: String = "",
    override val modelDisplayName: String = "",
    override val knownContextWindow: Int? = null,
    override val autoCompactionEnabled: Boolean = true,
    override val thinkingConflictsWithPrefill: Boolean = false,
    override val isDeepSeekEndpoint: Boolean = false,
    override val providerType: String = "openai_compatible",
    override val openAiEndpointMode: String = "chat_completions",
    override val supportsTools: Boolean = true,
    override val supportsImageInput: Boolean = true,
    override val acceptsReasoningHistory: Boolean = true,
    override val terminalTools: Boolean = false,
    override val browserTools: Boolean = true,
    override val subagentTools: Boolean = false,
    override val usesHostedWebSearch: Boolean = false,
    override val hostedWebSearchToolName: String = "web_search",
    val embeddedLocal: Boolean = false,
) : PromptModel {
    override fun isEmbeddedLocalTextModel() = embeddedLocal
}
