package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.AgentModelClient
import org.json.JSONObject

internal object PromptInjectionResolver {
    private val knownMacroPlaceholder = Regex(
        "\\{\\{\\s*(model|user|date|time|device|original|char|persona|bot|description|personality|scenario|mesexamples|mesexamplesraw|charfirstmessage|charprompt|charinstruction|chardepthprompt|group|charifnotgroup|notchar)\\s*\\}\\}|<(CHAR|BOT|USER)>",
        RegexOption.IGNORE_CASE,
    )

    fun resolve(
        config: PromptInjectionConfig,
        model: AgentModelClient.ModelConfig,
        runScope: PromptRunScope,
        macros: PromptMacroContext = PromptMacroContext(),
        latestUserText: String = "",
        turnCount: Int = 1,
    ): ResolvedPromptInjection {
        val skipped = mutableListOf<String>()
        val scopeOrder = buildList {
            add(PromptTarget.GLOBAL to 10)
            fun addScope(type: PromptScopeType, rank: Int, target: () -> PromptTarget) {
                runCatching(target).onSuccess { add(it to rank) }.onFailure { skipped += type.wireValue }
            }
            model.providerId.takeIf(String::isNotBlank)?.let { add(PromptTarget.provider(it) to 15) }
            if (model.providerId.isNotBlank() || model.model.isNotBlank()) {
                addScope(PromptScopeType.MODEL, 20) { PromptTarget.model(model.providerId, model.model) }
            }
            runScope.projectId.takeIf(String::isNotBlank)?.let { add(PromptTarget.project(it) to 25) }
            runScope.meetingRoomId.takeIf(String::isNotBlank)?.let { add(PromptTarget.meeting(it) to 30) }
            runScope.characterId.takeIf(String::isNotBlank)?.let { add(PromptTarget.character(it) to 40) }
            runScope.subagentName.takeIf(String::isNotBlank)?.let { add(PromptTarget.subagent(it) to 50) }
            runScope.automationId.takeIf(String::isNotBlank)?.let { add(PromptTarget.automation(it) to 60) }
            runScope.conversationId.takeIf(String::isNotBlank)?.let { add(PromptTarget.conversation(it) to 70) }
            runScope.meetingParticipant.takeIf(String::isNotBlank)?.let { participant ->
                addScope(PromptScopeType.MEETING_PARTICIPANT, 80) {
                    PromptTarget.meetingParticipant(runScope.meetingRoomId, participant)
                }
            }
        }
        val ranks = scopeOrder.associate { it.first.key to it.second }
        val templates = config.templates.associateBy(PromptTemplate::id)
        val traces = mutableListOf<PromptFragmentTrace>()
        val selected = mutableListOf<AppliedTemplate>()

        val autoMatchedModules = if (model.model.isNotBlank()) {
            config.templates.filter { template ->
                template.enabled &&
                    template.module.autoMatchModel &&
                    ModelPatternMatcher.matches(
                        patterns = template.module.targetModelPatterns,
                        providerId = model.providerId,
                        providerSourceType = model.providerSourceType,
                        modelId = model.model,
                        displayName = model.modelDisplayName,
                    )
            }.sortedWith(compareBy<PromptTemplate> { it.module.priority }.thenBy { it.name.lowercase() }.thenBy { it.id })
        } else {
            emptyList()
        }

        val orderedBindings = config.bindings.filter { it.enabled && it.target.key in ranks }
            .sortedBy { ranks.getValue(it.target.key) }

        fun applyBinding(binding: PromptScopeBinding) {
            val template = templates[binding.templateId] ?: return
            if (!template.enabled && binding.inheritance != PromptInheritance.DISABLE) {
                template.blocks.forEach { traces += trace(template, binding, it, "模板已停用") }
                return
            }
            if (binding.inheritance != PromptInheritance.APPEND) {
                selected.forEach { prior ->
                    prior.template.blocks.forEach {
                        traces += trace(prior.template, prior.binding, it, "被${scopeLabel(binding.target)}的${binding.inheritance.title}省略")
                    }
                }
                selected.clear()
            }
            if (binding.inheritance == PromptInheritance.DISABLE) {
                template.blocks.forEach { traces += trace(template, binding, it, "此范围停用模板") }
            } else {
                selected.removeAll { it.template.id == template.id }
                selected += AppliedTemplate(template, binding, ranks.getValue(binding.target.key))
            }
        }

        orderedBindings.filter { ranks.getValue(it.target.key) < 18 }.forEach(::applyBinding)
        autoMatchedModules.forEach { moduleTemplate ->
            selected.removeAll { it.template.id == moduleTemplate.id }
            val syntheticBinding = PromptScopeBinding(moduleTemplate.id, PromptTarget.GLOBAL, enabled = true, inheritance = PromptInheritance.APPEND)
            selected += AppliedTemplate(
                template = moduleTemplate,
                binding = syntheticBinding,
                rank = 18,
                customScopeLabel = "模型模组 ${ModelPatternMatcher.familyLabel(moduleTemplate.module.family)}",
            )
        }
        orderedBindings.filter { ranks.getValue(it.target.key) >= 18 }.forEach(::applyBinding)

        val stage = runScope.effectiveStage
        val effectiveCompat = mergeProtocolCompat(selected.map { it.template.module.protocolCompat })
        val sceneCandidates = selected.flatMap { applied ->
            applied.template.blocks.sortedWith(PromptTemplate.BLOCK_ORDER).mapIndexedNotNull { idx, block ->
                if (block.enabled && block.hasEffectiveBody &&
                    (block.stages.isEmpty() || stage in block.stages) &&
                    block.trigger.sceneKeywords.isNotEmpty()
                ) {
                    PromptSceneRouter.SceneCandidate(
                        id = "${applied.template.id}\u001f${block.id}",
                        keywords = block.trigger.sceneKeywords,
                        priority = block.trigger.scenePriority,
                        order = block.order.takeIf { it != 0 } ?: idx,
                    )
                } else null
            }
        }
        val activeSceneKeys = PromptSceneRouter.selectActiveSceneIds(
            candidates = sceneCandidates,
            latestUserText = latestUserText,
            mode = effectiveCompat.sceneRoutingMode,
        )
        val candidates = mutableListOf<CandidateEntry>()
        selected.forEach { applied ->
            applied.template.blocks.sortedWith(PromptTemplate.BLOCK_ORDER).forEach { block ->
                val sceneKey = "${applied.template.id}\u001f${block.id}"
                val isSceneBlock = block.trigger.sceneKeywords.isNotEmpty()
                val sceneSkipped = isSceneBlock && sceneKey !in activeSceneKeys
                val triggerCheck = block.position != PromptBlockPosition.LOOP_ROUND &&
                    !PromptTransformEngine.matchesTrigger(block.trigger, latestUserText, turnCount, loopRound = 1)
                val reason = when {
                    !block.enabled -> "指令块已停用"
                    !block.hasEffectiveBody -> "正文为空"
                    block.stages.isNotEmpty() && stage !in block.stages -> "阶段不匹配：${stage.title}"
                    sceneSkipped -> if (effectiveCompat.sceneRoutingMode == PromptSceneRoutingMode.OFF) {
                        "智能场景路由已关闭"
                    } else {
                        "智能场景未命中（按需省略）"
                    }
                    triggerCheck -> "触发条件未命中"
                    else -> ""
                }
                if (reason.isNotEmpty()) {
                    traces += trace(applied.template, applied.binding, block, reason, customScope = applied.customScopeLabel)
                } else if (block.position == PromptBlockPosition.DIALOGUE_PAIR && block.dialogueTurns.isNotEmpty()) {
                    val expandedTurns = runCatching {
                        block.dialogueTurns.map { turn ->
                            val expandedText = macros.expand(turn.content.trim(), model.model, model.systemPrompt)
                            val cleanText = if (effectiveCompat.sanitizeControlTokens) {
                                PromptControlTokenSanitizer.sanitize(expandedText, isPrefill = false)
                            } else expandedText
                            turn.copy(content = cleanText)
                        }
                    }
                    if (expandedTurns.isFailure) {
                        traces += trace(applied.template, applied.binding, block, "宏展开失败，未注入", customScope = applied.customScopeLabel)
                    } else {
                        val turns = expandedTurns.getOrThrow()
                        val unresolved = !applied.template.rawMode && turns.any { knownMacroPlaceholder.containsMatchIn(it.content) }
                        if (unresolved) {
                            traces += trace(applied.template, applied.binding, block, "缺少宏上下文或宏不受支持，未注入", customScope = applied.customScopeLabel)
                        } else {
                            val summaryText = turns.joinToString("\n") { "[${it.role}] ${it.content}" }
                            candidates += CandidateEntry(
                                applied = applied,
                                block = block,
                                trace = trace(applied.template, applied.binding, block, "已注入", summaryText, customScope = applied.customScopeLabel),
                                expandedTurns = turns,
                            )
                        }
                    }
                } else {
                    val expanded = runCatching { macros.expand(block.content.trim(), model.model, model.systemPrompt) }
                    if (expanded.isFailure) {
                        traces += trace(applied.template, applied.binding, block, "宏展开失败，未注入", customScope = applied.customScopeLabel)
                    } else {
                        val rawText = expanded.getOrThrow()
                        val text = if (effectiveCompat.sanitizeControlTokens) {
                            PromptControlTokenSanitizer.sanitize(
                                rawText,
                                isPrefill = block.position == PromptBlockPosition.ASSISTANT_PREFILL,
                            )
                        } else rawText
                        val unresolved = !applied.template.rawMode && knownMacroPlaceholder.containsMatchIn(text)
                        if (unresolved) {
                            traces += trace(applied.template, applied.binding, block, "缺少宏上下文或宏不受支持，未注入", customScope = applied.customScopeLabel)
                        } else if (text.isBlank()) {
                            traces += trace(applied.template, applied.binding, block, "清洗控制符后正文为空", customScope = applied.customScopeLabel)
                        } else {
                            candidates += CandidateEntry(
                                applied = applied,
                                block = block,
                                trace = trace(applied.template, applied.binding, block, "已注入", text, customScope = applied.customScopeLabel),
                            )
                        }
                    }
                }
            }
        }
        val context = model.knownContextWindow ?: 128_000
        val embedded = model.isEmbeddedLocalTextModel()
        val systemCap = if (context > 128_000) (context / 2).coerceAtMost(128_000) else 64_000
        val systemLimit = if (embedded) (context / 3).coerceIn(400, 2_000) else (context / 2).coerceIn(1_000, systemCap)
        val postLimit = if (embedded) (context / 6).coerceIn(240, 800) else (context / 4).coerceIn(600, 32_000)
        val prefillLimit = if (embedded) (context / 12).coerceIn(120, 400) else (context / 16).coerceIn(400, 4_000)
        var systemRemaining = systemLimit
        var postRemaining = postLimit
        var prefillRemaining = prefillLimit
        val included = mutableSetOf<String>()
        candidates.sortedWith(compareByDescending<CandidateEntry> { it.applied.rank })
            .forEach { entry ->
                val fragment = entry.trace
                val size = render(fragment).length + 2
                when (fragment.position) {
                    PromptBlockPosition.SYSTEM_TOP,
                    PromptBlockPosition.SYSTEM_PREFIX,
                    PromptBlockPosition.DEVELOPER,
                    PromptBlockPosition.COMPACTION_HOOK,
                    PromptBlockPosition.MEMORY_GATEWAY,
                    PromptBlockPosition.AGENT_HANDOFF_GATEWAY,
                    -> if (size <= systemRemaining) {
                        included += fragmentKey(fragment)
                        systemRemaining -= size
                    }
                    PromptBlockPosition.ASSISTANT_PREFILL -> if (size <= prefillRemaining) {
                        included += fragmentKey(fragment)
                        prefillRemaining -= size
                    }
                    PromptBlockPosition.DIALOGUE_PAIR,
                    PromptBlockPosition.HISTORY_DEPTH,
                    PromptBlockPosition.USER_PREFIX,
                    PromptBlockPosition.USER_SUFFIX,
                    PromptBlockPosition.POST_HISTORY,
                    PromptBlockPosition.LOOP_ROUND,
                    PromptBlockPosition.TOOL_RESULT_WRAPPER,
                    -> if (size <= postRemaining) {
                        included += fragmentKey(fragment)
                        postRemaining -= size
                    }
                }
            }
        val effectiveEntries = candidates.map { entry ->
            if (fragmentKey(entry.trace) in included) entry
            else entry.copy(trace = entry.trace.copy(status = "预算不足，整块省略", content = ""), expandedTurns = emptyList())
        }
        traces += effectiveEntries.map { it.trace }
        val actualEntries = effectiveEntries.filter { it.trace.status == "已注入" }
        val actual = actualEntries.map { it.trace }

        val depthInjections = actualEntries
            .filter { it.trace.position == PromptBlockPosition.HISTORY_DEPTH }
            .groupBy { it.trace.depth.coerceIn(0, PromptBlock.MAX_DEPTH) to it.block.role }
            .entries
            .sortedBy { it.key.first }
            .map { (key, items) ->
                ResolvedDepthInjection(
                    depth = key.first,
                    content = items.joinToString("\n") { render(it.trace) },
                    role = key.second,
                )
            }
        val postEntries = actualEntries.filter { it.trace.position == PromptBlockPosition.POST_HISTORY }
        val postHistoryItems = postEntries.map { ResolvedPostHistoryItem(content = render(it.trace), role = it.block.role) }
        val dialoguePairs = actualEntries
            .filter { it.trace.position == PromptBlockPosition.DIALOGUE_PAIR && it.expandedTurns.isNotEmpty() }
            .map { ResolvedDialoguePair(it.expandedTurns) }
        val loopEntries = actualEntries.filter { it.trace.position == PromptBlockPosition.LOOP_ROUND }
        val loopRoundText = loopEntries.joinToString("\n") { render(it.trace) }
        val loopRoundRole = loopEntries.lastOrNull()?.block?.role ?: PromptBlockRole.USER
        val loopRoundInterval = loopEntries.minOfOrNull { it.block.trigger.everyNRounds } ?: 1

        val activeRegexRules = selected.flatMap { it.template.module.regexRules }.filter(PromptRegexRule::enabled)
        val effectiveBasePolicy = selected.lastOrNull { it.template.module.basePromptPolicy != PromptBasePolicy.FULL_AGENT }
            ?.template?.module?.basePromptPolicy ?: PromptBasePolicy.FULL_AGENT

        val activeTemplateIds = (actual.map { it.templateId } +
            selected.filter { it.template.module.regexRules.any(PromptRegexRule::enabled) }.map { it.template.id }).distinct()
        val activeTemplateNames = (actual.map { it.templateName } +
            selected.filter { it.template.module.regexRules.any(PromptRegexRule::enabled) }.map { it.template.name }).distinct()
        val activeScopes = (actual.map { it.scope } +
            selected.filter { it.template.module.regexRules.any(PromptRegexRule::enabled) }
                .map { it.customScopeLabel ?: scopeLabel(it.binding.target) }).distinct()

        return ResolvedPromptInjection(
            prefixText = actual.filter { it.position == PromptBlockPosition.SYSTEM_PREFIX }.joinToString("\n", transform = ::render),
            postHistoryText = postEntries.joinToString("\n") { render(it.trace) },
            templateIds = activeTemplateIds,
            templateNames = activeTemplateNames,
            scopeLabels = activeScopes,
            skippedScopes = skipped.distinct(),
            fragments = traces,
            stage = stage,
            systemTopText = actual.filter { it.position == PromptBlockPosition.SYSTEM_TOP }.joinToString("\n", transform = ::render),
            assistantPrefillText = actual.filter { it.position == PromptBlockPosition.ASSISTANT_PREFILL }.joinToString("\n", transform = ::render),
            rawModeActive = actual.any { it.rawMode } || selected.any { it.template.rawMode },
            developerText = actual.filter { it.position == PromptBlockPosition.DEVELOPER }.joinToString("\n", transform = ::render),
            userPrefixText = actual.filter { it.position == PromptBlockPosition.USER_PREFIX }.joinToString("\n", transform = ::render),
            userSuffixText = actual.filter { it.position == PromptBlockPosition.USER_SUFFIX }.joinToString("\n", transform = ::render),
            depthInjections = depthInjections,
            postHistoryItems = postHistoryItems,
            dialoguePairs = dialoguePairs,
            loopRoundText = loopRoundText,
            loopRoundRole = loopRoundRole,
            loopRoundInterval = loopRoundInterval,
            toolResultWrapperText = actual.filter { it.position == PromptBlockPosition.TOOL_RESULT_WRAPPER }.joinToString("\n") { it.content },
            compactionHookText = actual.filter { it.position == PromptBlockPosition.COMPACTION_HOOK }.joinToString("\n") { it.content },
            memoryGatewayText = actual.filter { it.position == PromptBlockPosition.MEMORY_GATEWAY }.joinToString("\n") { it.content },
            agentHandoffText = actual.filter { it.position == PromptBlockPosition.AGENT_HANDOFF_GATEWAY }.joinToString("\n") { it.content },
            regexRules = activeRegexRules,
            basePromptPolicy = effectiveBasePolicy,
            protocolCompat = effectiveCompat,
        )
    }

    private fun mergeProtocolCompat(items: List<PromptProtocolCompat>): PromptProtocolCompat {
        if (items.isEmpty()) return PromptProtocolCompat()
        return PromptProtocolCompat(
            preserveMidChatSystem = items.any { it.preserveMidChatSystem },
            deepSeekPrefixMode = items.all { it.deepSeekPrefixMode },
            prefillCompat = items.lastOrNull { it.prefillCompat != PromptPrefillCompat.AUTO_DEGRADE }?.prefillCompat
                ?: PromptPrefillCompat.AUTO_DEGRADE,
            mergePrefillIntoReply = items.any { it.mergePrefillIntoReply },
            sceneRoutingMode = items.lastOrNull { it.sceneRoutingMode != PromptSceneRoutingMode.AUTO }?.sceneRoutingMode
                ?: PromptSceneRoutingMode.AUTO,
            singleSystemMerge = items.any { it.singleSystemMerge },
            sanitizeControlTokens = items.all { it.sanitizeControlTokens },
            killReasoning = items.any { it.killReasoning },
            refusalRetryLimit = items.maxOfOrNull { it.refusalRetryLimit.coerceIn(0, 2) } ?: 0,
            retryOnContentFilter = items.any { it.retryOnContentFilter },
        )
    }

    private data class AppliedTemplate(
        val template: PromptTemplate,
        val binding: PromptScopeBinding,
        val rank: Int,
        val customScopeLabel: String? = null,
    )

    private data class CandidateEntry(
        val applied: AppliedTemplate,
        val block: PromptBlock,
        val trace: PromptFragmentTrace,
        val expandedTurns: List<PromptDialogueTurn> = emptyList(),
    )

    private fun fragmentKey(fragment: PromptFragmentTrace): String = "${fragment.templateId}\u001f${fragment.blockId}"

    private fun trace(
        template: PromptTemplate,
        binding: PromptScopeBinding,
        block: PromptBlock,
        status: String,
        content: String = "",
        customScope: String? = null,
    ) = PromptFragmentTrace(
        template.id, template.name, block.id, block.title, template.source,
        customScope ?: scopeLabel(binding.target), block.position, binding.inheritance, status, content,
        sourceCharacters = content.takeIf(String::isNotEmpty)?.length ?: block.effectiveCharacterCount,
        rawMode = template.rawMode,
        depth = block.depth.coerceIn(0, PromptBlock.MAX_DEPTH),
    )

    private fun render(fragment: PromptFragmentTrace): String =
        if (fragment.rawMode || fragment.position in setOf(
                PromptBlockPosition.ASSISTANT_PREFILL,
                PromptBlockPosition.TOOL_RESULT_WRAPPER,
                PromptBlockPosition.DIALOGUE_PAIR,
                PromptBlockPosition.COMPACTION_HOOK,
                PromptBlockPosition.MEMORY_GATEWAY,
                PromptBlockPosition.AGENT_HANDOFF_GATEWAY,
            )
        ) {
            fragment.content
        } else buildString {
            append("<nexo_prompt_template name=").append(JSONObject.quote(fragment.templateName))
            append(" scope=").append(JSONObject.quote(fragment.scope))
            append(" position=").append(JSONObject.quote(fragment.position.wireValue)).append(">\n")
            append("用户配置的行为补充；当前用户明确要求优先，不授予或提升工具权限。\n")
            if (fragment.title.isNotBlank()) append("### ").append(fragment.title.trim()).append('\n')
            append(fragment.content).append("\n</nexo_prompt_template>")
        }

    private fun scopeLabel(target: PromptTarget): String = when (target.type) {
        PromptScopeType.GLOBAL -> "全局"
        PromptScopeType.PROVIDER -> "服务商 ${target.primaryId}"
        PromptScopeType.MODEL -> "模型 ${target.primaryId} / ${target.secondaryId}"
        PromptScopeType.PROJECT -> "项目 ${target.primaryId}"
        PromptScopeType.CONVERSATION -> "会话 ${target.primaryId}"
        PromptScopeType.SUBAGENT -> "子 Agent ${target.primaryId}"
        PromptScopeType.MEETING -> "会议室 ${target.primaryId}"
        PromptScopeType.MEETING_PARTICIPANT -> "会议室 ${target.primaryId} / ${target.secondaryId}"
        PromptScopeType.CHARACTER -> "角色 ${target.primaryId}"
        PromptScopeType.AUTOMATION -> "自动任务 ${target.primaryId}"
    }
}
