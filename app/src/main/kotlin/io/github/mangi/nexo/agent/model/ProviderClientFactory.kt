package io.github.mangi.nexo.agent.model

internal val ProviderClientFactory = ModelProviderRouter<AgentProviderClient>(
    liteRt = { LiteRtLmAgentProvider },
    gguf = { LlamaCppAgentProvider },
    mnn = { MnnAgentProvider },
    chat = { OpenAiChatCompletionsProvider },
    responses = { OpenAiResponsesProvider },
    anthropic = { AnthropicMessagesProvider },
    gemini = { GeminiInteractionsProvider },
    vertex = { VertexGenerateContentProvider },
)
