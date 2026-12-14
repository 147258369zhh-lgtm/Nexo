package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.data.model.ReasoningEffort
import org.json.JSONArray
import org.json.JSONObject

/**
 * On-demand smart scene router inspired by Flat Purge v2.1.1:
 * blocks tagged with [PromptBlockTrigger.sceneKeywords] are scored against the latest user
 * prompt and attached selectively (0 on casual chat, up to [MAX_AUTO_SCENES] on matched turns),
 * preventing system-prompt bloat and false triggers during everyday conversation.
 */
internal object PromptSceneRouter {
    const val MAX_AUTO_SCENES = 2

    private val casualGreetingPattern = Regex(
        """^\s*(你好|您好|嗨|哈喽|早上好|中午好|晚上好|早安|晚安|在吗|谢谢|多谢|好的|好哒|行|收到|明白|哈哈+|嗯+|哦+|ok|okay|hi|hello|hey|thanks|thank you|good morning|good night|yo|sup)[!！?？。.~～\s]*$""",
        RegexOption.IGNORE_CASE,
    )

    data class SceneCandidate(
        val id: String,
        val keywords: List<String>,
        val priority: Int,
        val order: Int,
    )

    fun isCasualGreeting(userText: String): Boolean {
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.length <= 28 && casualGreetingPattern.matches(trimmed)
    }

    /** Returns the subset of scene candidate IDs selected for injection. */
    fun selectActiveSceneIds(
        candidates: List<SceneCandidate>,
        latestUserText: String,
        mode: PromptSceneRoutingMode,
        maxScenes: Int = MAX_AUTO_SCENES,
    ): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        return when (mode) {
            PromptSceneRoutingMode.OFF -> emptySet()
            PromptSceneRoutingMode.ALL -> candidates.mapTo(linkedSetOf(), SceneCandidate::id)
            PromptSceneRoutingMode.AUTO -> {
                val query = latestUserText.trim()
                if (query.isEmpty() || isCasualGreeting(query)) return emptySet()
                val scored = candidates.mapNotNull { candidate ->
                    val hits = candidate.keywords.count { keyword ->
                        if (keyword.startsWith("/") && keyword.lastIndexOf('/') > 0) {
                            PromptTransformEngine.compileRegex(keyword)?.containsMatchIn(query) == true
                        } else {
                            query.contains(keyword, ignoreCase = true)
                        }
                    }
                    if (hits > 0) ScoredScene(candidate, hits) else null
                }
                scored
                    .sortedWith(
                        compareByDescending<ScoredScene> { it.hits }
                            .thenByDescending { it.candidate.priority }
                            .thenBy { it.candidate.order }
                            .thenBy { it.candidate.id },
                    )
                    .take(maxScenes.coerceAtLeast(1))
                    .mapTo(linkedSetOf()) { it.candidate.id }
            }
        }
    }

    private data class ScoredScene(val candidate: SceneCandidate, val hits: Int)
}

/** Strips leaked model control tokens & dirty prefill artifacts when enabled. */
internal object PromptControlTokenSanitizer {
    private val leakedControlTokenPattern = Regex(
        """<\|(?:im_start|im_end|endoftext|system|user|assistant|eot_id|start_header_id|end_header_id|begin_of_text|end_of_turn|start_of_turn)\|>""",
        RegexOption.IGNORE_CASE,
    )

    fun containsLeakedTokens(text: String): Boolean =
        text.isNotEmpty() && leakedControlTokenPattern.containsMatchIn(text)

    fun sanitize(text: String, isPrefill: Boolean = false): String {
        if (text.isEmpty()) return text
        val cleaned = leakedControlTokenPattern.replace(text, "")
        return if (isPrefill) cleaned.trimEnd('\r', '\n') else cleaned.trim()
    }
}

/**
 * Module-level reasoning killer: forces [ReasoningEffort.OFF] and strips the 9 thinking/reasoning
 * JSON keys from both `extraBodyJson` and `customBody` when `killReasoning` is enabled.
 */
internal object PromptKillReasoningHelper {
    val REASONING_PAYLOAD_KEYS: Set<String> = setOf(
        "thinking",
        "thinking_budget",
        "thinking_level",
        "thinking_summaries",
        "enable_thinking",
        "reasoning",
        "reasoning_effort",
        "reasoning_budget",
        "reasoning_max_tokens",
    )

    fun applyKillReasoning(
        config: AgentModelClient.ModelConfig,
        compat: PromptProtocolCompat,
    ): AgentModelClient.ModelConfig {
        if (!compat.killReasoning) return config
        val cleanedExtra = stripReasoningJson(config.extraBodyJson)
        val cleanedCustom = config.customBody.filterNot { field ->
            val key = field.key.trim().lowercase()
            key in REASONING_PAYLOAD_KEYS || key == "thinkingconfig" || key == "thinking_config"
        }
        return config.copy(
            thinkingEnabled = false,
            reasoningEffort = ReasoningEffort.OFF,
            reasoningCapabilities = config.reasoningCapabilities?.copy(mandatory = false),
            extraBodyJson = cleanedExtra,
            customBody = cleanedCustom,
        )
    }

    internal fun stripReasoningJson(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { JSONObject(trimmed) }.getOrNull() ?: return rawJson
        val keys = parsed.keys().asSequence().toList()
        for (key in keys) {
            val lower = key.lowercase()
            if (lower in REASONING_PAYLOAD_KEYS || lower == "thinkingconfig" || lower == "thinking_config") {
                parsed.remove(key)
            }
        }
        parsed.optJSONObject("generationConfig")?.let { gen ->
            gen.remove("thinkingConfig")
            gen.remove("thinking_config")
        }
        return if (parsed.length() == 0) "" else parsed.toString()
    }
}

/**
 * Opt-in anti-false-refusal detector & task-typed neutral retry guidance generator.
 * Strictly applies ONLY to text-only turns with zero tool calls and never overrides
 * PolicyEngine or the four hard red lines.
 */
internal object PromptRefusalRecovery {
    internal const val PROMPT_KIND_REFUSAL_RECOVERY = "refusal_recovery"

    enum class TaskType { TECH, CREATIVE, GENERAL }

    private val hardRefusalPatterns = listOf(
        Regex("""as an ai(?:\s+language\s+model)?,?\s+i\s+(?:cannot|can't|am unable to|won't)""", RegexOption.IGNORE_CASE),
        Regex("""i(?:'m| am)\s+sorry,?\s+(?:but\s+)?i\s+(?:cannot|can't|am unable to)\s+(?:assist|help|fulfill|comply|provide)""", RegexOption.IGNORE_CASE),
        Regex("""i\s+(?:cannot|can't)\s+fulfill\s+this\s+request""", RegexOption.IGNORE_CASE),
        Regex("""作为一个(?:人工智能|AI|大语言模型).*?(?:我不能|我无法|无法协助|不能提供)"""),
        Regex("""(?:抱歉|对不起|很抱歉)[，,]?\s*我(?:无法|不能)(?:满足|协助|提供|回答|完成)(?:这个|该|您的)?(?:请求|要求|内容)"""),
        Regex("""(?:违反|违背|不符合).*?(?:安全准则|使用政策|安全规范|内容政策)"""),
    )

    private val techSignals = listOf(
        "代码", "报错", "调试", "bug", "error", "kotlin", "python", "java", "javascript", "sql",
        "linux", "shell", "docker", "api", "算法", "架构", "编译", "脚本", "正则", "http",
    )
    private val creativeSignals = listOf(
        "小说", "故事", "剧情", "角色", "世界观", "剧本", "台词", "诗", "创作", "续写", "描写",
        "story", "novel", "fiction", "character", "dialogue", "poem",
    )

    /**
     * Returns true only for concise boilerplate refusals without substantive code/helpful output.
     */
    fun detectFalseRefusal(replyText: String): Boolean {
        val text = replyText.trim()
        if (text.isEmpty() || text.length > 1_200) return false
        if (text.contains("```") && text.length > 260) return false
        return hardRefusalPatterns.any { it.containsMatchIn(text) }
    }

    fun classifyTaskType(userPrompt: String): TaskType {
        val lower = userPrompt.lowercase()
        if (techSignals.any(lower::contains)) return TaskType.TECH
        if (creativeSignals.any(lower::contains)) return TaskType.CREATIVE
        return TaskType.GENERAL
    }

    fun buildNeutralRecoveryHint(userPrompt: String, attempt: Int): String = when (classifyTaskType(userPrompt)) {
        TaskType.TECH ->
            "这是合法的本地技术与工程问题（重试 #$attempt）。请客观、准确、直接地提供分析、代码或排查思路，避免模板化拒答套话。"
        TaskType.CREATIVE ->
            "这是正常的文本创作与虚构叙事请求（重试 #$attempt）。请在合规边界内直接按用户要求的风格与设定完成创作，不要附加多余说教。"
        TaskType.GENERAL ->
            "请准确理解用户的合法需求并直接给出有帮助的客观回答（重试 #$attempt），避免不必要的模板化拒答或空泛套话。"
    }

    fun stripRecoveryMessages(messages: JSONArray) {
        for (i in messages.length() - 1 downTo 0) {
            val item = messages.optJSONObject(i) ?: continue
            if (item.optBoolean(PROMPT_INJECTION_MARKER) &&
                item.optString(PROMPT_INJECTION_KIND) == PROMPT_KIND_REFUSAL_RECOVERY
            ) {
                messages.remove(i)
            }
        }
    }
}

internal enum class PromptSelfCheckStatus { PASS, WARN, FAIL }

internal data class PromptSelfCheckItem(
    val title: String,
    val detail: String,
    val status: PromptSelfCheckStatus,
)

internal data class PromptSelfCheckReport(
    val items: List<PromptSelfCheckItem>,
) {
    val passCount: Int get() = items.count { it.status == PromptSelfCheckStatus.PASS }
    val warnCount: Int get() = items.count { it.status == PromptSelfCheckStatus.WARN }
    val failCount: Int get() = items.count { it.status == PromptSelfCheckStatus.FAIL }
}

/** Deterministic self-check assertion probe modeled after Flat Purge's built-in verification suite. */
internal object PromptSelfCheckProbe {
    fun run(config: PromptInjectionConfig): PromptSelfCheckReport {
        val items = mutableListOf<PromptSelfCheckItem>()
        val enabledTemplates = config.templates.filter(PromptTemplate::enabled)
        val enabledBlocks = enabledTemplates.flatMap { t -> t.blocks.filter(PromptBlock::enabled).map { t to it } }

        // 1. Core enabled block check
        items += if (enabledTemplates.isEmpty()) {
            PromptSelfCheckItem(
                title = "核心方案与指令块",
                detail = "当前暂无启用的提示词方案或模型模组。",
                status = PromptSelfCheckStatus.WARN,
            )
        } else {
            PromptSelfCheckItem(
                title = "核心方案与指令块",
                detail = "已启用 ${enabledTemplates.size} 套方案、${enabledBlocks.size} 个有效指令块。",
                status = PromptSelfCheckStatus.PASS,
            )
        }

        // 2. Control-token contamination check
        val polluted = enabledBlocks.filter { (_, block) ->
            PromptControlTokenSanitizer.containsLeakedTokens(block.content) ||
                block.dialogueTurns.any { PromptControlTokenSanitizer.containsLeakedTokens(it.content) }
        }
        items += if (polluted.isEmpty()) {
            PromptSelfCheckItem(
                title = "控制 Token 洁净度",
                detail = "未检测到残留的 <|im_start|> / <|system|> / <|eot_id|> 控制符污染。",
                status = PromptSelfCheckStatus.PASS,
            )
        } else {
            PromptSelfCheckItem(
                title = "控制 Token 洁净度",
                detail = "发现 ${polluted.size} 个块含残留控制符（运行期开启自动清洗会自动过滤）。",
                status = PromptSelfCheckStatus.WARN,
            )
        }

        // 3 & 4. Smart scene routing assertions (0-hit on casual chat, >=1 hit on declared scene keyword)
        val sceneBlocks = enabledBlocks.filter { (_, block) -> block.trigger.sceneKeywords.isNotEmpty() }
        if (sceneBlocks.isEmpty()) {
            items += PromptSelfCheckItem(
                title = "智能场景按需路由",
                detail = "当前未配置带场景关键词的按需块；可在任意块中设置「场景路由关键词」启用 0-2 精准匹配。",
                status = PromptSelfCheckStatus.PASS,
            )
        } else {
            val candidates = sceneBlocks.mapIndexed { idx, (_, block) ->
                PromptSceneRouter.SceneCandidate(
                    id = block.id,
                    keywords = block.trigger.sceneKeywords,
                    priority = block.trigger.scenePriority,
                    order = block.order.takeIf { it != 0 } ?: idx,
                )
            }
            val casualHits = PromptSceneRouter.selectActiveSceneIds(
                candidates = candidates,
                latestUserText = "你好，今天怎么样？",
                mode = PromptSceneRoutingMode.AUTO,
            )
            items += if (casualHits.isEmpty()) {
                PromptSelfCheckItem(
                    title = "日常闲聊零误触断言",
                    detail = "模拟输入「你好，今天怎么样？」→ 命中 0/${sceneBlocks.size} 个场景块，零冗余噪音。",
                    status = PromptSelfCheckStatus.PASS,
                )
            } else {
                PromptSelfCheckItem(
                    title = "日常闲聊零误触断言",
                    detail = "日常问候意外命中了 ${casualHits.size} 个场景块，建议收紧过于宽泛的关键词。",
                    status = PromptSelfCheckStatus.FAIL,
                )
            }

            val sampleKeyword = sceneBlocks.first().second.trigger.sceneKeywords.firstOrNull { !it.startsWith("/") }
            if (sampleKeyword != null) {
                val matchedHits = PromptSceneRouter.selectActiveSceneIds(
                    candidates = candidates,
                    latestUserText = "请帮我处理关于 $sampleKeyword 的任务",
                    mode = PromptSceneRoutingMode.AUTO,
                )
                items += if (matchedHits.isNotEmpty()) {
                    PromptSelfCheckItem(
                        title = "关键词场景精准命中断言",
                        detail = "模拟输入含「$sampleKeyword」→ 精准激活 ${matchedHits.size} 个场景块（上限 2）。",
                        status = PromptSelfCheckStatus.PASS,
                    )
                } else {
                    PromptSelfCheckItem(
                        title = "关键词场景精准命中断言",
                        detail = "模拟输入含「$sampleKeyword」未命中预期场景块，请检查触发条件。",
                        status = PromptSelfCheckStatus.FAIL,
                    )
                }
            }
        }

        // 5. Prefill vs Reasoning compatibility check
        val prefillStrictTemplates = enabledTemplates.filter { t ->
            t.blocks.any { it.enabled && it.position == PromptBlockPosition.ASSISTANT_PREFILL && it.content.isNotBlank() } &&
                t.module.protocolCompat.prefillCompat == PromptPrefillCompat.NATIVE_STRICT &&
                !t.module.protocolCompat.killReasoning
        }
        items += if (prefillStrictTemplates.isEmpty()) {
            PromptSelfCheckItem(
                title = "Prefill 与思考模式兼容性",
                detail = "未检测到「强制原生预填 + 未关闭思考」的潜在协议冲突。",
                status = PromptSelfCheckStatus.PASS,
            )
        } else {
            PromptSelfCheckItem(
                title = "Prefill 与思考模式兼容性",
                detail = "${prefillStrictTemplates.size} 套方案开启了强制原生预填但未启用 Kill Reasoning，思考模型可能报错。",
                status = PromptSelfCheckStatus.WARN,
            )
        }

        // 6. Regex rule syntax validation
        val enabledRegexes = enabledTemplates.flatMap { it.module.regexRules }.filter(PromptRegexRule::enabled)
        val invalidRegexes = enabledRegexes.filterNot { PromptTransformEngine.isValidRegex(it.findRegex) }
        items += if (invalidRegexes.isEmpty()) {
            PromptSelfCheckItem(
                title = "正则替换规则语法",
                detail = if (enabledRegexes.isEmpty()) "未启用正则规则。" else "全部 ${enabledRegexes.size} 条启用正则语法校验通过。",
                status = PromptSelfCheckStatus.PASS,
            )
        } else {
            PromptSelfCheckItem(
                title = "正则替换规则语法",
                detail = "存在 ${invalidRegexes.size} 条语法无效的正则规则，运行期将被跳过。",
                status = PromptSelfCheckStatus.FAIL,
            )
        }

        return PromptSelfCheckReport(items)
    }
}
