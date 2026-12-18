package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent

/** Maps module-level [ProviderEvent] values to `:app` runtime [AgentEvent] notifications. */
internal fun ProviderEvent.toAgentEvent(round: Int): AgentEvent? =
    when (this) {
        ProviderEvent.RequestStarted -> AgentEvent.ProviderRequestStarted(round)
        is ProviderEvent.ResponseHeaders -> AgentEvent.ProviderResponseStarted(
            round = round,
            httpCode = httpCode,
            upstreamProvider = upstreamProvider,
            upstreamAccount = upstreamAccount,
            upstreamModel = upstreamModel,
            routeFallback = routeFallback,
        )
        is ProviderEvent.BlockStart -> AgentEvent.AssistantBlockStart(
            round = round,
            kind = kind.toRuntimeKind(),
            index = index,
            blockId = blockId,
            name = name,
        )
        is ProviderEvent.BlockDelta -> AgentEvent.AssistantBlockDelta(
            round = round,
            kind = kind.toRuntimeKind(),
            index = index,
            deltaChars = delta.length,
            delta = delta,
        )
        is ProviderEvent.BlockEnd -> AgentEvent.AssistantBlockEnd(
            round = round,
            kind = kind.toRuntimeKind(),
            index = index,
            blockId = blockId,
            name = name,
            contentChars = content.length,
            replacementContent = content.takeIf { replaceContent },
        )
        is ProviderEvent.Usage -> AgentEvent.UsageReceived(round = round, usage = usage)
        is ProviderEvent.HostedToolStarted -> AgentEvent.HostedToolStarted(
            round = round,
            toolCallId = id,
            name = name,
        )
        is ProviderEvent.HostedToolFinished -> AgentEvent.HostedToolFinished(
            round = round,
            toolCallId = id,
            name = name,
            success = success,
        )
        is ProviderEvent.SearchSuggestions -> AgentEvent.SearchSuggestions(round, index, html)
        is ProviderEvent.Completed -> null
    }

private fun AssistantBlockKind.toRuntimeKind(): AgentEvent.AssistantBlockKind =
    when (this) {
        AssistantBlockKind.TEXT -> AgentEvent.AssistantBlockKind.TEXT
        AssistantBlockKind.THINKING -> AgentEvent.AssistantBlockKind.THINKING
        AssistantBlockKind.TOOL_CALL -> AgentEvent.AssistantBlockKind.TOOL_CALL
    }
