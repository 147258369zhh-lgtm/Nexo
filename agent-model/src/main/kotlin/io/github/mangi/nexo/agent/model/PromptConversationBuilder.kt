package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.prompt.PromptModel
import io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import org.json.JSONArray
import org.json.JSONObject

data class PromptInitialMessages(val messages: JSONArray, val systemCount: Int)


object PromptConversationBuilder {
    fun buildInitialMessages(
        config: PromptModel,
        prompt: String,
        images: List<AgentToolProtocol.ModelImage>,
        history: List<ConversationMessage>,
        skillPrompt: PromptSkillProvider,
        memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
        rootAvailable: Boolean = false,
        roleplayContext: PromptRoleplayContext? = null,
        executionContext: PromptExecutionContext? = null,
        promptInjection: ResolvedPromptInjection = ResolvedPromptInjection(),
        lazyToolDiscovery: Boolean = false,
        workflowModeInstruction: String? = null,
        resumeToolResult: Boolean = false,
        simpleChat: Boolean = false,
        runtimeSummary: PromptPlatformSummary? = null,
        hydrateHistoricalImage: ((String) -> String?)? = null,
        builtInSubagentProfileNames: List<String> = emptyList(),
        resolvePlatformSummary: () -> PromptPlatformSummary = { PromptPlatformSummary(linuxReady = executionContext?.linuxReady) },
    ): PromptInitialMessages {
        val messages = PromptSystemAssembler.buildSystemMessages(
            config = config,
            skillPrompt = skillPrompt,
            builtInSubagentProfileNames = builtInSubagentProfileNames,
            memoryContext = memoryContext,
            rootAvailable = rootAvailable,
            roleplayContext = roleplayContext,
            executionContext = executionContext,
            taskPrompt = prompt,
            promptInjection = promptInjection,
            lazyToolDiscovery = lazyToolDiscovery,
            workflowModeInstruction = workflowModeInstruction,
            simpleChat = simpleChat,
            runtimeSummary = runtimeSummary,
            resolvePlatformSummary = resolvePlatformSummary,
        )
        val systemCount = messages.length()
        val dialogue = mutableListOf<JSONObject>()
        if (!resumeToolResult) {
            PromptRuntimeHooks.buildDialoguePairMessages(promptInjection).forEach(dialogue::add)
        }
        CrossModelHistoryAdapter.adaptHistoryMessages(
            history = history,
            config = config,
            simpleChat = simpleChat,
            hydrateHistoricalImage = hydrateHistoricalImage,
        ).forEach(dialogue::add)
        val effectivePrompt = PromptRuntimeHooks.formatCurrentUserPrompt(
            config = config,
            rawPrompt = prompt,
            injection = promptInjection,
            resumeToolResult = resumeToolResult,
        )
        dialogue += AgentConversationCodec.userMessage(effectivePrompt, images)
        if (promptInjection.depthInjections.isNotEmpty() && !resumeToolResult) {
            val baseSize = dialogue.size
            val localDepthCap = ((config.knownContextWindow ?: 4_096) / 6).coerceIn(320, 1_600)
            // Ascending depth visits rightmost insertion points first so earlier insertions do not shift later indices.
            promptInjection.depthInjections.sortedBy { it.depth }.forEach { entry ->
                if (entry.content.isBlank()) return@forEach
                val body = if (config.isEmbeddedLocalTextModel()) {
                    PromptSystemAssembler.compactText(entry.content, maxChars = localDepthCap)
                } else {
                    entry.content
                }
                val insertAt = (baseSize - entry.depth.coerceAtLeast(0)).coerceIn(0, baseSize)
                dialogue.add(insertAt, PromptRuntimeHooks.buildDepthMessage(entry, body, promptInjection))
            }
        }
        dialogue.forEach(messages::put)
        if (!resumeToolResult) {
            PromptRuntimeHooks.buildPostHistoryMessages(config, promptInjection).forEach(messages::put)
            PromptRuntimeHooks.buildAssistantPrefillMessage(config, promptInjection)?.let(messages::put)
        }
        return PromptInitialMessages(messages, systemCount)
    }

    /** Apply transient metadata to the actual user turn, never to injected history. */
    fun prepareCurrentTurn(
        messages: JSONArray,
        providerType: String,
        prompt: String,
        operationId: String,
        initialUserMessageId: String,
        initialSourcePluginIds: Set<String>,
        initialSourcePluginRequestIds: Set<String>,
        assistantScreenContext: String,
        compactOnly: Boolean,
        rewriteReply: Boolean,
        resumeToolResult: Boolean,
        onDeviceOnly: () -> Boolean,
    ) {
        val currentUserIndex = (0 until messages.length()).last { index ->
            messages.optJSONObject(index)?.let(AgentConversationCodec::isActualUserInput) == true
        }
        if (rewriteReply) {
            messages.put(currentUserIndex, AgentConversationCodec.userTextMessage(
                "请只改写下面这条角色回复，保持已有事实与实际工具结果，以当前角色设定改善表达。" +
                    "这不是重新执行任务；不得调用任何工具、重读设备、更新记忆或编造缺失证据。只输出替代正文。\n" +
                    "<reply_to_rewrite>\n$prompt\n</reply_to_rewrite>",
            ))
        } else if (!compactOnly && !resumeToolResult) {
            messages.getJSONObject(currentUserIndex).put("_nexo_message_id", initialUserMessageId)
                .put("_nexo_history_run", operationId).put("_nexo_history_local", onDeviceOnly())
            AgentConversationCodec.writePluginSources(messages.getJSONObject(currentUserIndex),
                initialSourcePluginIds, initialSourcePluginRequestIds)
            AssistantScreenContextProjection.attach(messages.getJSONObject(currentUserIndex), assistantScreenContext)
        }
        if (!compactOnly && !resumeToolResult && providerType == ProviderTypes.GEMINI) {
            GeminiEphemeralState.markRunStart(messages.getJSONObject(currentUserIndex))
        }
        if (compactOnly || resumeToolResult) messages.remove(currentUserIndex)
    }
}
