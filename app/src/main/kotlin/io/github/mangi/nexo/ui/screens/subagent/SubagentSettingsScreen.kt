package io.github.mangi.nexo.ui.screens.subagent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.subagent.SubagentPermissionCatalog
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog
import io.github.mangi.nexo.agent.subagent.SubagentRoleAuthoring
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.SubagentProfileBinding
import io.github.mangi.nexo.data.model.SubagentSettings
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoInteractiveRow
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.NexoUniformDialogButton
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.rememberNexoInteractionSource
import io.github.mangi.nexo.ui.model.AgentModelPickerProjector
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoOverlayBottomSheet as OverlayBottomSheet
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

private fun SubagentProfileBinding?.orEmpty(): SubagentProfileBinding =
    this ?: SubagentProfileBinding()

private fun subagentDisplayName(name: String): String =
    SubagentProfile.BUILTIN_PROFILES.firstOrNull { it.name == name }?.displayName ?: name

@Composable
internal fun SubagentSettingsScreen(
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val agentPrefs = remember { Prefs.localAgentPreferences() }
    val defaultEnabled = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_SUBAGENT_ENABLED)
    var subagentEnabled by remember(agentPrefs) {
        mutableStateOf(agentPrefs?.getBoolean(Prefs.Keys.AGENT_SUBAGENT_ENABLED, defaultEnabled) ?: defaultEnabled)
    }

    val providers by remember { ProviderRepository.providersFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val primaryProviderId by remember { RuntimeConfigRepository.selectedProviderIdFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val primaryModelId by remember { RuntimeConfigRepository.selectedModelIdFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val subagentSettings by remember { RuntimeConfigRepository.subagentSettingsFlow() }.collectAsStateWithLifecycle(initialValue = SubagentSettings())

    var customProfiles by remember { mutableStateOf<List<SubagentProfile>>(emptyList()) }
    var iconVersion by remember { mutableIntStateOf(0) }
    val profilesByName = remember(customProfiles) {
        val profiles = SubagentProfile.BUILTIN_PROFILES.associateByTo(linkedMapOf()) { it.name }
        customProfiles.forEach { profile ->
            if (profiles[profile.name]?.builtin != true || profile.override || profile.name !in SubagentProfile.LEGACY_BUILTIN_NAMES) {
                profiles[profile.name] = profile
            }
        }
        profiles
    }
    fun reloadCustomProfiles() {
        scope.launch {
            customProfiles = withContext(Dispatchers.IO) {
                SubagentProfileCatalog.listCustom()
            }
        }
    }
    LaunchedEffect(Unit) {
        RuntimeConfigRepository.ensureDefaults(NexoApp.serviceInstance)
        reloadCustomProfiles()
    }

    val health by ProviderConnectionHealthStore.modelRecords.collectAsStateWithLifecycle()
    LaunchedEffect(context) { withContext(Dispatchers.IO) { ProviderConnectionHealthStore.observe(context) } }
    val pickerState = remember(providers, primaryProviderId, primaryModelId, health) {
        AgentModelPickerProjector.project(providers, primaryProviderId, primaryModelId, health)
    }
    val resolvedSecondary = remember(providers, subagentSettings.modelId) {
        subagentSettings.modelId?.takeIf { it.isNotBlank() }?.let { id ->
            providers.enabledModel(id)
        }
    }
    val primaryModelName = pickerState.selectedModel?.displayName
    val secondarySummary = when {
        resolvedSecondary != null -> "${resolvedSecondary.provider.name} / ${resolvedSecondary.model.displayName}"
        !primaryModelName.isNullOrBlank() -> "跟随主模型 ($primaryModelName)"
        else -> "跟随主模型"
    }

    val effectiveCapabilities = remember(providers, resolvedSecondary, primaryProviderId, primaryModelId) {
        val target = resolvedSecondary ?: providers.enabledModel(primaryModelId)
        target?.let { (provider, model) ->
            RuntimeConfigRepository.reasoningCapabilities(provider, model)
        }
    }
    val effortOptions = remember(effectiveCapabilities) {
        val efforts = effectiveCapabilities?.selectableEfforts.orEmpty()
        listOf<ReasoningEffort?>(null) + efforts
    }
    val effortLabels = remember(effortOptions) {
        effortOptions.map { effort ->
            when (effort) {
                null -> "跟随模型默认"
                ReasoningEffort.DEFAULT -> "Auto"
                else -> effort.displayName
            }
        }
    }
    val selectedEffortIndex = remember(effortOptions, subagentSettings.reasoningEffort) {
        val current = subagentSettings.resolvedReasoningEffort
        effortOptions.indexOf(current).takeIf { it >= 0 } ?: 0
    }

    var showModelSheet by remember { mutableStateOf(false) }
    var modelSheetProfileName by remember { mutableStateOf<String?>(null) }
    var toolPolicyProfileName by remember { mutableStateOf<String?>(null) }
    var inspectedProfile by remember { mutableStateOf<SubagentProfile?>(null) }
    var pendingDeleteProfile by remember { mutableStateOf<SubagentProfile?>(null) }
    var editorDraft by remember { mutableStateOf<CustomSubagentDraft?>(null) }
    var editorError by remember { mutableStateOf<String?>(null) }

    fun editProfile(profile: SubagentProfile) {
        val binding = subagentSettings.bindingFor(profile.name)
        val configuredTools = binding?.tools?.let { configured ->
            if ("*" in configured) SubagentPermissionCatalog.allTools else configured.toSet()
        }
        val toolsText = (configuredTools ?: SubagentPermissionCatalog.defaultTools(profile))
            .sorted()
            .joinToString(", ")
        val (savedIconKey, savedIconTone) = SubagentIconCatalog.loadSelection(context, profile.name)
        inspectedProfile = null
        editorError = null
        editorDraft = CustomSubagentDraft(
            originalName = profile.name,
            name = profile.name,
            toolsText = toolsText,
            role = SubagentRoleAuthoring.parseRoleInstruction(profile.roleInstruction).copy(
                description = profile.summary,
                whenToUse = profile.whenToUse,
            ),
            providerId = binding?.providerId,
            modelId = binding?.modelId,
            contextWindow = binding?.contextWindow,
            reasoningEffort = binding?.reasoningEffort,
            iconKey = savedIconKey,
            iconTone = savedIconTone,
        )
    }

    fun deleteProfile(profile: SubagentProfile) {
        inspectedProfile = null
        pendingDeleteProfile = null
        scope.launch {
            withContext(Dispatchers.IO) {
                SubagentProfileCatalog.deleteCustomProfile(profile.name)
            }
            SubagentIconCatalog.deleteSelection(context, profile.name)
            iconVersion += 1
            RuntimeConfigRepository.setSubagentSettings(
                SubagentProfileBindingPolicy.delete(subagentSettings, profile.name),
            )
            reloadCustomProfiles()
        }
    }

    val activeDraft = editorDraft
    if (activeDraft != null) {
        SubagentEditorScreen(
            draft = activeDraft,
            error = editorError,
            providers = providers,
            pickerState = pickerState,
            subagentSettings = subagentSettings,
            primaryModelId = primaryModelId,
            primaryModelName = primaryModelName,
            onDraftChange = { editorDraft = it },
            onError = { editorError = it },
            onBack = {
                editorDraft = null
                editorError = null
            },
            onSave = { savedDraft ->
                scope.launch {
                    val tools = savedDraft.toolsText
                        .split(",")
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val saved = SubagentProfileCatalog.saveCustomProfile(
                                name = savedDraft.name,
                                description = savedDraft.role.description,
                                whenToUse = savedDraft.role.whenToUse,
                                tools = tools,
                                prompt = SubagentRoleAuthoring.compose(savedDraft.role),
                            )
                            val oldName = savedDraft.originalName
                            if (oldName != null && oldName != saved.name) {
                                SubagentProfileCatalog.deleteCustomProfile(oldName)
                            }
                            saved to oldName
                        }
                    }
                    result.fold(
                        onSuccess = { (saved, oldName) ->
                            val normalizedTools = SubagentPermissionCatalog.normalizeSavedTools(
                                tools.toSet(),
                            )
                            val nextSettings = SubagentProfileBindingPolicy.edit(
                                settings = subagentSettings,
                                originalName = oldName,
                                savedName = saved.name,
                                edit = SubagentProfileBindingEdit(
                                    providerId = savedDraft.providerId,
                                    modelId = savedDraft.modelId,
                                    reasoningEffort = savedDraft.reasoningEffort,
                                    tools = normalizedTools,
                                    contextWindow = savedDraft.contextWindow,
                                ),
                            )
                            SubagentIconCatalog.saveSelection(
                                context = context,
                                savedName = saved.name,
                                originalName = oldName,
                                iconKey = savedDraft.iconKey,
                                iconTone = savedDraft.iconTone,
                            )
                            iconVersion += 1
                            RuntimeConfigRepository.setSubagentSettings(nextSettings)
                            editorDraft = null
                            editorError = null
                            reloadCustomProfiles()
                        },
                        onFailure = { error ->
                            editorError = error.message ?: "保存失败"
                        },
                    )
                }
            },
        )
        return
    }

    val selectedProfile = inspectedProfile
    var settingsTab by rememberSaveable { mutableIntStateOf(0) }
    var profileTab by rememberSaveable(selectedProfile?.name) { mutableIntStateOf(0) }
    val defaultsListState = rememberLazyListState()
    val builtinListState = rememberLazyListState()
    val customListState = rememberLazyListState()
    val profileRuntimeListState = rememberSaveable(selectedProfile?.name, saver = LazyListState.Saver) { LazyListState() }
    val profileRoleListState = rememberSaveable(selectedProfile?.name, saver = LazyListState.Saver) { LazyListState() }
    val profileToolsListState = rememberSaveable(selectedProfile?.name, saver = LazyListState.Saver) { LazyListState() }
    EntryBackHandler(
        enabled = pendingDeleteProfile != null ||
            toolPolicyProfileName != null ||
            showModelSheet ||
            selectedProfile != null,
    ) {
        when {
            pendingDeleteProfile != null -> pendingDeleteProfile = null
            toolPolicyProfileName != null -> toolPolicyProfileName = null
            showModelSheet -> showModelSheet = false
            selectedProfile != null -> inspectedProfile = null
        }
    }

    MiuixScaffoldPage(
        title = selectedProfile?.displayName ?: "子 Agent",
        compactTitle = selectedProfile != null,
        listState = if (selectedProfile == null) {
            when (settingsTab) { 0 -> defaultsListState; 1 -> builtinListState; else -> customListState }
        } else {
            when (profileTab) { 0 -> profileRuntimeListState; 1 -> profileRoleListState; else -> profileToolsListState }
        },
        aboveContent = {
            NexoSettingsTabs(
                tabs = if (selectedProfile == null) listOf(
                    stringResource(R.string.settings_tab_subagent_defaults),
                    stringResource(R.string.settings_tab_subagent_builtin),
                    stringResource(R.string.settings_tab_subagent_custom),
                ) else listOf(
                    stringResource(R.string.settings_tab_subagent_runtime),
                    stringResource(R.string.settings_tab_subagent_role),
                    stringResource(R.string.settings_tab_subagent_tools),
                ),
                selectedTab = if (selectedProfile == null) settingsTab else profileTab,
                onTabSelected = { if (selectedProfile == null) settingsTab = it else profileTab = it },
            )
        },
        onBack = {
            if (selectedProfile != null) inspectedProfile = null else onBack()
        },
        actions = {
            if (selectedProfile == null) {
                NexoGlassIconButton(
                    onClick = {
                        editorError = null
                        editorDraft = CustomSubagentDraft()
                    },
                    modifier = Modifier.padding(end = 6.dp),
                    size = 38.dp,
                ) {
                    NexoSculptedIcon(
                        icon = Icons.Rounded.Add,
                        contentDescription = "新建子 Agent",
                        tint = MiuixTheme.colorScheme.onSurface,
                        size = 20.dp,
                    )
                }
            } else if (!selectedProfile.builtin) {
                NexoGlassIconButton(
                    onClick = { editProfile(selectedProfile) },
                    modifier = Modifier.padding(end = 6.dp),
                    size = 38.dp,
                ) {
                    NexoSculptedIcon(
                        icon = Icons.Rounded.Edit,
                        contentDescription = "编辑子 Agent",
                        tint = MiuixTheme.colorScheme.onSurface,
                        size = 19.dp,
                    )
                }
            }
        },
        overlay = {
            OverlayBottomSheet(
                show = showModelSheet,
                title = modelSheetProfileName?.let { "${subagentDisplayName(it)} · 模型" }
                    ?: "子 Agent 默认模型",
                onDismissRequest = { showModelSheet = false },
                insideMargin = DpSize(0.dp, 0.dp),
            ) {
                val targetProfileName = modelSheetProfileName
                val targetBinding = targetProfileName?.let(subagentSettings::bindingFor)
                SubagentModelPickerContent(
                    pickerState = pickerState,
                    selectedProviderId = if (targetProfileName == null) {
                        resolvedSecondary?.provider?.id
                    } else {
                        targetBinding?.providerId
                    },
                    selectedSecondaryModelId = if (targetProfileName == null) {
                        subagentSettings.modelId
                    } else {
                        targetBinding?.modelId
                    },
                    primaryModelName = primaryModelName,
                    candidateRoutingEnabled = if (targetProfileName == null) {
                        subagentSettings.candidateRoutingEnabled
                    } else {
                        targetBinding?.candidateRoutingEnabled
                            ?: subagentSettings.candidateRoutingEnabled
                    },
                    onSelectModel = { providerId, modelId ->
                        showModelSheet = false
                        scope.launch {
                            val updated = if (targetProfileName == null) {
                                subagentSettings.copy(modelId = modelId)
                            } else {
                                SubagentProfileBindingPolicy.withBinding(
                                    subagentSettings,
                                    targetProfileName,
                                    targetBinding.orEmpty().copy(
                                        providerId = providerId,
                                        modelId = modelId,
                                    ),
                                )
                            }
                            RuntimeConfigRepository.setSubagentSettings(updated)
                        }
                    },
                )
            }

            val policyProfileName = toolPolicyProfileName
            val policyBinding = policyProfileName?.let(subagentSettings::bindingFor)
            val policyProfile = policyProfileName?.trim()?.lowercase()?.let(profilesByName::get)
            var selectedPermissionTools by remember(
                policyProfileName,
                policyBinding?.tools,
                policyProfile?.explicitTools,
            ) {
                val configured = policyBinding?.tools
                mutableStateOf(
                    when {
                        configured == null -> policyProfile?.let(SubagentPermissionCatalog::defaultTools).orEmpty()
                        "*" in configured -> SubagentPermissionCatalog.allTools
                        else -> configured.toSet()
                    },
                )
            }
            WindowDialog(
                show = policyProfileName != null,
                title = policyProfileName?.let { "${subagentDisplayName(it)}权限" } ?: "子 Agent 权限",
                onDismissRequest = { toolPolicyProfileName = null },
            ) {
                if (policyProfileName != null) {
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "选择此 Agent 可使用的工具范围",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        SubagentPermissionEditor(
                            modifier = Modifier.weight(1f, fill = false),
                            selectedTools = selectedPermissionTools,
                            onSelectedToolsChange = { selectedPermissionTools = it },
                            maxHeight = 420.dp,
                            fitAvailableHeight = true,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        MiuixDialogActions(
                            confirmText = "保存",
                            onCancel = { toolPolicyProfileName = null },
                            onConfirm = {
                                scope.launch {
                                    RuntimeConfigRepository.setSubagentSettings(
                                        SubagentProfileBindingPolicy.withBinding(
                                            subagentSettings,
                                            policyProfileName,
                                            policyBinding.orEmpty().copy(
                                                tools = SubagentPermissionCatalog.normalizeSavedTools(
                                                    selectedPermissionTools,
                                                ),
                                            ),
                                        ),
                                    )
                                    toolPolicyProfileName = null
                                }
                            },
                        )
                    }
                }
            }

            val deleteTarget = pendingDeleteProfile
            WindowDialog(
                show = deleteTarget != null,
                title = "删除子 Agent？",
                summary = deleteTarget?.let { "将删除自定义角色「${it.displayName}」及其独立运行绑定，此操作无法撤销。" },
                onDismissRequest = { pendingDeleteProfile = null },
            ) {
                if (deleteTarget != null) {
                    MiuixDialogActions(
                        confirmText = "删除",
                        destructive = true,
                        onCancel = { pendingDeleteProfile = null },
                        onConfirm = { deleteProfile(deleteTarget) },
                    )
                }
            }
        },
    ) {
        if (selectedProfile != null) {
            item(key = "profile_detail") {
                val profileBinding = subagentSettings.bindingFor(selectedProfile.name)
                val profileTarget = profileBinding?.modelId?.let { id ->
                    providers.enabledModel(id)?.takeIf { target ->
                        profileBinding.providerId.isNullOrBlank() ||
                            target.provider.id == profileBinding.providerId
                    }
                }
                val globalTarget = subagentSettings.modelId?.let(providers::enabledModel)
                val primaryTarget = primaryModelId?.let(providers::enabledModel)
                val effectiveTarget = profileTarget ?: globalTarget ?: primaryTarget
                val profileCapabilities = effectiveTarget?.let { target ->
                    RuntimeConfigRepository.reasoningCapabilities(target.provider, target.model)
                }
                val profileEffortOptions = listOf<ReasoningEffort?>(null) +
                    profileCapabilities?.selectableEfforts.orEmpty()
                val globalEffortLabel = subagentSettings.resolvedReasoningEffort?.displayName
                val profileEffortLabels = profileEffortOptions.map { effort ->
                    when (effort) {
                        null -> globalEffortLabel?.let { "跟随全局（$it）" } ?: "跟随全局"
                        ReasoningEffort.DEFAULT -> "Auto"
                        else -> effort.displayName
                    }
                }
                val profileEffort = profileBinding?.resolvedReasoningEffort
                val profileEffortIndex = profileEffortOptions.indexOf(profileEffort)
                    .takeIf { it >= 0 } ?: 0
                val profileModelSummary = when {
                    profileTarget != null ->
                        "${profileTarget.provider.name} / ${profileTarget.model.displayName}"
                    !profileBinding?.modelId.isNullOrBlank() ->
                        "绑定模型已失效，将回退到全局或主模型"
                    else -> "跟随全局或主模型"
                }
                val contextBudgetOptions = remember(profileBinding?.contextWindow) {
                    val current = profileBinding?.contextWindow
                    if (current != null && current !in SUBAGENT_CONTEXT_BUDGET_OPTIONS) {
                        listOf<Int?>(null) + (SUBAGENT_CONTEXT_BUDGET_OPTIONS.filterNotNull() + current).distinct().sorted()
                    } else {
                        SUBAGENT_CONTEXT_BUDGET_OPTIONS
                    }
                }
                val contextBudgetIndex = contextBudgetOptions
                    .indexOf(profileBinding?.contextWindow)
                    .takeIf { it >= 0 } ?: 0
                val toolCallBudgetIndex = SUBAGENT_TOOL_CALL_BUDGET_OPTIONS
                    .indexOf(profileBinding?.maxToolCalls)
                    .takeIf { it >= 0 } ?: 0
                val profileTools = profileBinding?.tools
                val toolPolicySummary = when {
                    profileTools == null -> "跟随角色预设"
                    profileTools == listOf("*") -> "全部非 GUI 工具"
                    profileTools.isEmpty() -> "不允许任何工具"
                    else -> {
                        val selected = profileTools.toSet()
                        val labels = SubagentPermissionCatalog.categories.filter { category ->
                            category.tools.isNotEmpty() && selected.containsAll(category.tools)
                        }.map { it.title }
                        labels.takeIf(List<String>::isNotEmpty)?.joinToString(" · ")
                            ?: "自定义 ${profileTools.size} 项工具"
                    }
                } + profileBinding?.disallowedTools
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { " · 禁用 ${it.size} 项" }
                    .orEmpty()
                val profileCandidateRoutingEnabled = profileBinding?.candidateRoutingEnabled
                    ?: subagentSettings.candidateRoutingEnabled
                val profileIconSpec = remember(selectedProfile.name, selectedProfile.builtin, iconVersion) {
                    SubagentIconCatalog.resolve(selectedProfile, context)
                }
                SubagentProfileDetailContent(
                    profile = selectedProfile,
                    iconSpec = profileIconSpec,
                    selectedTab = profileTab,
                    modelSummary = profileModelSummary,
                    effortOptions = profileEffortOptions,
                    effortLabels = profileEffortLabels,
                    selectedEffortIndex = profileEffortIndex,
                    toolPolicySummary = toolPolicySummary,
                    contextBudgetOptions = contextBudgetOptions,
                    contextBudgetLabels = contextBudgetOptions.map { value ->
                        value?.let { "${formatSubagentTokenBudget(it)} tokens" }
                            ?: selectedProfile.defaultContextWindow?.let { "${formatSubagentTokenBudget(it)} tokens（岗位默认）" }
                            ?: "跟随模型窗口"
                    },
                    selectedContextBudgetIndex = contextBudgetIndex,
                    toolCallBudgetOptions = SUBAGENT_TOOL_CALL_BUDGET_OPTIONS,
                    toolCallBudgetLabels = SUBAGENT_TOOL_CALL_BUDGET_OPTIONS.map { value ->
                        value?.let { "$it 次" }
                            ?: selectedProfile.defaultMaxToolCalls?.let { "$it 次（岗位默认）" }
                            ?: "不设调用上限"
                    },
                    selectedToolCallBudgetIndex = toolCallBudgetIndex,
                    candidateRoutingEnabled = profileCandidateRoutingEnabled,
                    onConfigureModel = {
                        modelSheetProfileName = selectedProfile.name
                        showModelSheet = true
                    },
                    onConfigureTools = { toolPolicyProfileName = selectedProfile.name },
                    onSelectEffort = { effort ->
                        scope.launch {
                            RuntimeConfigRepository.setSubagentSettings(
                                SubagentProfileBindingPolicy.withBinding(
                                    subagentSettings,
                                    selectedProfile.name,
                                    profileBinding.orEmpty().copy(
                                        reasoningEffort = effort?.wireValue,
                                    ),
                                ),
                            )
                        }
                    },
                    onSelectContextBudget = { value ->
                        scope.launch {
                            RuntimeConfigRepository.setSubagentSettings(
                                SubagentProfileBindingPolicy.withBinding(
                                    subagentSettings,
                                    selectedProfile.name,
                                    profileBinding.orEmpty().copy(contextWindow = value),
                                ),
                            )
                        }
                    },
                    onSelectToolCallBudget = { value ->
                        scope.launch {
                            RuntimeConfigRepository.setSubagentSettings(
                                SubagentProfileBindingPolicy.withBinding(
                                    subagentSettings,
                                    selectedProfile.name,
                                    profileBinding.orEmpty().copy(maxToolCalls = value),
                                ),
                            )
                        }
                    },
                    onCandidateRoutingChange = { enabled ->
                        scope.launch {
                            RuntimeConfigRepository.setSubagentSettings(
                                SubagentProfileBindingPolicy.withBinding(
                                    subagentSettings,
                                    selectedProfile.name,
                                    profileBinding.orEmpty().copy(candidateRoutingEnabled = enabled),
                                ),
                            )
                        }
                    },
                    onEdit = if (!selectedProfile.builtin) {
                        { editProfile(selectedProfile) }
                    } else {
                        null
                    },
                    onDelete = if (!selectedProfile.builtin) {
                        { pendingDeleteProfile = selectedProfile }
                    } else {
                        null
                    },
                )
            }
        } else {
            if (settingsTab == 0) item(key = "config_group") {
                SmallTitle("调度与默认配置")
                Card(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 12.dp),
                ) {
                    SwitchPreference(
                        title = "会话子智能体",
                        summary = "长会话与复杂任务自动新建子智能体分担（默认开启，也可在「模型策略与推理 → 默认推理与运行」中切换）",
                        checked = subagentEnabled,
                        enabled = agentPrefs != null,
                        onCheckedChange = { checked ->
                            if (agentPrefs == null) return@SwitchPreference
                            scope.launch {
                                runCatching {
                                    io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
                                        .get(context)
                                        .setRuntimePreferenceFromUi(Prefs.Keys.AGENT_SUBAGENT_ENABLED, checked)
                                    subagentEnabled = checked
                                }
                            }
                        },
                    )
                    ArrowPreference(
                        title = "默认运行模型",
                        summary = secondarySummary,
                        enabled = subagentEnabled,
                        onClick = {
                            modelSheetProfileName = null
                            showModelSheet = true
                        },
                    )
                    val navigator = LocalPlugin2Navigator.current
                    ArrowPreference(
                        title = "全局默认会议主 Agent",
                        summary = "前往会议室设置",
                        enabled = navigator != null,
                        onClick = { navigator?.invoke(AppRoute.MeetingSettings) },
                    )
                    SwitchPreference(
                        title = "优先从模型备用池选模",
                        summary = "未指定专属模型时自动从「模型策略与推理 → 模型备用池」选取合适模型",
                        checked = subagentSettings.candidateRoutingEnabled,
                        enabled = subagentEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                RuntimeConfigRepository.setSubagentSettings(
                                    subagentSettings.copy(candidateRoutingEnabled = enabled),
                                )
                            }
                        },
                    )
                    OverlayDropdownPreference(
                        title = "同时运行上限",
                        items = (1..SubagentSettings.MAX_PARALLEL_AGENTS).map { "$it 个" },
                        selectedIndex = subagentSettings.resolvedMaxParallelAgents - 1,
                        enabled = subagentEnabled,
                        onSelectedIndexChange = { index ->
                            scope.launch {
                                RuntimeConfigRepository.setSubagentSettings(
                                    subagentSettings.copy(
                                        maxParallelAgents = (index + 1).coerceIn(1, SubagentSettings.MAX_PARALLEL_AGENTS),
                                    ),
                                )
                            }
                        },
                    )
                    if (effortOptions.size > 1) {
                        OverlayDropdownPreference(
                            title = "默认思考强度",
                            items = effortLabels,
                            selectedIndex = selectedEffortIndex,
                            enabled = subagentEnabled,
                            onSelectedIndexChange = { index ->
                                val chosen = effortOptions.getOrNull(index)
                                scope.launch {
                                    RuntimeConfigRepository.setSubagentSettings(
                                        subagentSettings.copy(reasoningEffort = chosen?.wireValue),
                                    )
                                }
                            },
                        )
                    }
                }
            }

            if (settingsTab == 1) item(key = "builtin_group") {
                SmallTitle("内置 Agent")
                Card(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .padding(bottom = NexoUiMetrics.groupGap),
                ) {
                    SubagentProfile.BUILTIN_PROFILES.forEachIndexed { index, profile ->
                        if (index > 0) {
                            NexoHairlineDivider(startInset = 64.dp, endInset = 16.dp)
                        }
                        val iconSpec = remember(profile.name, profile.builtin) {
                            SubagentIconCatalog.resolve(profile)
                        }
                        SubagentProfileRow(
                            profile = profile,
                            iconSpec = iconSpec,
                            hasCustomBinding = subagentSettings.bindingFor(profile.name) != null,
                            onClick = { inspectedProfile = profile },
                        )
                    }
                }
            }

            if (settingsTab == 2) item(key = "custom_group") {
                SmallTitle("自定义 Agent")
                Card(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .padding(bottom = NexoUiMetrics.groupGap),
                ) {
                    if (customProfiles.isEmpty()) {
                        ListEmptyState(
                            title = "还没有自定义 Agent",
                            summary = "定义专属职责、工具权限与独立运行模型",
                            icon = Icons.Rounded.Extension,
                            action = {
                                NexoUniformDialogButton(
                                    action = NexoDialogActionSpec(
                                        text = "新建 Agent",
                                        primary = true,
                                        onClick = {
                                            editorError = null
                                            editorDraft = CustomSubagentDraft()
                                        },
                                    ),
                                    modifier = Modifier.fillMaxWidth(0.56f),
                                )
                            },
                        )
                    } else {
                        customProfiles.forEachIndexed { index, profile ->
                            if (index > 0) {
                                NexoHairlineDivider(startInset = 64.dp, endInset = 16.dp)
                            }
                            val iconSpec = remember(profile.name, profile.builtin, iconVersion) {
                                SubagentIconCatalog.resolve(profile, context)
                            }
                            SubagentProfileRow(
                                profile = profile,
                                iconSpec = iconSpec,
                                hasCustomBinding = subagentSettings.bindingFor(profile.name) != null,
                                onClick = { inspectedProfile = profile },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubagentProfileRow(
    profile: SubagentProfile,
    iconSpec: SubagentIconSpec,
    hasCustomBinding: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = rememberNexoInteractionSource()
    NexoInteractiveRow(
        interactionSource = interactionSource,
        enabled = true,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = interactionSource,
                indication = nexoRippleIndication(),
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        NexoIconTile(
            icon = iconSpec.icon,
            tone = iconSpec.tone,
            size = 38.dp,
            glyphSize = 20.dp,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = profile.displayName,
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 15.sp, lineHeight = 21.sp),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (hasCustomBinding) {
                    TagChip(
                        text = "已配置",
                        tone = TagChipTone.Emphasized,
                    )
                }
            }
            Text(
                text = profile.summary,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
            modifier = Modifier.size(18.dp),
        )
    }
}
