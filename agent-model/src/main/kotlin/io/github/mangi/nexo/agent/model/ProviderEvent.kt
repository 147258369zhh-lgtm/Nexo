package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentTokenUsage

enum class AssistantBlockKind {
    TEXT,
    THINKING,
    TOOL_CALL,
}

sealed interface ProviderEvent {
    data object RequestStarted : ProviderEvent

    data class ResponseHeaders(
        val httpCode: Int,
        val upstreamProvider: String? = null,
        val upstreamAccount: String? = null,
        val upstreamModel: String? = null,
        val routeFallback: String? = null,
        val localGatewayError: Boolean = false,
    ) : ProviderEvent

    data class BlockStart(
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
    ) : ProviderEvent

    data class BlockDelta(
        val kind: AssistantBlockKind,
        val index: Int,
        val delta: String,
    ) : ProviderEvent

    data class BlockEnd(
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
        val content: String = "",
        val replaceContent: Boolean = false,
    ) : ProviderEvent

    data class Usage(
        val usage: AgentTokenUsage,
        val contextInputTokens: Int? = usage.inputTokens,
    ) : ProviderEvent

    data class HostedToolStarted(
        val id: String,
        val name: String,
    ) : ProviderEvent

    data class HostedToolFinished(
        val id: String,
        val name: String,
        val success: Boolean,
    ) : ProviderEvent

    data class SearchSuggestions(
        val index: Int,
        val html: String,
    ) : ProviderEvent

    data class Completed(
        val reason: String?
    ) : ProviderEvent
}

internal fun ProviderEvent.isReplyContent(): Boolean = when (this) {
    is ProviderEvent.BlockStart -> kind == AssistantBlockKind.TEXT
    is ProviderEvent.BlockDelta -> kind == AssistantBlockKind.TEXT
    is ProviderEvent.BlockEnd -> kind == AssistantBlockKind.TEXT
    is ProviderEvent.SearchSuggestions -> true
    else -> false
}
