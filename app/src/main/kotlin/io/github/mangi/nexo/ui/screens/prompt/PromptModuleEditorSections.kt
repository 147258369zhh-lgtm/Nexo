package io.github.mangi.nexo.ui.screens.prompt

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.prompt.ModelPatternMatcher
import io.github.mangi.nexo.agent.prompt.PromptBasePolicy
import io.github.mangi.nexo.agent.prompt.PromptBlock
import io.github.mangi.nexo.agent.prompt.PromptBlockPosition
import io.github.mangi.nexo.agent.prompt.PromptBlockRole
import io.github.mangi.nexo.agent.prompt.PromptDialogueTurn
import io.github.mangi.nexo.agent.prompt.PromptModuleMeta
import io.github.mangi.nexo.agent.prompt.PromptPrefillCompat
import io.github.mangi.nexo.agent.prompt.PromptRegexPlacement
import io.github.mangi.nexo.agent.prompt.PromptRegexRule
import io.github.mangi.nexo.agent.prompt.PromptSceneRoutingMode
import io.github.mangi.nexo.agent.prompt.PromptTransformEngine
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField

@Composable
internal fun PromptModuleMetaCard(
    templateId: String,
    module: PromptModuleMeta,
    providers: List<ProviderSetting>,
    onChange: (PromptModuleMeta) -> Unit,
    onExportModuleJson: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val colors = MiuixTheme.colorScheme
    val usableGroups = remember(providers) { UnifiedModelPickerCatalog.filterUsableGroups(providers) }
    val matchedItems = remember(module.targetModelPatterns, usableGroups) {
        if (module.targetModelPatterns.isEmpty()) {
            emptyList()
        } else {
            usableGroups.flatMap { group ->
                group.models.filter { item ->
                    ModelPatternMatcher.matches(
                        patterns = module.targetModelPatterns,
                        providerId = item.providerId,
                        providerSourceType = item.providerSourceType,
                        modelId = item.modelId,
                        displayName = item.displayName,
                    )
                }
            }
        }
    }

    // Comma-safe input buffer: only re-sync from model when external changes (family dropdown / picker) alter the parsed list
    var patternsInput by rememberSaveable(templateId) {
        mutableStateOf(module.targetModelPatterns.joinToString(", "))
    }
    LaunchedEffect(module.targetModelPatterns) {
        val currentParsed = parseCommaPatterns(patternsInput)
        if (currentParsed != module.targetModelPatterns) {
            patternsInput = module.targetModelPatterns.joinToString(", ")
        }
    }

    var showModelPicker by remember { mutableStateOf(false) }
    var showCustomWildcard by rememberSaveable(templateId) { mutableStateOf(false) }
    var protocolExpanded by rememberSaveable(templateId) {
        mutableStateOf(
            module.basePromptPolicy != PromptBasePolicy.FULL_AGENT || !module.protocolCompat.isDefault,
        )
    }
    val protocolChevron by animateFloatAsState(
        targetValue = if (protocolExpanded) 180f else 0f,
        animationSpec = tween(160),
        label = "protocol-chevron",
    )

    val families = ModelPatternMatcher.FAMILIES
    val familyLabels = remember { listOf("不指定家族") + families.map { it.label } }
    val selectedFamilyIndex = remember(module.family) {
        val idx = families.indexOfFirst { it.id.equals(module.family, ignoreCase = true) }
        if (idx >= 0) idx + 1 else 0
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Card 2: Model Auto-Match
        SmallTitle("按模型自动匹配")
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
            insideMargin = PaddingValues(0.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "按模型自动匹配生效",
                    summary = "对话模型命中规则时自动加载本方案，支持多模组叠加，无需逐个手动绑定",
                    checked = module.autoMatchModel,
                    onCheckedChange = { checked ->
                        val nextPatterns = if (checked && module.targetModelPatterns.isEmpty()) {
                            ModelPatternMatcher.defaultPatternsFor(module.family.ifBlank { "universal" })
                        } else {
                            module.targetModelPatterns
                        }
                        onChange(module.copy(autoMatchModel = checked, targetModelPatterns = nextPatterns))
                    },
                )
                AnimatedVisibility(
                    visible = module.autoMatchModel,
                    enter = expandVertically(tween(170)) + fadeIn(tween(140)),
                    exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        NexoSettingsDropdownPreference(
                            title = "目标模型家族",
                            summary = "选择家族会自动填充推荐通配规则",
                            items = familyLabels,
                            selectedIndex = selectedFamilyIndex,
                            onSelectedIndexChange = { idx ->
                                if (idx == 0) {
                                    onChange(module.copy(family = ""))
                                } else {
                                    val chosen = families.getOrNull(idx - 1) ?: return@NexoSettingsDropdownPreference
                                    onChange(
                                        module.copy(
                                            family = chosen.id,
                                            targetModelPatterns = chosen.defaultPatterns,
                                        ),
                                    )
                                }
                            },
                        )
                        NexoSettingsArrowPreference(
                            title = "从已配置模型勾选",
                            summary = if (matchedItems.isNotEmpty()) {
                                "当前规则命中 ${matchedItems.size} 个可用模型"
                            } else {
                                "打开服务商折叠列表直接勾选生效模型"
                            },
                            onClick = { showModelPicker = true },
                        )
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                TagChip(
                                    text = if (matchedItems.isNotEmpty()) {
                                        "命中 ${matchedItems.size} 个本机可用模型"
                                    } else {
                                        "未命中本机模型"
                                    },
                                    tone = if (matchedItems.isNotEmpty()) TagChipTone.Emphasized else TagChipTone.Normal,
                                )
                                Text(
                                    text = if (showCustomWildcard) "收起通配规则" else "编辑通配规则",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = colors.primary,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.clickable { showCustomWildcard = !showCustomWildcard },
                                )
                            }
                            if (matchedItems.isNotEmpty()) {
                                Text(
                                    text = matchedItems.take(5).joinToString("、") { it.displayName } +
                                        if (matchedItems.size > 5) " 等 ${matchedItems.size} 个" else "",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurfaceVariantSummary,
                                    maxLines = 2,
                                )
                            }
                            AnimatedVisibility(visible = showCustomWildcard) {
                                TextField(
                                    value = patternsInput,
                                    onValueChange = { raw ->
                                        patternsInput = raw.take(400)
                                        onChange(module.copy(targetModelPatterns = parseCommaPatterns(raw)))
                                    },
                                    label = "通配规则（逗号分隔，如 claude-*, deepseek-*）",
                                    useLabelAsPlaceholder = true,
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Card 3: Protocol & Compatibility Strategy (collapsible)
        SmallTitle("协议与兼容策略")
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
            insideMargin = PaddingValues(0.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { protocolExpanded = !protocolExpanded }
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "底座与 Prefill 协议选项",
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${module.basePromptPolicy.label} · ${module.protocolCompat.prefillCompat.label}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = if (protocolExpanded) "收起" else "展开",
                        tint = colors.onSurfaceVariantSummary,
                        modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = protocolChevron },
                    )
                }
                AnimatedVisibility(
                    visible = protocolExpanded,
                    enter = expandVertically(tween(170)) + fadeIn(tween(140)),
                    exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        val policies = PromptBasePolicy.entries
                        NexoSettingsDropdownPreference(
                            title = "系统底座精简策略",
                            summary = "不影响运行时工具权限与安全红线",
                            items = policies.map { it.label },
                            selectedIndex = policies.indexOf(module.basePromptPolicy).coerceAtLeast(0),
                            onSelectedIndexChange = { idx ->
                                policies.getOrNull(idx)?.let { onChange(module.copy(basePromptPolicy = it)) }
                            },
                        )
                        val compats = PromptPrefillCompat.entries
                        NexoSettingsDropdownPreference(
                            title = "Prefill 协议兼容策略",
                            items = compats.map { it.label },
                            selectedIndex = compats.indexOf(module.protocolCompat.prefillCompat).coerceAtLeast(0),
                            onSelectedIndexChange = { idx ->
                                compats.getOrNull(idx)?.let {
                                    onChange(module.copy(protocolCompat = module.protocolCompat.copy(prefillCompat = it)))
                                }
                            },
                        )
                        SwitchPreference(
                            title = "中插 System 保位（OpenAI Chat）",
                            summary = "保留历史深度或后置的 system 角色原位，不强行合并到顶部",
                            checked = module.protocolCompat.preserveMidChatSystem,
                            onCheckedChange = {
                                onChange(module.copy(protocolCompat = module.protocolCompat.copy(preserveMidChatSystem = it)))
                            },
                        )
                        SwitchPreference(
                            title = "DeepSeek prefix:true 续写",
                            summary = "命中 DeepSeek 时为末尾助手预填自动附带 prefix: true",
                            checked = module.protocolCompat.deepSeekPrefixMode,
                            onCheckedChange = {
                                onChange(module.copy(protocolCompat = module.protocolCompat.copy(deepSeekPrefixMode = it)))
                            },
                        )
                        SwitchPreference(
                            title = "回复自动拼回 Prefill 前缀",
                            summary = "Anthropic / DeepSeek 续写返回时自动补全开头的预填文本",
                            checked = module.protocolCompat.mergePrefillIntoReply,
                            onCheckedChange = {
                                onChange(module.copy(protocolCompat = module.protocolCompat.copy(mergePrefillIntoReply = it)))
                            },
                        )
                        val routingModes = PromptSceneRoutingMode.entries
                        NexoSettingsDropdownPreference(
                            title = "智能场景按需路由",
                            summary = "仅对配置了场景关键词的块生效；日常闲聊零误触，命中时最多加载 2 个高优场景",
                            items = routingModes.map { it.label },
                            selectedIndex = routingModes.indexOf(module.protocolCompat.sceneRoutingMode).coerceAtLeast(0),
                            onSelectedIndexChange = { idx ->
                                routingModes.getOrNull(idx)?.let {
                                    onChange(module.copy(protocolCompat = module.protocolCompat.copy(sceneRoutingMode = it)))
                                }
                            },
                        )
                        SwitchPreference(
                            title = "合并为单条 System 消息",
                            summary = "将顶部连续 System 块合并为单条消息，降低部分网关/中转对多条 System 的兼容性问题",
                            checked = module.protocolCompat.singleSystemMerge,
                            onCheckedChange = {
                                onChange(module.copy(protocolCompat = module.protocolCompat.copy(singleSystemMerge = it)))
                            },
                        )
                        SwitchPreference(
                            title = "自动清洗控制 Token 与脏预填",
                            summary = "自动剥离残留的 <|im_start|> / <|system|> / <|eot_id|> 特殊控制符与末尾多余换行",
                            checked = module.protocolCompat.sanitizeControlTokens,
                            onCheckedChange = {
                                onChange(module.copy(protocolCompat = module.protocolCompat.copy(sanitizeControlTokens = it)))
                            },
                        )
                        SwitchPreference(
                            title = "模组级强制关闭思考 (Kill Reasoning)",
                            summary = "命中本模组时强制关闭思考深度并剥离 9 个 thinking/reasoning 请求字段",
                            checked = module.protocolCompat.killReasoning,
                            onCheckedChange = {
                                onChange(module.copy(protocolCompat = module.protocolCompat.copy(killReasoning = it)))
                            },
                        )
                        val retryLabels = listOf("关闭 (0)", "最多重试 1 次", "最多重试 2 次")
                        NexoSettingsDropdownPreference(
                            title = "误拒自动回滚重试",
                            summary = "仅作用于无工具调用纯文本轮次，自动回滚临时提示不污染历史；绝不绕过安全红线",
                            items = retryLabels,
                            selectedIndex = module.protocolCompat.refusalRetryLimit.coerceIn(0, 2),
                            onSelectedIndexChange = { idx ->
                                onChange(
                                    module.copy(
                                        protocolCompat = module.protocolCompat.copy(
                                            refusalRetryLimit = idx.coerceIn(0, 2),
                                            retryOnContentFilter = if (idx == 0) false else module.protocolCompat.retryOnContentFilter,
                                        ),
                                    ),
                                )
                            },
                        )
                        if (module.protocolCompat.refusalRetryLimit > 0) {
                            SwitchPreference(
                                title = "命中内容过滤时触发回滚重试",
                                summary = "当上游返回 MODEL_CONTENT_FILTER 且本轮无工具调用时尝试中性澄清重试",
                                checked = module.protocolCompat.retryOnContentFilter,
                                onCheckedChange = {
                                    onChange(module.copy(protocolCompat = module.protocolCompat.copy(retryOnContentFilter = it)))
                                },
                            )
                        }
                    }
                }
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        text = "导出单模组 JSON",
                        onClick = onExportModuleJson,
                    )
                }
            }
        }
    }

    PromptMultiModelPickerSheet(
        show = showModelPicker,
        title = "勾选自动匹配模型",
        subtitle = "勾选的模型将写入当前方案的匹配规则；可随时再编辑通配符。",
        providers = providers,
        initialSelectedKeys = remember(matchedItems) { matchedItems.mapTo(hashSetOf()) { it.modelId } },
        keyOf = { it.modelId },
        onDismiss = { showModelPicker = false },
        onConfirm = { selectedModelIds, _ ->
            val patterns = selectedModelIds.toList().sorted()
            onChange(module.copy(autoMatchModel = true, targetModelPatterns = patterns))
        },
    )
}

@Composable
internal fun PromptBlockRoleDropdown(
    block: PromptBlock,
    onChange: (PromptBlock) -> Unit,
) {
    val supportsRoleChoice = block.position in setOf(
        PromptBlockPosition.HISTORY_DEPTH,
        PromptBlockPosition.POST_HISTORY,
        PromptBlockPosition.LOOP_ROUND,
    )
    if (!supportsRoleChoice) return
    val roles = PromptBlockRole.entries
    NexoSettingsDropdownPreference(
        title = "消息角色（Role）",
        items = roles.map { it.label },
        selectedIndex = roles.indexOf(block.role).coerceAtLeast(0),
        onSelectedIndexChange = { idx ->
            roles.getOrNull(idx)?.let { onChange(block.copy(role = it)) }
        },
    )
}

@Composable
internal fun PromptBlockPositionExtras(
    block: PromptBlock,
    onChange: (PromptBlock) -> Unit,
) {
    if (block.position == PromptBlockPosition.DIALOGUE_PAIR) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "多轮 Few-Shot 对话对（原生 user / assistant 交替注入，兼容四大协议）",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            block.dialogueTurns.forEachIndexed { turnIdx, turn ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    NexoChoiceChip(
                        text = if (turn.role == "assistant") "Assistant" else "User",
                        selected = true,
                        onClick = {
                            val flipped = if (turn.role == "assistant") "user" else "assistant"
                            val updated = block.dialogueTurns.toMutableList().also {
                                it[turnIdx] = turn.copy(role = flipped)
                            }
                            onChange(block.copy(dialogueTurns = updated))
                        },
                    )
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = {
                            val updated = block.dialogueTurns.toMutableList().also { it.removeAt(turnIdx) }
                            onChange(block.copy(dialogueTurns = updated))
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "删除示例轮次",
                            tint = MiuixTheme.colorScheme.error,
                        )
                    }
                }
                TextField(
                    value = turn.content,
                    onValueChange = { value ->
                        val updated = block.dialogueTurns.toMutableList().also {
                            it[turnIdx] = turn.copy(content = value.take(20_000))
                        }
                        onChange(block.copy(dialogueTurns = updated))
                    },
                    label = if (turn.role == "assistant") "示例助手回复" else "示例用户输入",
                    useLabelAsPlaceholder = true,
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (block.dialogueTurns.size < PromptDialogueTurn.MAX_TURNS_PER_BLOCK) {
                TextButton(
                    text = "+ 添加示例轮次",
                    onClick = {
                        val nextRole = if (block.dialogueTurns.lastOrNull()?.role == "user") "assistant" else "user"
                        onChange(block.copy(dialogueTurns = block.dialogueTurns + PromptDialogueTurn(nextRole, "")))
                    },
                )
            }
        }
    }
    when (block.position) {
        PromptBlockPosition.TOOL_RESULT_WRAPPER -> Text(
            text = "可用宏：{{tool_name}}、{{tool_result}}，用于隔离或引导工具结果解读。",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        PromptBlockPosition.MEMORY_GATEWAY -> Text(
            text = "可用宏：{{memory_label}}、{{memory_content}}，用于记忆注入上下文时添加隔离边界。",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        PromptBlockPosition.AGENT_HANDOFF_GATEWAY -> Text(
            text = "在子 Agent、会议室及跨 Agent 交接阶段自动生效，防止跨 Agent 权限提升。",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        PromptBlockPosition.COMPACTION_HOOK -> Text(
            text = "上下文摘要压缩时注入摘要模型，确保压缩后风格、人设与关键约束不丢失。",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        else -> Unit
    }
}

@Composable
internal fun PromptBlockTriggerInputs(
    block: PromptBlock,
    onChange: (PromptBlock) -> Unit,
) {
    if (block.position == PromptBlockPosition.LOOP_ROUND) {
        Text(
            text = "回环刷新间隔：每 ${block.trigger.everyNRounds} 轮工具回环原地替换（不膨胀上下文）",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(1, 2, 3, 5).forEach { interval ->
                NexoChoiceChip(
                    text = "每 $interval 轮",
                    selected = block.trigger.everyNRounds == interval,
                    onClick = { onChange(block.copy(trigger = block.trigger.copy(everyNRounds = interval))) },
                )
            }
        }
        return
    }
    // Comma-safe keyword buffer keyed only by block.id
    var keywordsText by remember(block.id) {
        mutableStateOf(block.trigger.keywords.joinToString(", "))
    }
    LaunchedEffect(block.id, block.trigger.keywords) {
        val parsed = parseCommaKeywords(keywordsText)
        if (parsed != block.trigger.keywords) {
            keywordsText = block.trigger.keywords.joinToString(", ")
        }
    }
    TextField(
        value = keywordsText,
        onValueChange = { raw ->
            keywordsText = raw.take(300)
            onChange(block.copy(trigger = block.trigger.copy(keywords = parseCommaKeywords(raw))))
        },
        label = "关键词触发（可选，留空始终生效；逗号分隔或 /正则/）",
        useLabelAsPlaceholder = true,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    var sceneKeywordsText by remember(block.id) {
        mutableStateOf(block.trigger.sceneKeywords.joinToString(", "))
    }
    LaunchedEffect(block.id, block.trigger.sceneKeywords) {
        val parsed = parseCommaKeywords(sceneKeywordsText)
        if (parsed != block.trigger.sceneKeywords) {
            sceneKeywordsText = block.trigger.sceneKeywords.joinToString(", ")
        }
    }
    TextField(
        value = sceneKeywordsText,
        onValueChange = { raw ->
            sceneKeywordsText = raw.take(400)
            onChange(block.copy(trigger = block.trigger.copy(sceneKeywords = parseCommaKeywords(raw))))
        },
        label = "智能场景路由关键词（选填；设置后按需动态挂载，闲聊 0 误触）",
        useLabelAsPlaceholder = true,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (block.trigger.sceneKeywords.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "场景优先级",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            listOf(30 to "低", 50 to "标准", 80 to "高", 100 to "最高").forEach { (prio, label) ->
                NexoChoiceChip(
                    text = label,
                    selected = block.trigger.scenePriority == prio,
                    onClick = { onChange(block.copy(trigger = block.trigger.copy(scenePriority = prio))) },
                )
            }
        }
    }
}

private fun parseCommaPatterns(raw: String): List<String> = raw
    .split(',', '，', '\n')
    .map(String::trim)
    .filter(String::isNotEmpty)
    .distinct()

private fun parseCommaKeywords(raw: String): List<String> = raw
    .split(',', '，')
    .map(String::trim)
    .filter(String::isNotEmpty)

@Composable
internal fun PromptRegexRuleCard(
    index: Int,
    rule: PromptRegexRule,
    onChange: (PromptRegexRule) -> Unit,
    onDelete: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val regexValid = rule.findRegex.isBlank() || PromptTransformEngine.isValidRegex(rule.findRegex)
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PromptPill(
                    text = "正则 #${index + 1}",
                    tone = if (rule.enabled) PromptPillTone.Accent else PromptPillTone.Neutral,
                )
                Spacer(Modifier.weight(1f))
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = { onChange(rule.copy(enabled = it)) },
                )
                Spacer(Modifier.width(4.dp))
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "删除正则",
                        tint = MiuixTheme.colorScheme.error,
                    )
                }
            }
            TextField(
                value = rule.name,
                onValueChange = { onChange(rule.copy(name = it.take(120))) },
                label = "规则名称",
                useLabelAsPlaceholder = true,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            TextField(
                value = rule.findRegex,
                onValueChange = { onChange(rule.copy(findRegex = it.take(2_000))) },
                label = "匹配正则（支持 /pattern/gi 或普通正则）",
                useLabelAsPlaceholder = true,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!regexValid) {
                Text(
                    text = "正则表达式语法无效，请检查转义或括号",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            TextField(
                value = rule.replaceString,
                onValueChange = { onChange(rule.copy(replaceString = it.take(8_000))) },
                label = "替换为（留空表示删除匹配内容，支持 \$1 捕获组）",
                useLabelAsPlaceholder = true,
                minLines = 1,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "生效环节",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PromptRegexPlacement.entries.forEach { placement ->
                    val selected = placement in rule.placements
                    NexoChoiceChip(
                        text = placement.label,
                        selected = selected,
                        onClick = {
                            val next = if (selected && rule.placements.size > 1) {
                                rule.placements - placement
                            } else {
                                rule.placements + placement
                            }
                            onChange(rule.copy(placements = next))
                        },
                    )
                }
            }
        }
    }
}

internal fun newEmptyRegexRule(): PromptRegexRule = PromptRegexRule(
    id = UUID.randomUUID().toString(),
    name = "",
    findRegex = "",
    replaceString = "",
    placements = setOf(PromptRegexPlacement.AI_OUTPUT),
    enabled = true,
)
