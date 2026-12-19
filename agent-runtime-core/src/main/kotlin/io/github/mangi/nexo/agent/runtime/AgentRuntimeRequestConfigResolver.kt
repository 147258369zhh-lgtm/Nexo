package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.ProviderAuthModes

object AgentRuntimeRequestConfigResolver {
    fun restrictedConfig(config: ModelConfig, instruction: String) =
        config.copy(systemPrompt = instruction, supportsTools = false,
            terminalTools = false, browserTools = false, deviceDirectTools = false, deviceSensitiveReadTools = false,
            deviceSensitiveActionTools = false, subagentTools = false, hostedWebSearchEnabled = false,
            autoCompactionEnabled = false, supportsSearchSuggestions = false, extraBodyJson = "", customBody = emptyList())

    fun constrainPresentation(
        request: AgentRuntimeWire.RunRequest,
        isNexoProcess: Boolean,
    ): AgentRuntimeWire.RunRequest {
        val supportedEntry = request.handoff?.source in setOf(
            AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE,
        )
        val quiet = request.quietProgress && isNexoProcess
        val suggestions = request.config.supportsSearchSuggestions && isNexoProcess && supportedEntry
        if (quiet == request.quietProgress && suggestions == request.config.supportsSearchSuggestions) return request
        return request.copy(quietProgress = quiet, config = request.config.copy(supportsSearchSuggestions = suggestions))
    }

    fun requiresRuntimeConfig(request: AgentRuntimeWire.RunRequest, isNexoProcess: Boolean = true): Boolean =
        request.operation != AgentRuntimeWire.OP_DIRECT_MEDIA &&
            (!isNexoProcess || usesDefaultRuntimeConfig(request) || ProviderAuthModes.isOAuth(request.config.authMode))

    fun usesDefaultRuntimeConfig(request: AgentRuntimeWire.RunRequest): Boolean =
        request.handoff?.source == AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE ||
            request.handoff?.source == AgentRuntimeWire.A2A_HANDOFF_SOURCE

    /**
     * 只用 Runtime 侧的模型与凭据替换入口配置；工具开关保留入口请求的值，
     * 随后仍由 AgentRuntimePolicy 与本地权限取交集。模型配置本身不携带工具开关，
     * 直接整体替换会让默认关闭的终端、敏感读取与敏感操作工具在语音入口始终不可用。
     */
    fun applyRuntimeConfig(
        request: AgentRuntimeWire.RunRequest,
        runtimeConfig: ModelConfig,
        isNexoProcess: Boolean = true,
    ): AgentRuntimeWire.RunRequest {
        if (!requiresRuntimeConfig(request, isNexoProcess)) return request
        val entry = request.config
        val preserveReasoningChoice = !isNexoProcess || !usesDefaultRuntimeConfig(request)
        if (preserveReasoningChoice) {
            require(
                runtimeConfig.providerId == entry.providerId &&
                    runtimeConfig.authMode == entry.authMode && runtimeConfig.model == entry.model
            ) { "账号登录配置已变更，请重新选择服务商和模型" }
        }
        val effort = if (preserveReasoningChoice) {
            runtimeConfig.reasoningCapabilities?.normalize(entry.effectiveReasoningEffort)
                ?: runtimeConfig.effectiveReasoningEffort
        } else runtimeConfig.effectiveReasoningEffort
        val isA2A = isNexoProcess && request.handoff?.source == AgentRuntimeWire.A2A_HANDOFF_SOURCE
        val resolvedSystemPrompt = when {
            isA2A -> if (entry.systemPrompt.isBlank()) {
                runtimeConfig.systemPrompt
            } else {
                runtimeConfig.systemPrompt + "\n\n" + entry.systemPrompt
            }
            isNexoProcess && request.handoff?.source == AgentRuntimeWire.MEETING_HANDOFF_SOURCE ->
                entry.systemPrompt
            else -> runtimeConfig.systemPrompt
        }
        val resolved = runtimeConfig.copy(
            // Refresh the connection without replacing the saved meeting persona.
            systemPrompt = resolvedSystemPrompt,
            terminalTools = entry.terminalTools,
            browserTools = entry.browserTools,
            deviceDirectTools = entry.deviceDirectTools,
            deviceSensitiveReadTools = entry.deviceSensitiveReadTools,
            deviceSensitiveActionTools = entry.deviceSensitiveActionTools,
            subagentTools = if (isA2A) false else entry.subagentTools,
            thinkingEnabled = effort.enablesReasoning,
            reasoningEffort = effort,
            autoCompactionEnabled = runtimeConfig.autoCompactionEnabled && entry.autoCompactionEnabled,
            supportsSearchSuggestions = if (isA2A) false else entry.supportsSearchSuggestions,
            supportsTools = if (isA2A) runtimeConfig.supportsTools && entry.supportsTools else runtimeConfig.supportsTools,
        )
        val config = if (request.operation == AgentRuntimeWire.OP_MODEL_TASK) {
            RuntimeModelTaskKind.from(request)
            restrictedConfig(resolved, entry.systemPrompt)
        } else resolved
        val handoff = request.handoff ?: return request.copy(config = config)
        val archivePayload = AgentExternalArchivePayload.from(handoff.payload)
        return request.copy(
            config = config,
            handoff = archivePayload?.let { payload ->
                handoff.copy(
                    payload = payload.copy(
                        thinkingEnabled = config.effectiveReasoningEffort.enablesReasoning,
                        reasoningEffort = config.effectiveReasoningEffort,
                    ).toJson(),
                )
            } ?: handoff,
        )
    }
}
