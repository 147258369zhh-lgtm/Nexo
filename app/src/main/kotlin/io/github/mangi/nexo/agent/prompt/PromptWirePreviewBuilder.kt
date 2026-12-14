package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.model.AnthropicMessagesRequest
import io.github.mangi.nexo.agent.model.AnthropicMessagesRequestOptions
import io.github.mangi.nexo.agent.model.GeminiInteractionsRequest
import io.github.mangi.nexo.agent.model.GeminiInteractionsRequestOptions
import io.github.mangi.nexo.agent.model.OpenAiChatCompletionsRequest
import io.github.mangi.nexo.agent.model.OpenAiChatCompletionsRequestOptions
import io.github.mangi.nexo.agent.model.OpenAiRequestMessages
import io.github.mangi.nexo.agent.model.OpenAiResponsesRequest
import io.github.mangi.nexo.agent.model.OpenAiResponsesRequestOptions
import io.github.mangi.nexo.agent.model.VertexCallConfig
import io.github.mangi.nexo.agent.model.VertexGenerateContentClient
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject

internal data class PromptWirePreview(
    val protocolLabel: String,
    val diagnostics: List<String>,
    val payloadJson: String,
    val messageCount: Int,
)

/**
 * Generates an exact, credential-free Wire JSON preview by executing the real
 * [AgentPromptBuilder] and real provider request projector for the selected model.
 */
internal object PromptWirePreviewBuilder {
    fun build(
        model: AgentModelClient.ModelConfig,
        resolved: ResolvedPromptInjection,
        sampleUserMessage: String = "请基于以上设定开始回复。",
        roleplayContext: RoleplayRunContext? = null,
    ): PromptWirePreview {
        val sampleHistory = listOf(
            AgentModelClient.ConversationMessage(role = "user", content = "（示例历史第 1 轮用户输入）"),
            AgentModelClient.ConversationMessage(role = "assistant", content = "（示例历史第 1 轮助手回复）"),
            AgentModelClient.ConversationMessage(role = "user", content = "（示例历史第 2 轮用户输入）"),
            AgentModelClient.ConversationMessage(role = "assistant", content = "（示例历史第 2 轮助手回复）"),
        )
        val initial = AgentPromptBuilder.buildInitialMessages(
            config = model,
            prompt = sampleUserMessage,
            images = emptyList(),
            history = sampleHistory,
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            roleplayContext = roleplayContext,
            promptInjection = resolved,
            simpleChat = !model.supportsTools,
        )
        val wireMessages = roleplayContext?.projectMessages(initial.messages) ?: initial.messages
        val emptyTools = JSONArray()
        val diagnostics = buildDiagnostics(model, resolved)

        val (protocolLabel, payload) = when (model.providerType) {
            ProviderTypes.ANTHROPIC -> "Anthropic Messages API" to AnthropicMessagesRequest.build(
                options = AnthropicMessagesRequestOptions(model = model.model),
                messages = wireMessages,
                tools = emptyTools,
            )
            ProviderTypes.GEMINI -> if (GeminiEndpointMode.isVertex(model.geminiEndpointMode)) {
                "Vertex AI generateContent" to VertexGenerateContentClient.previewRequest(
                    config = VertexCallConfig(
                        endpointMode = model.geminiEndpointMode,
                        baseUrl = "",
                        apiKey = "",
                        model = model.model,
                        includeThoughts = model.effectiveReasoningEffort.enablesReasoning,
                        thinkingLevel = null,
                        supportsThinkingLevel = false,
                    ),
                    messages = wireMessages,
                    tools = emptyTools,
                )
            } else {
                "Gemini Interactions API" to GeminiInteractionsRequest.build(
                    options = GeminiInteractionsRequestOptions(model = model.model),
                    messages = wireMessages,
                    tools = emptyTools,
                )
            }
            else -> if (model.openAiEndpointMode == OpenAiEndpointMode.RESPONSES) {
                "OpenAI Responses API" to OpenAiResponsesRequest.build(
                    options = OpenAiResponsesRequestOptions(
                        model = model.model,
                        instructions = OpenAiRequestMessages.responsesInstructions(wireMessages),
                    ),
                    messages = wireMessages,
                    sanitizedTools = emptyTools,
                )
            } else {
                "OpenAI Chat Completions" to OpenAiChatCompletionsRequest.build(
                    options = OpenAiChatCompletionsRequestOptions(
                        model = model.model,
                        includeStreamUsage = true,
                    ),
                    messages = wireMessages,
                    usableTools = emptyTools,
                )
            }
        }

        val count = payload.optJSONArray("messages")?.length()
            ?: payload.optJSONArray("input")?.length()
            ?: payload.optJSONArray("contents")?.length()
            ?: 0
        return PromptWirePreview(
            protocolLabel = protocolLabel,
            diagnostics = diagnostics,
            payloadJson = runCatching { payload.toString(2) }.getOrElse { "{}" },
            messageCount = count,
        )
    }

    private fun buildDiagnostics(
        model: AgentModelClient.ModelConfig,
        resolved: ResolvedPromptInjection,
    ): List<String> = buildList {
        add("底座策略：${resolved.basePromptPolicy.label}")
        if (resolved.rawModeActive) add("原生直注已激活（无 <nexo_prompt_template> 包装标签）")
        if (resolved.dialoguePairs.isNotEmpty()) {
            add("已注入 ${resolved.dialoguePairs.sumOf { it.turns.size }} 条原生 Few-Shot 多轮示例")
        }
        if (resolved.depthInjections.isNotEmpty()) {
            add("已注入 ${resolved.depthInjections.size} 组 @Depth 历史深度锚点")
        }
        if (resolved.protocolCompat.preserveMidChatSystem) {
            add("中插 System 保位已开启（OpenAI Chat 不强制合并到顶部）")
        }
        if (resolved.assistantPrefillText.isNotBlank()) {
            val compat = resolved.protocolCompat.prefillCompat.label
            val merge = if (resolved.protocolCompat.mergePrefillIntoReply) "，并自动拼回正文" else ""
            add("助手预填 Prefill 已配置（$compat$merge）")
        }
        if (resolved.loopRoundText.isNotBlank()) {
            add("Agent 回环强化已就绪（第 2 轮起每 ${resolved.loopRoundInterval} 轮滑动刷新）")
        }
        if (resolved.toolResultWrapperText.isNotBlank()) {
            add("工具结果包裹网关已启用")
        }
        if (resolved.regexRules.isNotEmpty()) {
            add("已加载 ${resolved.regexRules.size} 条正则变换规则")
        }
        if (model.providerType == ProviderTypes.OPENAI_COMPATIBLE &&
            model.model.contains("deepseek", ignoreCase = true) &&
            resolved.protocolCompat.deepSeekPrefixMode &&
            resolved.assistantPrefillText.isNotBlank()
        ) {
            add("DeepSeek 协议将自动附带 prefix: true")
        }
    }
}
