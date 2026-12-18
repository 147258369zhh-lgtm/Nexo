package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.policy.LocalModelLaunchDecision as AgentModelLaunchDecision
import io.github.mangi.nexo.agent.model.policy.LocalModelLaunchPolicy as AgentModelLaunchPolicy
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSettings

internal typealias LocalModelLaunchDecision = AgentModelLaunchDecision

internal fun LocalModelFormat.supportsBuiltInRuntime(): Boolean =
    AgentModelLaunchPolicy.supportsBuiltInRuntime(this)

/**
 * Decide whether a finished download should load a text runtime.
 * Only an explicit user action starts the model.
 */
internal fun localModelLaunchDecision(
    startAfterDownload: Boolean,
    format: LocalModelFormat?,
    settings: LocalModelRuntimeSettings?,
    supportsChat: Boolean = true,
): LocalModelLaunchDecision = AgentModelLaunchPolicy.decide(
    startAfterDownload = startAfterDownload,
    format = format,
    settings = settings,
    supportsChat = supportsChat,
)
