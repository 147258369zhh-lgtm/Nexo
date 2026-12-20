package io.github.mangi.nexo.application.prompt

import io.github.mangi.nexo.agent.device.AgentFileReferenceGateway
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.core.AndroidAgentLogger

internal val promptPresetAccess = PromptPresetAccess(PromptInjectionStore) { context ->
    val gateway = AgentFileReferenceGateway(context, AndroidAgentLogger, rootAvailable = { false })
    return@PromptPresetAccess { uri, kind ->
        (gateway.resolveDocumentUri(uri, kind) as? AgentFileReferenceGateway.Resolution.Success)?.reference
    }
}
