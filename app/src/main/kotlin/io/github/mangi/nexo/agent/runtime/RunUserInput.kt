package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.mcp.mcpRuntime
import io.github.mangi.nexo.agent.mcp.McpElicitationScope
import io.github.mangi.nexo.data.repository.NexoExecutionStore

/** One pending-input stream for the app process. Resolve the caller inside each invocation. */
internal val RunUserInput: RunInputCoordinator<AgentRunController> = RunInputCoordinator(
    currentController = { RuntimeInvocationScope.controller },
    currentInvocation = { RuntimeInvocationScope.toolInvocation },
    ledger = { context -> NexoExecutionStore.get(context) },
    openOutbox = { context -> RecoveredRunInputStore(context) },
    additionalPending = mcpRuntime.recovery::additionalPending,
    attachElicitation = McpElicitationScope::attach,
    committedQuestion = McpElicitationScope::committedQuestion,
)
