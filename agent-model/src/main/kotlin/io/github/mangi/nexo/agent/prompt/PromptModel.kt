package io.github.mangi.nexo.agent.prompt

/** Prompt resolution and prefill need no access to credentials or transport settings. */
interface PromptModel : io.github.mangi.nexo.agent.model.CrossModelHistoryAdapter.Target {
    override val providerId: String
    val providerSourceType: String
    override val model: String
    val modelDisplayName: String
    val systemPrompt: String
    val knownContextWindow: Int?
    val autoCompactionEnabled: Boolean
    override val supportsImageInput: Boolean
    fun isEmbeddedLocalTextModel(): Boolean
    val thinkingConflictsWithPrefill: Boolean
    override val acceptsReasoningHistory: Boolean
    val isDeepSeekEndpoint: Boolean
    val providerType: String
    val openAiEndpointMode: String
    override val supportsTools: Boolean
    val terminalTools: Boolean
    val browserTools: Boolean
    val subagentTools: Boolean
    val usesHostedWebSearch: Boolean
    val hostedWebSearchToolName: String
}
