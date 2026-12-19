package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentConversationToolCatalog
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope

/** Bind the run identity and private-history lock to the current host invocation. */
internal object ConversationHistoryTool {
    fun forRun(runId: String, controller: AgentRunController, loader: suspend () -> List<ConversationMessage>) =
        ConversationHistoryReader(allowPrivateHistory = {
            val invocation = RuntimeInvocationScope.toolInvocation
            invocation?.embeddedModel == true && invocation.toolName == AgentConversationToolCatalog.READ_HISTORY &&
                (invocation.operationId == runId || controller.isOnDeviceOnly)
        }, onPrivateRead = controller::requireOnDeviceProcessing, loader = loader)
}
