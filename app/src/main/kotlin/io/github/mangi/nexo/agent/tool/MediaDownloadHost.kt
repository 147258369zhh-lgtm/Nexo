package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.web.WebHttpTransport
import io.github.mangi.nexo.data.repository.VerifiedFileDelivery
import org.json.JSONObject

internal object AgentMediaDownloadTool {
    fun execute(
        context: Context,
        call: AgentToolProtocol.ToolCall,
        args: JSONObject,
        subjectType: String?,
        subjectId: String?,
    ): AgentToolProtocol.ToolResult {
        val controller = RuntimeInvocationScope.controller ?: error("RUN_CONTEXT_REQUIRED")
        val identity = controller.executionIdentity ?: error("RUN_CONTEXT_REQUIRED")
        val owner = VerifiedFileDelivery.Owner(
            identity.runId.value, identity.projectId, subjectType.takeIf { subjectId != null }, subjectId,
        )
        return MediaDownloadExecution.execute(context, call, args, owner, controller, WebHttpTransport.Companion::validateUrl)
    }
}
