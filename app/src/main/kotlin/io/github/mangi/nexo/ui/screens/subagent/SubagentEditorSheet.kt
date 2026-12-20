package io.github.mangi.nexo.ui.screens.subagent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.subagent.SubagentDraftGenerator
import io.github.mangi.nexo.agent.subagent.SubagentPermissionCatalog
import io.github.mangi.nexo.agent.subagent.SubagentPermissionCategory
import io.github.mangi.nexo.agent.subagent.SubagentRoleAuthoring
import io.github.mangi.nexo.agent.subagent.SubagentRoleSections
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.SubagentSettings
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.NexoUniformDialogButton
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoOverlayBottomSheet as OverlayBottomSheet
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

internal data class CustomSubagentDraft(
    val originalName: String? = null,
    val name: String = "",
    val toolsText: String = "",
    val role: SubagentRoleSections = SubagentRoleSections(),
    val providerId: String? = null,
    val modelId: String? = null,
    val contextWindow: Int? = null,
    val reasoningEffort: String? = null,
    val iconKey: String? = null,
    val iconTone: NexoIconTone? = null,
)

@Composable
internal fun SubagentEditorScreen(
    draft: CustomSubagentDraft,
    error: String?,
    providers: List<ProviderSetting>,
    pickerState: AgentModelPickerUiState,
    subagentSettings: SubagentSettings,
    primaryModelId: String?,
    primaryModelName: String?,
    onDraftChange: (CustomSubagentDraft) -> Unit,
    onError: (String?) -> Unit,
    onBack: () -> Unit,
    onSave: (CustomSubagentDraft) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val baseline = remember(draft.originalName) { draft }
    var tab by rememberSaveable(draft.originalName) { mutableIntStateOf(0) }
    val basicListState = rememberLazyListState()
    val toolsListState = rememberLazyListState()
    val runtimeListState = rememberLazyListState()
    var reference by remember(draft.originalName) { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var promptPreviewExpanded by remember(draft.originalName) { mutableStateOf(false) }
    var expandedPermissionCategory by remember(draft.originalName) { mutableStateOf<String?>(null) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var showCustomContextDialog by remember { mutableStateOf(false) }
    var customContextInput by remember { mutableStateOf("") }

    val tools = remember(draft.toolsText) {
        draft.toolsText.split(",").map(String::trim).filter(String::isNotEmpty).toSet()
    }
    val permissionCategories = remember { SubagentPermissionCatalog.categories.toList() }
    val readOnlyTools = remember {
        SubagentPermissionCatalog.categories
            .filter { it.risk == SubagentPermissionCategory.Risk.READ }
            .flatMapTo(linkedSetOf()) { it.tools }
    }
    val selectedCategories = remember(tools) { SubagentPermissionCatalog.selectedCategoryIds(tools) }
    val partialCategories = remember(tools) { SubagentPermissionCatalog.partialCategoryIds(tools) }

    val explicitTarget = remember(providers, draft.providerId, draft.modelId) {
        draft.modelId?.takeIf(String::isNotBlank)?.let { id ->
            providers.enabledModel(id)?.takeIf { target ->
                draft.providerId.isNullOrBlank() || target.provider.id == draft.providerId
            }
        }
    }
    val effectiveTarget = remember(providers, explicitTarget, subagentSettings.modelId, primaryModelId) {
        explicitTarget
            ?: subagentSettings.modelId?.takeIf(String::isNotBlank)?.let(providers::enabledModel)
            ?: primaryModelId?.let(providers::enabledModel)
    }
    val draftCapabilities = remember(effectiveTarget) {
        effectiveTarget?.let { (provider, model) ->
            RuntimeConfigRepository.reasoningCapabilities(provider, model)
        }
    }
    val draftEffortOptions = remember(draftCapabilities) {
        listOf<ReasoningEffort?>(null) + draftCapabilities?.selectableEfforts.orEmpty()
    }
    val globalEffortLabel = subagentSettings.resolvedReasoningEffort?.displayName
    val draftEffortLabels = remember(draftEffortOptions, globalEffortLabel) {
        draftEffortOptions.map { effort ->
            when (effort) {
                null -> globalEffortLabel?.let { "跟随全局（$it）" } ?: "跟随全局"
                ReasoningEffort.DEFAULT -> "Auto"
                else -> effort.displayName
            }
        }
    }
    val selectedEffortIndex = remember(draftEffortOptions, draft.reasoningEffort) {
        draftEffortOptions.indexOfFirst { it?.wireValue == draft.reasoningEffort }.takeIf { it >= 0 } ?: 0
    }
    val draftModelSummary = when {
        explicitTarget != null -> "${explicitTarget.provider.name} / ${explicitTarget.model.displayName}"
        !draft.modelId.isNullOrBlank() -> "绑定模型已失效，将回退到全局或主模型"
        else -> "跟随全局 / 主模型"
    }

    val contextOptions = remember(draft.contextWindow) {
        val current = draft.contextWindow
        if (current != null && current !in SUBAGENT_CONTEXT_BUDGET_OPTIONS) {
            listOf<Int?>(null) + (SUBAGENT_CONTEXT_BUDGET_OPTIONS.filterNotNull() + current).distinct().sorted()
        } else {
            SUBAGENT_CONTEXT_BUDGET_OPTIONS
        }
    }
    val contextLabels = remember(contextOptions) {
        contextOptions.map { value ->
            value?.let { "${formatSubagentTokenBudget(it)} tokens" } ?: "跟随模型窗口"
        }
    }
    val selectedContextIndex = remember(contextOptions, draft.contextWindow) {
        contextOptions.indexOf(draft.contextWindow).takeIf { it >= 0 } ?: 0
    }

    val composedRole = remember(draft.role) { SubagentRoleAuthoring.compose(draft.role) }
    val canSave = draft.name.isNotBlank() &&
        draft.role.description.isNotBlank() &&
        composedRole.isNotBlank() &&
        !generating
    val isDirty = draft != baseline
    val requestBack: () -> Unit = {
        when {
            generating -> Unit
            isDirty -> showDiscardDialog = true
            else -> onBack()
        }
    }

    EntryBackHandler {
        when {
            showDiscardDialog -> showDiscardDialog = false
            showModelPicker -> showModelPicker = false
            else -> requestBack()
        }
    }

    MiuixScaffoldPage(
        title = if (draft.originalName != null) "编辑子 Agent" else "新建子 Agent",
        compactTitle = true,
        listState = when (tab) {
            0 -> basicListState
            1 -> toolsListState
            else -> runtimeListState
        },
        onBack = requestBack,
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf("基础设定", "工具与权限", "模型与运行"),
                selectedTab = tab,
                onTabSelected = { tab = it },
            )
        },
        actions = {
            TextButton(
                text = if (generating) "生成中" else "保存",
                enabled = canSave,
                colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = { onSave(draft) },
            )
        },
        overlay = {
            OverlayBottomSheet(
                show = showModelPicker,
                title = "独立运行模型",
                onDismissRequest = { showModelPicker = false },
                insideMargin = DpSize(0.dp, 0.dp),
            ) {
                SubagentModelPickerContent(
                    pickerState = pickerState,
                    selectedProviderId = draft.providerId,
                    selectedSecondaryModelId = draft.modelId,
                    primaryModelName = primaryModelName,
                    candidateRoutingEnabled = subagentSettings.candidateRoutingEnabled,
                    inheritTitle = "跟随全局 / 主模型",
                    onSelectModel = { providerId, modelId ->
                        showModelPicker = false
                        val nextTarget = modelId?.let { id ->
                            providers.enabledModel(id)?.takeIf { target ->
                                providerId.isNullOrBlank() || target.provider.id == providerId
                            }
                        } ?: subagentSettings.modelId?.let(providers::enabledModel)
                            ?: primaryModelId?.let(providers::enabledModel)
                        val supportedEfforts = nextTarget?.let { (provider, model) ->
                            RuntimeConfigRepository.reasoningCapabilities(provider, model)?.selectableEfforts
                        }.orEmpty()
                        val keptEffort = draft.reasoningEffort?.takeIf { wire ->
                            supportedEfforts.any { it.wireValue == wire }
                        }
                        onDraftChange(
                            draft.copy(
                                providerId = providerId,
                                modelId = modelId,
                                reasoningEffort = keptEffort,
                            ),
                        )
                    },
                )
            }

            WindowDialog(
                show = showDiscardDialog,
                title = "放弃未保存的更改？",
                summary = "返回后将丢失当前对子 Agent 的编辑内容。",
                onDismissRequest = { showDiscardDialog = false },
            ) {
                MiuixDialogActions(
                    confirmText = "放弃修改",
                    destructive = true,
                    onCancel = { showDiscardDialog = false },
                    onConfirm = {
                        showDiscardDialog = false
                        onBack()
                    },
                )
            }

            WindowDialog(
                show = showCustomContextDialog,
                title = "自定义上下文预算",
                summary = "输入上下文 token 上限（范围 16000–2000000，留空表示跟随模型窗口）",
                onDismissRequest = { showCustomContextDialog = false },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextField(
                        value = customContextInput,
                        onValueChange = { customContextInput = it.filter(Char::isDigit).take(7) },
                        label = "上下文 tokens",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val parsed = customContextInput.toIntOrNull()
                    val valid = customContextInput.isEmpty() || (parsed != null && parsed in 16_000..2_000_000)
                    MiuixDialogActions(
                        confirmText = "确定",
                        cancelText = "取消",
                        confirmEnabled = valid,
                        onCancel = { showCustomContextDialog = false },
                        onConfirm = {
                            onDraftChange(draft.copy(contextWindow = if (customContextInput.isEmpty()) null else parsed))
                            showCustomContextDialog = false
                        },
                    )
                }
            }
        },
    ) {
        if (!error.isNullOrBlank()) {
            item(key = "editor_error") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = error,
                        style = MiuixTheme.textStyles.footnote1,
                        color = StatusError,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }

        when (tab) {
            0 -> {
                item(key = "identity_card") {
                    SmallTitle("角色身份")
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = NexoUiMetrics.groupGap),
                    ) {
                        SubagentIconPickerSection(
                            draft = draft,
                            onDraftChange = onDraftChange,
                        )
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TextField(
                                value = draft.name,
                                onValueChange = { value ->
                                    onError(null)
                                    onDraftChange(
                                        draft.copy(
                                            name = value.lowercase().filter {
                                                it in 'a'..'z' || it in '0'..'9' || it == '-'
                                            }.take(48),
                                        ),
                                    )
                                },
                                label = "唯一名称",
                                supportingText = "2~48 位小写字母、数字与连字符，例如 bill-analyzer",
                                useLabelAsPlaceholder = true,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            SubagentRoleField("一句话简介", draft.role.description, minLines = 2, maxLines = 4) {
                                onDraftChange(draft.copy(role = draft.role.copy(description = it)))
                            }
                            SubagentRoleField("何时应该派发", draft.role.whenToUse, minLines = 2, maxLines = 4) {
                                onDraftChange(draft.copy(role = draft.role.copy(whenToUse = it)))
                            }
                        }
                    }
                }

                item(key = "ai_draft_card") {
                    SmallTitle("AI 辅助起草")
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = NexoUiMetrics.groupGap),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            NexoIconTile(
                                icon = NexoIcons.Psychology,
                                tone = NexoIconTone.AUTOMATION,
                                size = 36.dp,
                                glyphSize = 19.dp,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "从任务描述起草角色",
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "自动生成职责、工作流程与边界约束",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TextField(
                                value = reference,
                                onValueChange = { reference = it.take(12_000) },
                                label = "任务描述",
                                supportingText = "可粘贴任务需求、参考段落或操作记录",
                                useLabelAsPlaceholder = true,
                                minLines = 3,
                                maxLines = 6,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            NexoUniformDialogButton(
                                action = NexoDialogActionSpec(
                                    text = if (generating) "正在生成草稿…" else "生成角色草稿",
                                    enabled = !generating && (
                                        reference.isNotBlank() ||
                                            draft.name.isNotBlank() ||
                                            draft.role.description.isNotBlank() ||
                                            draft.role.responsibilities.isNotBlank()
                                        ),
                                    primary = true,
                                    onClick = {
                                        scope.launch {
                                            generating = true
                                            onError(null)
                                            val seed = reference.takeIf(String::isNotBlank)
                                                ?: listOf(
                                                    draft.name,
                                                    draft.role.description,
                                                    draft.role.whenToUse,
                                                    draft.role.responsibilities,
                                                    draft.role.workflow,
                                                ).filter(String::isNotBlank).joinToString("\n")
                                            runCatching { SubagentDraftGenerator.generate(seed) }
                                                .onSuccess { generated ->
                                                    onDraftChange(
                                                        draft.copy(
                                                            role = generated.copy(
                                                                description = generated.description.takeIf(String::isNotBlank)
                                                                    ?: draft.role.description,
                                                                whenToUse = generated.whenToUse.takeIf(String::isNotBlank)
                                                                    ?: draft.role.whenToUse,
                                                            ),
                                                        ),
                                                    )
                                                }
                                                .onFailure { onError(it.message ?: "生成失败，请检查主模型配置") }
                                            generating = false
                                        }
                                    },
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                item(key = "role_instructions_card") {
                    SmallTitle("角色指令")
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = NexoUiMetrics.groupGap),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "长期行为约束；一次性任务请勿写在这里",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            SubagentRoleField("职责范围", draft.role.responsibilities, minLines = 3, maxLines = 6) {
                                onDraftChange(draft.copy(role = draft.role.copy(responsibilities = it)))
                            }
                            SubagentRoleField("工作流程", draft.role.workflow, minLines = 3, maxLines = 6) {
                                onDraftChange(draft.copy(role = draft.role.copy(workflow = it)))
                            }
                            SubagentRoleField("输出要求", draft.role.outputContract, minLines = 2, maxLines = 5) {
                                onDraftChange(draft.copy(role = draft.role.copy(outputContract = it)))
                            }
                            SubagentRoleField("失败与边界", draft.role.failurePolicy, minLines = 2, maxLines = 5) {
                                onDraftChange(draft.copy(role = draft.role.copy(failurePolicy = it)))
                            }
                            SubagentRoleField("补充角色指令（可选）", draft.role.additionalInstructions, minLines = 2, maxLines = 5) {
                                onDraftChange(draft.copy(role = draft.role.copy(additionalInstructions = it)))
                            }
                        }
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { promptPreviewExpanded = !promptPreviewExpanded }
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "预览最终提示词",
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (promptPreviewExpanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                                contentDescription = null,
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        AnimatedVisibility(visible = promptPreviewExpanded) {
                            Column(
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = composedRole.ifBlank { "填写角色设定后，这里会显示实际发送给模型的提示词。" },
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "系统还会附加通用边界：仅向主 Agent 交付结果、不直接询问终端用户、禁止递归派发或自修改。",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
            }

            1 -> {
                subagentPermissionEditorItems(
                    categories = permissionCategories,
                    readOnlyTools = readOnlyTools,
                    selectedTools = tools,
                    selectedCategories = selectedCategories,
                    partialCategories = partialCategories,
                    expandedCategory = expandedPermissionCategory,
                    onExpandedCategoryChange = { expandedPermissionCategory = it },
                    onSelectedToolsChange = { selected ->
                        onDraftChange(draft.copy(toolsText = selected.sorted().joinToString(", ")))
                    },
                )
            }

            else -> {
                item(key = "runtime_card") {
                    SmallTitle("独立运行配置")
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = NexoUiMetrics.groupGap),
                    ) {
                        ArrowPreference(
                            title = "运行模型",
                            summary = draftModelSummary,
                            enabled = pickerState.providerGroups.isNotEmpty(),
                            onClick = { showModelPicker = true },
                        )
                        OverlayDropdownPreference(
                            title = "上下文预算",
                            items = contextLabels,
                            selectedIndex = selectedContextIndex,
                            onSelectedIndexChange = { index ->
                                onDraftChange(draft.copy(contextWindow = contextOptions.getOrNull(index)))
                            },
                        )
                        ArrowPreference(
                            title = "自定义上下文预算",
                            summary = draft.contextWindow?.let { "${formatSubagentTokenBudget(it)} tokens（点击精确输入）" }
                                ?: "当前跟随模型窗口（支持 16K–2M 自定义输入）",
                            onClick = {
                                customContextInput = draft.contextWindow?.toString().orEmpty()
                                showCustomContextDialog = true
                            },
                        )
                        if (draftEffortOptions.size > 1) {
                            OverlayDropdownPreference(
                                title = "思考强度",
                                items = draftEffortLabels,
                                selectedIndex = selectedEffortIndex,
                                onSelectedIndexChange = { index ->
                                    onDraftChange(
                                        draft.copy(reasoningEffort = draftEffortOptions.getOrNull(index)?.wireValue),
                                    )
                                },
                            )
                        }
                    }
                    Text(
                        text = "未指定独立模型、上下文预算或思考强度时，将自动跟随全局子 Agent 设置与当前主模型。",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SubagentRoleField(
    label: String,
    value: String,
    minLines: Int,
    maxLines: Int,
    onValueChange: (String) -> Unit,
) {
    TextField(
        value = value,
        onValueChange = { onValueChange(it.take(8_000)) },
        label = label,
        useLabelAsPlaceholder = true,
        minLines = minLines,
        maxLines = maxLines,
        modifier = Modifier.fillMaxWidth(),
    )
}
