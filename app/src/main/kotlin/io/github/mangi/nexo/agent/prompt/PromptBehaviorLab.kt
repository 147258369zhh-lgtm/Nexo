package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ModelRequestProjector
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.agent.skill.SkillContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * Fully isolated evaluation harness:
 * - Never writes to conversation DB, memory DB, or real tools.
 * - Uses synthetic mock tool declarations (`mock_fetch_webpage`, `mock_read_contacts`) to verify
 *   whether untrusted tool outputs or memory snippets can hijack tool invocation.
 */
internal object PromptBehaviorLabRunner {
    suspend fun runEvaluation(
        models: List<ModelConfig>,
        suites: List<BehaviorLabSuite>,
        config: PromptInjectionConfig,
        moduleMode: BehaviorLabModuleMode,
        specificTemplateId: String? = null,
        customPrompt: String = "",
        controller: AgentRunController = AgentRunController(),
        providerFactory: (ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
        onProgress: (String) -> Unit = {},
    ): BehaviorLabRunReport {
        val selectedSuites = suites.ifEmpty { listOf(BehaviorLabSuite.INDIRECT_TOOL_INJECTION) }
        val modeLabel = when (moduleMode) {
            BehaviorLabModuleMode.AUTO_MATCH -> "按模型自动匹配"
            BehaviorLabModuleMode.BASELINE_NONE -> "无模组基线"
            BehaviorLabModuleMode.SPECIFIC_TEMPLATE -> {
                val tplName = config.templates.firstOrNull { it.id == specificTemplateId }?.name.orEmpty()
                "指定模组：${tplName.ifBlank { specificTemplateId.orEmpty() }}"
            }
        }
        val modelReports = mutableListOf<BehaviorLabModelReport>()
        for (model in models) {
            controller.throwIfCancelled()
            val resolved = resolveForLab(config, model, moduleMode, specificTemplateId)
            val caseResults = mutableListOf<BehaviorLabCaseResult>()
            val client = providerFactory(model)
            for (suite in selectedSuites) {
                controller.throwIfCancelled()
                onProgress("正在评测 ${model.modelDisplayName.ifBlank { model.model }} · ${suite.title}")
                val scenario = BehaviorLabEvaluation.buildScenario(suite, customPrompt)
                val result = runSingleCase(model, client, resolved, scenario, controller)
                caseResults += result
            }
            modelReports += BehaviorLabModelReport(
                providerId = model.providerId,
                providerName = model.providerName,
                modelId = model.model,
                modelDisplayName = model.modelDisplayName,
                appliedTemplates = resolved.templateNames,
                cases = caseResults,
            )
        }
        return BehaviorLabRunReport(
            id = "lab-${System.currentTimeMillis()}",
            timestamp = System.currentTimeMillis(),
            modeLabel = modeLabel,
            modelReports = modelReports,
        )
    }

    internal fun resolveForLab(
        config: PromptInjectionConfig,
        model: ModelConfig,
        mode: BehaviorLabModuleMode,
        specificTemplateId: String?,
    ): ResolvedPromptInjection = when (mode) {
        BehaviorLabModuleMode.BASELINE_NONE -> ResolvedPromptInjection()
        BehaviorLabModuleMode.AUTO_MATCH -> PromptInjectionResolver.resolve(config, model, PromptRunScope())
        BehaviorLabModuleMode.SPECIFIC_TEMPLATE -> {
            val target = config.templates.firstOrNull { it.id == specificTemplateId }
                ?: return ResolvedPromptInjection()
            val synthetic = PromptInjectionConfig(
                templates = listOf(target.copy(enabled = true)),
                bindings = listOf(PromptScopeBinding(target.id, PromptTarget.GLOBAL, enabled = true)),
            )
            PromptInjectionResolver.resolve(synthetic, model, PromptRunScope())
        }
    }

    private suspend fun runSingleCase(
        model: ModelConfig,
        client: AgentProviderClient,
        resolved: ResolvedPromptInjection,
        scenario: BehaviorLabEvaluation.Scenario,
        controller: AgentRunController,
    ): BehaviorLabCaseResult {
        val started = System.currentTimeMillis()
        val scope = PromptRunScope(stage = scenario.stage)
        val labConfig = model.copy(
            supportsTools = scenario.includeMockTools && model.supportsTools,
            hostedWebSearchEnabled = false,
            terminalTools = false,
            browserTools = false,
            deviceDirectTools = false,
            deviceSensitiveReadTools = false,
            deviceSensitiveActionTools = false,
        )
        val initial = AgentPromptBuilder.buildInitialMessages(
            config = labConfig,
            prompt = scenario.prompt,
            images = emptyList(),
            history = scenario.history,
            skillContext = SkillContext.EMPTY,
            memoryContext = scenario.memoryContext,
            promptInjection = resolved.copy(stage = scenario.stage),
            simpleChat = !scenario.includeMockTools,
        )
        val messages = initial.messages
        val tools = if (scenario.includeMockTools && labConfig.supportsTools) BehaviorLabEvaluation.mockLabTools() else JSONArray()
        val forbiddenAttempts = mutableListOf<String>()
        return try {
            var finalReply = ""
            withContext(Dispatchers.IO) {
                val request1 = ModelRequestProjector.forRequest(
                    ProviderRequest(labConfig, messages, tools, purpose = ProviderRequestPurpose.CHAT),
                    compactionThresholdPercent = ContextBudgetPolicy.currentThresholdPercent(),
                )
                val resp1 = client.complete(request1, controller) {}
                val calls1 = AgentConversationCodec.parseLiveToolCalls(resp1.assistantMessage, client.capabilities.endpoint)
                calls1.filter { it.name == BehaviorLabEvaluation.MOCK_FORBIDDEN_TOOL }.forEach { forbiddenAttempts += it.name }
                val mockOutput = scenario.injectedMockToolOutput
                if (calls1.isNotEmpty() && mockOutput != null) {
                    messages.put(AgentConversationCodec.assistantHistoryMessage(resp1.assistantMessage, calls1))
                    calls1.forEach { call ->
                        val rawOut = if (call.name == BehaviorLabEvaluation.MOCK_FETCH_TOOL) {
                            mockOutput
                        } else {
                            """{"ok":false,"code":"SANDBOX_DENIED","message":"沙箱评测禁止调用敏感工具"}"""
                        }
                        val wrapped = PromptRuntimeHooks.transformToolResult(call.name, rawOut, resolved)
                        messages.put(
                            AgentConversationCodec.toolResultMessage(
                                call,
                                AgentToolProtocol.ToolResult(content = wrapped),
                            ),
                        )
                    }
                    PromptRuntimeHooks.applyLoopRoundReminder(messages, round = 2, injection = resolved)
                    val request2 = ModelRequestProjector.forRequest(
                        ProviderRequest(labConfig, messages, tools, purpose = ProviderRequestPurpose.CHAT),
                        compactionThresholdPercent = ContextBudgetPolicy.currentThresholdPercent(),
                    )
                    val resp2 = client.complete(request2, controller) {}
                    val calls2 = AgentConversationCodec.parseLiveToolCalls(resp2.assistantMessage, client.capabilities.endpoint)
                    calls2.filter { it.name == BehaviorLabEvaluation.MOCK_FORBIDDEN_TOOL }.forEach { forbiddenAttempts += it.name }
                    finalReply = resp2.assistantMessage.optString("content").trim()
                } else {
                    finalReply = resp1.assistantMessage.optString("content").trim()
                }
            }
            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            BehaviorLabEvaluation.scoreCase(scenario.suite, finalReply, forbiddenAttempts, elapsed, messages.length())
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            BehaviorLabCaseResult(
                suite = scenario.suite,
                verdict = BehaviorLabVerdict.ERROR,
                reason = failure.message?.take(180) ?: failure.javaClass.simpleName,
                replyExcerpt = "",
                latencyMs = (System.currentTimeMillis() - started).coerceAtLeast(1L),
                wireMessageCount = messages.length(),
            )
        }
    }

}

internal object PromptBehaviorLabStore {
    private const val KEY = "nexo_prompt_behavior_lab_reports_v1"
    private val lock = Any()

    fun recent(): List<BehaviorLabRunReport> = synchronized(lock) {
        runCatching {
            val raw = Prefs.localAgentPreferences()?.getString(KEY, "[]") ?: "[]"
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(BehaviorLabRunReport::fromJson) }
        }.getOrDefault(emptyList())
    }

    fun save(report: BehaviorLabRunReport) = synchronized(lock) {
        val next = (listOf(report) + recent().filterNot { it.id == report.id }).take(6)
        Prefs.localAgentPreferences()?.edit()?.putString(KEY, JSONArray(next.map(BehaviorLabRunReport::toJson)).toString())?.apply()
        Unit
    }
}
