package io.github.mangi.nexo.ui.screens.prompt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.prompt.PromptBlockPosition
import io.github.mangi.nexo.agent.prompt.PromptInjectionResolver
import io.github.mangi.nexo.agent.prompt.PromptMacroContext
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptStage
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptWirePreviewBuilder
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.runtimeProviderType
import io.github.mangi.nexo.data.repository.CharacterRepository
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelSearchBar
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle

/** Uses the production resolver locally; no model request and no credential access. */
@Composable
internal fun PromptAssemblyPreviewScreen(store: PromptInjectionUiStore, onBack: () -> Unit) {
    val context = LocalContext.current
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val usableGroups = remember(store.providers) {
        UnifiedModelPickerCatalog.filterUsableGroups(store.providers)
    }
    val providerById = remember(store.providers) { store.providers.associateBy { it.id } }
    val allUsableItems = remember(usableGroups) { usableGroups.flatMap { it.models } }

    var selectedProviderId by rememberSaveable { mutableStateOf("") }
    var selectedModelRecordId by rememberSaveable { mutableStateOf("") }
    val selectedItem = remember(allUsableItems, selectedProviderId, selectedModelRecordId) {
        allUsableItems.firstOrNull {
            it.providerId == selectedProviderId && it.id == selectedModelRecordId
        } ?: allUsableItems.firstOrNull()
    }
    val selectedPair = remember(selectedItem, providerById) {
        selectedItem?.let { item ->
            val provider = providerById[item.providerId] ?: return@let null
            val model = provider.models.firstOrNull { it.id == item.id } ?: return@let null
            provider to model
        }
    }
    val model = selectedPair?.let { (provider, selectedModel) ->
        ModelConfig(
            providerId = provider.id,
            providerName = provider.name,
            providerType = provider.runtimeProviderType,
            providerSourceType = provider.sourceType,
            model = selectedModel.modelId,
            modelDisplayName = selectedModel.displayName,
            contextWindow = selectedModel.effectiveContextWindow,
            systemPrompt = provider.systemPrompt.orEmpty(),
            openAiEndpointMode = (provider as? OpenAiCompatibleProviderSetting)?.endpointMode
                ?: OpenAiEndpointMode.CHAT_COMPLETIONS,
            geminiEndpointMode = (provider as? GeminiProviderSetting)?.geminiEndpointMode.orEmpty(),
            supportsTools = selectedModel.supportsTools,
            reasoningEffort = io.github.mangi.nexo.data.model.ReasoningEffort.DEFAULT,
            reasoningCapabilities = selectedModel.reasoningCapabilitiesOverride ?: selectedModel.reasoningCapabilities,
            baseUrl = "",
            apiKey = "",
        )
    }

    var previewTab by rememberSaveable { mutableIntStateOf(0) }
    var typeName by rememberSaveable { mutableStateOf(PromptScopeType.GLOBAL.wireValue) }
    val type = PromptScopeType.fromWire(typeName) ?: PromptScopeType.GLOBAL
    var targetJson by rememberSaveable { mutableStateOf(PromptTarget.GLOBAL.toJson().toString()) }
    val target = runCatching { PromptTarget.fromJson(JSONObject(targetJson)) }.getOrNull() ?: PromptTarget.GLOBAL
    var stageName by rememberSaveable { mutableStateOf(PromptStage.NORMAL.wireValue) }
    val stage = PromptStage.fromWire(stageName)
    var showModelPicker by remember { mutableStateOf(false) }
    var showTargetSheet by remember { mutableStateOf(false) }
    var targetQuery by remember { mutableStateOf("") }
    var runScope by remember { mutableStateOf(PromptRunScope()) }
    var macros by remember { mutableStateOf(PromptMacroContext()) }
    var loading by remember { mutableStateOf(false) }

    val stages = remember {
        PromptStage.entries.filter { it != PromptStage.AUTO && it != PromptStage.UNSUPPORTED }
    }
    val scopeTypes = remember {
        PromptScopeType.entries.filter { it != PromptScopeType.MODEL && it != PromptScopeType.PROJECT }
    }

    LaunchedEffect(targetJson, selectedProviderId, selectedModelRecordId) {
        loading = true
        var scope = when (target.type) {
            PromptScopeType.GLOBAL, PromptScopeType.PROVIDER, PromptScopeType.MODEL -> PromptRunScope()
            PromptScopeType.PROJECT -> PromptRunScope(projectId = target.primaryId)
            PromptScopeType.CONVERSATION -> PromptRunScope(conversationId = target.primaryId)
            PromptScopeType.SUBAGENT -> PromptRunScope(subagentName = target.primaryId)
            PromptScopeType.MEETING -> PromptRunScope(meetingRoomId = target.primaryId)
            PromptScopeType.MEETING_PARTICIPANT -> PromptRunScope(
                meetingRoomId = target.primaryId,
                meetingParticipant = target.secondaryId,
            )
            PromptScopeType.CHARACTER -> PromptRunScope(characterId = target.primaryId)
            PromptScopeType.AUTOMATION -> PromptRunScope(automationId = target.primaryId)
        }
        macros = PromptMacroContext()
        if (scope.conversationId.isNotBlank()) {
            runCatching { RoleplayRunContext.resolve(context, scope.conversationId, model?.knownContextWindow, false) }
                .getOrNull()?.let { role ->
                    scope = scope.copy(characterId = role.characterId)
                    macros = PromptMacroContext(role.card, role.userName, role.userDescription)
                }
        } else if (scope.characterId.isNotBlank()) {
            CharacterRepository.initialize(context)
            runCatching { CharacterRepository.get(scope.characterId) }.getOrNull()?.let {
                macros = PromptMacroContext(it.card)
            }
        }
        runScope = scope
        loading = false
    }

    val effectiveModel = when {
        target.type == PromptScopeType.PROVIDER -> (model ?: ModelConfig(
            providerId = target.primaryId,
            providerName = store.targetTitle(target),
            model = "",
            systemPrompt = "",
            baseUrl = "",
            apiKey = "",
        )).copy(providerId = target.primaryId, providerName = store.targetTitle(target))
        else -> model
    }
    val resolved = effectiveModel?.let {
        PromptInjectionResolver.resolve(store.config, it, runScope.copy(stage = stage), macros)
    }
    val wirePreview = remember(effectiveModel, resolved, previewTab) {
        if (previewTab == 1 && effectiveModel != null && resolved != null) {
            runCatching { PromptWirePreviewBuilder.build(effectiveModel, resolved) }.getOrElse {
                io.github.mangi.nexo.agent.prompt.PromptWirePreview("暂无法试排", listOf(it.message ?: "请检查模板与模型设置"), "{}", 0)
            }
        } else null
    }
    val currentTargetLabel = promptTargetLabel(store, target, "全局")

    EntryBackHandler { onBack() }
    MiuixScaffoldPage(
        title = "指令注入组装预览",
        onBack = onBack,
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf("装配片段", "示例试排", "真实发包"),
                selectedTab = previewTab,
                onTabSelected = { previewTab = it },
            )
        },
    ) {
        item(key = "preview_note") {
            PromptSectionNote(if (previewTab == 2) "最近一次请求的脱敏清单，预览不会调用模型。" else "使用示例对话试排，不包含真实对话、记忆与工具。")
        }
        if (previewTab == 2) {
            item(key = "actual_wire") { PromptRecentWire(null, pageHorizontal) }
            return@MiuixScaffoldPage
        }
        item(key = "preview_config_card") {
            SmallTitle("预览参数")
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                insideMargin = PaddingValues(0.dp),
            ) {
                NexoSettingsArrowPreference(
                    title = "目标模型",
                    summary = selectedItem?.let { item ->
                        listOfNotNull(item.providerName, item.upstreamProviderName).joinToString(" · ")
                    } ?: "请先在模型提供商中启用可用模型",
                    trailingValue = selectedItem?.displayName ?: "未选择",
                    onClick = { showModelPicker = true },
                )
                NexoSettingsDropdownPreference(
                    title = "运行阶段",
                    items = stages.map { it.title },
                    selectedIndex = stages.indexOf(stage).coerceAtLeast(0),
                    onSelectedIndexChange = { idx ->
                        stages.getOrNull(idx)?.let { stageName = it.wireValue }
                    },
                )
                val scopeLabels = scopeTypes.map { it.titleText() }
                NexoSettingsDropdownPreference(
                    title = "范围类型",
                    items = scopeLabels,
                    selectedIndex = scopeTypes.indexOf(type).coerceAtLeast(0),
                    onSelectedIndexChange = { idx ->
                        val chosen = scopeTypes.getOrNull(idx) ?: return@NexoSettingsDropdownPreference
                        typeName = chosen.wireValue
                        targetQuery = ""
                        if (chosen == PromptScopeType.GLOBAL) {
                            targetJson = PromptTarget.GLOBAL.toJson().toString()
                        } else {
                            store.targets(chosen).firstOrNull()?.let { first ->
                                targetJson = first.target.toJson().toString()
                            }
                        }
                    },
                )
                if (type != PromptScopeType.GLOBAL) {
                    NexoSettingsArrowPreference(
                        title = "范围对象",
                        summary = currentTargetLabel,
                        onClick = {
                            targetQuery = ""
                            showTargetSheet = true
                        },
                    )
                }
            }
        }

        if (!loading && resolved == null) {
            item(key = "preview_no_model") {
                PromptEmptyState(
                    title = "尚未选择可用模型",
                    summary = "请先在模型提供商中启用至少一个服务商和模型，即可预览实际装配结果。",
                    icon = Icons.Rounded.Visibility,
                )
            }
        }

        if (!loading && resolved != null && previewTab == 0) {
            item(key = "preview_result") {
                PromptSectionNote("实际选入 ${resolved.templateIds.size} 个方案/模组 · ${resolved.characterCount} 字符 · 底座：${resolved.basePromptPolicy.label} · 正则：${resolved.regexRules.size} 条。")
            }
            if (resolved.fragments.isEmpty()) {
                item(key = "preview_empty_fragments") {
                    PromptEmptyState(
                        title = "当前条件无生效片段",
                        summary = "所选模型、阶段与范围下没有启用的绑定模板或自动匹配模组。",
                        icon = Icons.Rounded.Visibility,
                    )
                }
            }
            resolved.fragments.forEachIndexed { index, fragment ->
                item(key = "preview_fragment_$index") {
                    val posLabel = if (fragment.position == PromptBlockPosition.HISTORY_DEPTH) {
                        "${fragment.position.label} (@${fragment.depth})"
                    } else {
                        fragment.position.label
                    }
                    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text(
                                text = "${fragment.templateName} / ${fragment.title.ifBlank { "未命名块" }}",
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.SemiBold,
                            )
                            PromptMetaRow(
                                items = listOf(
                                    posLabel,
                                    fragment.inheritance.title,
                                    "${fragment.source} · ${fragment.scope}",
                                ),
                            )
                            if (fragment.status.isNotBlank()) {
                                Text(
                                    text = fragment.status,
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            if (fragment.content.isNotBlank()) {
                                Text(fragment.content, style = MiuixTheme.textStyles.body2)
                            }
                        }
                    }
                }
            }
        }

        if (!loading && wirePreview != null && previewTab == 1) {
            item(key = "preview_wire_summary") {
                Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 5.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "真实投影协议：${wirePreview.protocolLabel}（${wirePreview.messageCount} 条消息）",
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.SemiBold,
                        )
                        wirePreview.diagnostics.forEach { diag ->
                            Text(
                                text = "• $diag",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
            item(key = "preview_wire_json") {
                Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 5.dp)) {
                    Text(
                        text = wirePreview.payloadJson.take(40_000),
                        style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
        }
    }

    PromptSingleModelPickerSheet(
        show = showModelPicker,
        title = "选择预览模型",
        providers = store.providers,
        selectedProviderId = selectedItem?.providerId,
        selectedModelId = selectedItem?.id,
        onDismiss = { showModelPicker = false },
        onSelect = { item ->
            selectedProviderId = item.providerId
            selectedModelRecordId = item.id
        },
    )

    if (showTargetSheet && type != PromptScopeType.GLOBAL) {
        val candidates = store.targets(type).filter { option ->
            targetQuery.isBlank() ||
                option.title.contains(targetQuery, ignoreCase = true) ||
                option.detail.contains(targetQuery, ignoreCase = true)
        }
        NexoWindowBottomSheet(
            show = true,
            title = "选择${type.titleText()}",
            onDismissRequest = { showTargetSheet = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 500.dp)
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                UnifiedModelSearchBar(
                    query = targetQuery,
                    onQueryChange = { targetQuery = it.take(120) },
                    placeholder = "搜索${type.titleText()}",
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (candidates.isEmpty()) {
                        PromptEmptyState(
                            title = "未找到匹配对象",
                            summary = "请换一个关键词或检查对应模块是否已有内容。",
                            icon = type.icon(),
                        )
                    } else {
                        Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
                            candidates.forEachIndexed { idx, option ->
                                if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                                DetailListRow(
                                    title = option.title.ifBlank { option.target.primaryId },
                                    subtitle = option.detail.takeIf(String::isNotBlank),
                                    icon = type.icon(),
                                    tone = type.iconTone(),
                                    value = if (target.key == option.target.key) "当前" else null,
                                    onClick = {
                                        targetJson = option.target.toJson().toString()
                                        showTargetSheet = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
