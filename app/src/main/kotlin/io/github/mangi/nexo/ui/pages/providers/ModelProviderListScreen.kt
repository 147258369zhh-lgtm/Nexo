package io.github.mangi.nexo.ui.pages.providers

import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.annotation.DrawableRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.ModelRoleRouter
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.catalogCapabilities
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.isMagpieModelCompatible
import io.github.mangi.nexo.data.model.modelCatalogSource
import io.github.mangi.nexo.data.model.typeLabel
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.data.repository.ProviderConnectionProbe
import io.github.mangi.nexo.data.repository.ProviderHealthRecord
import io.github.mangi.nexo.data.repository.ProviderHealthState
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.maskGatewayDisplayUrl
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.providerModelProbeTargets
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelPickerGroup
import io.github.mangi.nexo.ui.components.UnifiedModelPickerItem
import io.github.mangi.nexo.ui.components.UnifiedModelProviderAccordionCard
import io.github.mangi.nexo.ui.components.UnifiedModelSearchBar
import io.github.mangi.nexo.ui.components.UnifiedModelSpecialOption
import io.github.mangi.nexo.ui.components.UnifiedSpecialOptionCard
import io.github.mangi.nexo.ui.components.modelOrProviderBrandLogoRes
import io.github.mangi.nexo.ui.model.modelCatalogDetails
import io.github.mangi.nexo.ui.model.modelHealthLabel
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.navigation.NewProviderType
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityKey
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityStats
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.providers.ProviderListRow
import io.github.zhh_lgtm.nexo.ui.providers.ProviderListStatusTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoInputField as InputField
import io.github.mangi.nexo.ui.components.NexoOverlayDialog as OverlayDialog
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference

@Composable
internal fun ModelProviderListScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val catalogSnapshot by remember { NexoModelCatalog.snapshot }.collectAsStateWithLifecycle()
    val providers = catalogSnapshot.displayProviders
    val fullProviders = catalogSnapshot.providers
    val providerCredentialState = catalogSnapshot.credentialReady
    val connectionHealth = catalogSnapshot.providerHealth
    val modelHealth = catalogSnapshot.modelHealth
    val candidateSettings = catalogSnapshot.candidateSettings
    val modelRoleSettings = catalogSnapshot.roleSettings
    val deletedBuiltInIds by remember {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.deletedBuiltInProviderIdsFlow()
    }.collectAsStateWithLifecycle(initialValue = emptySet())
    val restorableBuiltIns = remember(deletedBuiltInIds, providers) {
        val activeIds = providers.mapTo(hashSetOf()) { it.id }
        io.github.mangi.nexo.data.provider.BuiltinProviders.PROVIDERS.filter {
            it.id in deletedBuiltInIds && it.id !in activeIds
        }
    }
    var showRestoreBuiltInsDialog by remember { mutableStateOf(false) }
    val quotaSnapshots by io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.providerSnapshots.collectAsStateWithLifecycle()
    val refreshingQuotas by io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.isRefreshing.collectAsStateWithLifecycle()
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) { ProviderConnectionHealthStore.observe(context) }
    }
    LaunchedEffect(fullProviders) {
        val regularProviders = fullProviders.filterNot { it.usesMagpieGateway || it.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID }
        if (regularProviders.isNotEmpty()) {
            io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.refreshAll(context, regularProviders, force = false)
        }
    }
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val pageTab = selectedTab.coerceIn(0, 1)
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    var candidateReliability by remember {
        mutableStateOf(emptyMap<AgentCandidateReliabilityKey, AgentCandidateReliabilityStats>())
    }
    LaunchedEffect(context, pageTab) {
        if (pageTab != 1) return@LaunchedEffect
        RunMetricsActions.queries(context).candidateReliability().collect { candidateReliability = it }
    }
    var searchQuery by remember { mutableStateOf("") }
    var showCandidateModels by rememberSaveable { mutableStateOf(false) }
    var showLocalVoicePicker by remember { mutableStateOf(false) }
    val mediaSettings by remember { CloudToolsSettingsRepository.settingsFlow() }
        .collectAsStateWithLifecycle(initialValue = null)
    var providerToDelete by remember { mutableStateOf<ProviderSetting?>(null) }
    var showDeleteUnavailableDialog by remember { mutableStateOf(false) }
    var deletingUnavailable by remember { mutableStateOf(false) }
    var batchProbeJob by remember { mutableStateOf<Job?>(null) }
    var batchProbeProgress by remember { mutableIntStateOf(0) }
    var batchProbeTotal by remember { mutableIntStateOf(0) }
    var candidatePickerOpen by remember { mutableStateOf(false) }
    var savingOrder by remember { mutableStateOf(false) }
    fun saveOrder(order: List<ModelCandidateBinding>) {
        if (savingOrder) return
        savingOrder = true
        scope.launch {
            try {
                NexoModelCatalog.updateFallbackChain(order)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "模型顺序未保存，请重试", Toast.LENGTH_LONG).show()
            } finally {
                savingOrder = false
            }
        }
    }
    var rolePickerTarget by remember { mutableStateOf<ModelRolePickerTarget?>(null) }
    suspend fun saveRoleSettings(save: suspend () -> Unit) {
        try {
            save()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Toast.makeText(context, failure.message ?: "处理模型未保存，请重新选择", Toast.LENGTH_LONG).show()
        }
    }
    val providerListState = rememberLazyListState()
    val strategyListState = rememberLazyListState()

    fun runModelProbeBatch() {
        if (batchProbeJob?.isActive == true) {
            batchProbeJob?.cancel()
            Toast.makeText(context, "正在停止模型检测", Toast.LENGTH_SHORT).show()
            return
        }
        batchProbeProgress = 0
        batchProbeJob = scope.launch {
            var succeeded = 0
            var failed = 0
            var skipped = 0
            try {
                val targets = withContext(Dispatchers.IO) { providerModelProbeTargets(ProviderRepository.allProviders()) }
                if (targets.isEmpty()) {
                    Toast.makeText(context, "没有待检测的云端文本模型", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                batchProbeTotal = targets.size
                targets.forEachIndexed { index, target ->
                    batchProbeProgress = index + 1
                    val currentProvider = withContext(Dispatchers.IO) {
                        ProviderRepository.providerById(target.provider.id)
                    }
                    val currentModel = currentProvider?.models?.firstOrNull { it.id == target.model.id }
                    if (currentProvider == null || currentModel == null || currentModel != target.model ||
                        !currentProvider.isEnabled || !currentModel.isEnabled ||
                        !currentModel.isChatModel() || currentModel.source == ModelSource.LOCAL ||
                        ProviderEndpoint.isLocalOrPrivate(currentProvider.baseUrl)
                    ) {
                        skipped += 1
                    } else {
                        val result = ProviderConnectionProbe.test(context, currentProvider, currentModel)
                        if (result.isSuccess) succeeded += 1 else failed += 1
                    }
                }
                Toast.makeText(
                    context,
                    "检测完成：通过 $succeeded，失败 $failed，跳过 $skipped",
                    Toast.LENGTH_LONG,
                ).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "模型检测中断；已完成结果已同步", Toast.LENGTH_LONG).show()
            } finally {
                batchProbeJob = null
                batchProbeProgress = 0
                batchProbeTotal = 0
            }
        }
    }

    LaunchedEffect(Unit) {
        RuntimeConfigRepository.ensureDefaults(NexoApp.serviceInstance)
    }

    val unavailableModels = remember(providers, modelHealth) {
        collectUnavailableModels(providers, modelHealth)
    }
    val filteredProviders = remember(providers, searchQuery) {
        val query = searchQuery.trim()
        providers.filter { provider ->
            query.isBlank() ||
                provider.name.contains(query, ignoreCase = true) ||
                maskGatewayDisplayUrl(provider.baseUrl).contains(query, ignoreCase = true) ||
                provider.typeLabel.contains(query, ignoreCase = true)
        }.sortedByDescending { it.usesMagpieGateway || it.usesEmbeddedMagpie }
    }
    val usableProviders = remember(providers, providerCredentialState) {
        resolveUsableFallbackProviders(providers, providerCredentialState)
    }
    val primary = catalogSnapshot.primaryChat?.let { FallbackModelSelection(it.provider, it.model) }
    val candidateRows = remember(candidateSettings.candidates, providers, providerCredentialState, candidateReliability, modelHealth) {
        candidateSettings.candidates.map { binding ->
            val provider = providers.firstOrNull { it.id == binding.providerId }
            val model = provider?.models?.firstOrNull { it.id == binding.modelId }
            val status = when {
                provider == null || model == null -> "模型已移除"
                !provider.isEnabled || !model.isEnabled || !binding.enabled -> "已停用"
                providerCredentialState[provider.id] == false -> "连接未配置"
                else -> null
            }
            val health = modelHealth[ModelHealthKey(binding.providerId, binding.modelId)]?.takeIf { it.wireModelId == model?.modelId }
            CandidateModelRowUi(
                binding = binding,
                provider = provider,
                model = model,
                details = model?.let { modelCatalogDetails(requireNotNull(provider).modelCatalogSource(it), it.catalogCapabilities(), modelHealthLabel(health), status) }
                    ?: status.orEmpty(),
                stats = candidateReliability[AgentCandidateReliabilityKey(binding.providerId, binding.modelId)],
            )
        }
    }
    val candidatePickerProviders = remember(usableProviders, candidateSettings.candidates) {
        resolveCandidatePickerProviders(usableProviders, candidateSettings.candidates)
    }
    val textRoleProviders = remember(usableProviders) {
        usableProviders.mapNotNull { choice ->
            choice.models.filter { it.isChatModel() }.takeIf(List<Model>::isNotEmpty)
                ?.let { FallbackProviderChoice(choice.provider, it) }
        }
    }
    fun chooseRole(modelId: String?, providerId: String?): FallbackModelSelection? =
        textRoleProviders.firstNotNullOfOrNull { choice ->
            if (providerId != null && choice.provider.id != providerId) return@firstNotNullOfOrNull null
            choice.models.firstOrNull { it.id == modelId }
                ?.let { FallbackModelSelection(choice.provider, it) }
        }

    EntryBackHandler(enabled = showLocalVoicePicker) { showLocalVoicePicker = false }
    if (showLocalVoicePicker) {
        val voiceModels = catalogSnapshot.localModels.filter(ModelRoleRouter::isLocalSpeechRecord)
        MiuixScaffoldPage(title = "选择本地语音模型", onBack = { showLocalVoicePicker = false }) {
            item(key = "clear_voice") {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
                    insideMargin = PaddingValues(0.dp),
                ) {
                    FallbackPickerRow(
                        title = "清除本地语音绑定",
                        subtitle = "跟随语音设置中的默认 ASR / TTS",
                        selected = modelRoleSettings.localVoiceModelId == null,
                        logoRes = null,
                        fallbackIcon = Icons.Rounded.Block,
                        trailingCheck = true,
                        onClick = {
                            showLocalVoicePicker = false
                            scope.launch { saveRoleSettings { NexoModelCatalog.updateLocalVoiceModel(null) } }
                        },
                    )
                }
            }
            if (voiceModels.isEmpty()) {
                item(key = "voice_empty") {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                        insideMargin = PaddingValues(0.dp),
                    ) {
                        ArrowPreference(
                            title = "前往本地模型下载语音模型",
                            onClick = {
                                showLocalVoicePicker = false
                                onNavigate(AppRoute.LocalModels)
                            },
                        )
                    }
                }
            } else {
                item(key = "voice_models_card") {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                        insideMargin = PaddingValues(0.dp),
                    ) {
                        voiceModels.forEachIndexed { index, record ->
                            if (index > 0) NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
                            FallbackPickerRow(
                                title = record.displayName,
                                subtitle = if (ModelRoleRouter.isLocalAsrRecord(record)) "本地语音识别（ASR）" else "本地语音合成（TTS）",
                                selected = modelRoleSettings.localVoiceModelId == record.id,
                                logoRes = providerBrandLogoRes("local-runtime"),
                                trailingCheck = true,
                                onClick = {
                                    showLocalVoicePicker = false
                                    scope.launch { saveRoleSettings { NexoModelCatalog.updateLocalVoiceModel(record.id) } }
                                },
                            )
                        }
                    }
                }
            }
        }
        return
    }
    EntryBackHandler(enabled = rolePickerTarget != null) { rolePickerTarget = null }
    if (rolePickerTarget != null) {
        val target = rolePickerTarget ?: return
        val entryRole = target.entryRole
        val pickerProviders = when {
            target.requiresVision -> textRoleProviders.mapNotNull { choice ->
                choice.models.filter(Model::supportsVision).takeIf(List<Model>::isNotEmpty)
                    ?.let { FallbackProviderChoice(choice.provider, it) }
            }
            entryRole != null -> textRoleProviders.mapNotNull { choice ->
                choice.models.filter(entryRole::accepts).takeIf(List<Model>::isNotEmpty)
                    ?.let { FallbackProviderChoice(choice.provider, it) }
            }
            else -> textRoleProviders
        }
        fun updateBinding(binding: ModelRoleBinding?) {
            rolePickerTarget = null
            scope.launch {
                saveRoleSettings {
                    if (target == ModelRolePickerTarget.VISION_FALLBACK) {
                        NexoModelCatalog.updateVisionFallback(binding)
                    } else {
                        NexoModelCatalog.updateRoleBinding(target.keyPrefix, binding)
                    }
                }
            }
        }
        FallbackModelPickerPage(
            providers = pickerProviders,
            selected = when (target) {
                ModelRolePickerTarget.AUXILIARY -> chooseRole(modelRoleSettings.auxiliaryModelId, modelRoleSettings.auxiliaryProviderId)
                ModelRolePickerTarget.VISION_FALLBACK -> chooseRole(modelRoleSettings.visionFallbackModelId, modelRoleSettings.visionFallbackProviderId)
                ModelRolePickerTarget.COMPACTION -> chooseRole(modelRoleSettings.compactionModelId, modelRoleSettings.compactionProviderId)
                ModelRolePickerTarget.MEMORY -> chooseRole(modelRoleSettings.memoryModelId, modelRoleSettings.memoryProviderId)
                ModelRolePickerTarget.LEARNING -> chooseRole(modelRoleSettings.learningModelId, modelRoleSettings.learningProviderId)
                ModelRolePickerTarget.TRANSCRIPT -> chooseRole(modelRoleSettings.transcriptModelId, modelRoleSettings.transcriptProviderId)
                ModelRolePickerTarget.NOTEBOOK -> modelRoleSettings.entryBinding(EntryTextModelRole.NOTEBOOK)?.let { chooseRole(it.modelId, it.providerId) }
                ModelRolePickerTarget.APP_MANAGER -> modelRoleSettings.entryBinding(EntryTextModelRole.APP_MANAGER)?.let { chooseRole(it.modelId, it.providerId) }
                ModelRolePickerTarget.FLOATING_ASSISTANT -> modelRoleSettings.entryBinding(EntryTextModelRole.FLOATING_ASSISTANT)?.let { chooseRole(it.modelId, it.providerId) }
            },
            clearTitle = when (target) {
                ModelRolePickerTarget.AUXILIARY -> "清除后台轻量模型"
                ModelRolePickerTarget.VISION_FALLBACK -> "清除视觉补位，自动取备用链"
                ModelRolePickerTarget.COMPACTION -> "清除压缩模型，恢复继承"
                ModelRolePickerTarget.MEMORY -> "清除记忆模型，恢复继承"
                ModelRolePickerTarget.LEARNING -> "清除自学习模型，恢复继承"
                ModelRolePickerTarget.TRANSCRIPT -> "清除语音整理模型，恢复继承"
                ModelRolePickerTarget.NOTEBOOK, ModelRolePickerTarget.APP_MANAGER, ModelRolePickerTarget.FLOATING_ASSISTANT -> "清除专属模型，跟随主力"
            },
            onDismissRequest = { rolePickerTarget = null },
            onSelect = { provider, model -> updateBinding(ModelRoleBinding(model.id, provider.id)) },
            onClear = { updateBinding(null) },
        )
        return
    }
    EntryBackHandler(enabled = candidatePickerOpen) { candidatePickerOpen = false }
    if (candidatePickerOpen) {
        FallbackModelPickerPage(
            providers = candidatePickerProviders,
            selected = null,
            clearTitle = "取消添加",
            onDismissRequest = { candidatePickerOpen = false },
            onSelect = { provider, model ->
                candidatePickerOpen = false
                saveOrder(candidateSettings.candidates + ModelCandidateBinding(providerId = provider.id, modelId = model.id))
                Toast.makeText(context, "已加入备用池：${model.displayName.ifBlank { model.modelId }}", Toast.LENGTH_SHORT).show()
            },
            onClear = { candidatePickerOpen = false },
        )
        return
    }

    val closeCandidates = { showCandidateModels = false }
    EntryBackHandler(enabled = showCandidateModels, onBack = closeCandidates)
    if (showCandidateModels) {
        val remainingAddableCount = remember(candidatePickerProviders) {
            candidatePickerProviders.sumOf { it.models.size }
        }
        val canAdd = candidatePickerProviders.isNotEmpty() && !savingOrder &&
            candidateRows.size < ModelCandidateSettings.MAX_CANDIDATES
        GlobalModelOrderPage(
            candidateSettings = candidateSettings,
            providers = providers,
            candidateRows = candidateRows,
            canAdd = canAdd,
            remainingAddableCount = remainingAddableCount,
            savingOrder = savingOrder,
            onAddClick = {
                when {
                    candidateRows.size >= ModelCandidateSettings.MAX_CANDIDATES -> {
                        Toast.makeText(
                            context,
                            "模型备用池最多支持 ${ModelCandidateSettings.MAX_CANDIDATES} 个模型，请先移除不需要的模型",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    textRoleProviders.isEmpty() -> {
                        Toast.makeText(
                            context,
                            "暂无可用聊天模型，请先在服务商中配置连接并启用模型",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    candidatePickerProviders.isEmpty() -> {
                        Toast.makeText(
                            context,
                            "所有可用聊天模型均已在备用池中",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    else -> candidatePickerOpen = true
                }
            },
            onSaveOrder = ::saveOrder,
            onBack = closeCandidates,
        )
        return
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.ui_model_provider_e8c7f5),
        onBack = onBack,
        actions = {
            if (pageTab == 0) {
                val running = batchProbeJob?.isActive == true
                NexoCompactAction(
                    text = if (running) "取消 $batchProbeProgress/$batchProbeTotal" else "检测",
                    icon = if (running) Icons.Rounded.Block else Icons.Rounded.Refresh,
                    enabled = running || catalogSnapshot.loadState == CatalogLoadState.LOADED,
                    onClick = ::runModelProbeBatch,
                    modifier = Modifier.padding(end = 12.dp),
                )
            }
        },
        listState = if (pageTab == 1) strategyListState else providerListState,
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf(
                    stringResource(R.string.settings_tab_providers),
                    "模型策略与推理",
                ),
                selectedTab = pageTab,
                onTabSelected = { selectedTab = it },
            )
        },
    ) {
        if (pageTab == 0) {
            item(key = "search") {
                InputField(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    onSearch = {},
                    expanded = false,
                    onExpandedChange = {},
                    label = stringResource(R.string.ui_search_provider_74e049),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = pageHorizontal)
                        .padding(top = 8.dp, bottom = 4.dp),
                )
            }
        }

        if (pageTab == 1) {
            item(key = "model_roles") {
                ModelRoleRoutingSection(
                    snapshot = catalogSnapshot,
                    textRoleProviders = textRoleProviders,
                    onOpenFallbackChain = { showCandidateModels = true },
                    onPickRole = { rolePickerTarget = it },
                    onPickLocalVoice = { showLocalVoicePicker = true },
                    onFloatingEffortChange = { effort ->
                        scope.launch { saveRoleSettings { NexoModelCatalog.updateFloatingAssistantEffort(effort) } }
                    },
                )
            }
            item(key = "default_runtime") {
                ProviderSection(title = "默认推理与运行") {
                    ProviderRuntimeSwitch(
                        title = stringResource(R.string.ui_deep_thinking_enabled_by_default_c032d6),
                        prefKey = Prefs.Keys.AGENT_THINKING_ENABLED,
                    )
                    ProviderRuntimeSwitch(
                        title = stringResource(R.string.settings_auto_compaction),
                        prefKey = Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED,
                    )
                    ProviderRuntimeSwitch(
                        title = "会话子智能体",
                        summary = "长会话与复杂任务积极新建子智能体分担，优先从模型备用池选模",
                        prefKey = Prefs.Keys.AGENT_SUBAGENT_ENABLED,
                    )
                }
            }
        }

        if (pageTab == 0) {
            if (searchQuery.isBlank()) {
                item(key = "account_connections") {
                    ProviderSection(title = "账号接入") {
                        ProviderActionRow(
                            title = stringResource(R.string.magpie_accounts_title),
                            summary = "多账号反代网关",
                            leadingIcon = { ProviderBrandIcon("magpie") },
                            onClick = { onNavigate(AppRoute.MagpieAccounts) },
                        )
                        if (mediaSettings?.onlineImage?.enabled == true) {
                            NexoHairlineDivider(startInset = 60.dp, endInset = 16.dp)
                            ProviderActionRow(
                                title = "已有独立图片连接",
                                summary = "旧版图片接口",
                                leadingIcon = {
                                    NexoIconTile(Icons.Rounded.Image, tone = NexoIconTone.TOOL, size = 32.dp, glyphSize = 18.dp)
                                },
                                onClick = { onNavigate(AppRoute.ExistingImageConnection) },
                            )
                        }
                    }
                }
            }
            if (unavailableModels.isNotEmpty()) {
                item(key = "unavailable_cleanup") {
                    UnavailableModelsBanner(
                        count = unavailableModels.size,
                        busy = deletingUnavailable || batchProbeJob?.isActive == true,
                        onDeleteClick = { showDeleteUnavailableDialog = true },
                        modifier = Modifier
                            .padding(horizontal = pageHorizontal)
                            .padding(top = 4.dp, bottom = 2.dp),
                    )
                }
            }
            item(key = "list_heading") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = pageHorizontal),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        SmallTitle(
                            text = pluralStringResource(R.plurals.provider_configured_count, filteredProviders.size, filteredProviders.size),
                        )
                    }
                    NexoCompactAction(
                        text = if (refreshingQuotas) "查余额…" else "刷新余额",
                        enabled = !refreshingQuotas && fullProviders.isNotEmpty(),
                        onClick = {
                            scope.launch {
                                val regularProviders = fullProviders.filterNot {
                                    it.usesMagpieGateway || it.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID
                                }
                                io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.refreshAll(
                                    context = context,
                                    providers = regularProviders,
                                    force = true,
                                )
                            }
                        },
                    )
                }
            }
            if (catalogSnapshot.loadState == CatalogLoadState.LOADING) {
                item(key = "providers_loading") {
                    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal).padding(bottom = 8.dp)) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                "正在加载模型服务商…",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            } else if (catalogSnapshot.loadState == CatalogLoadState.FAILED) {
                item(key = "providers_error") {
                    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal).padding(bottom = 8.dp)) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                "模型服务商加载失败，请稍后重试",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            } else if (filteredProviders.isEmpty()) {
                item(key = "providers_empty") {
                    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal).padding(bottom = 8.dp)) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (searchQuery.isBlank()) stringResource(R.string.provider_empty)
                                else stringResource(R.string.provider_no_matches),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            } else {
                item(key = "providers_group_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = pageHorizontal)
                            .padding(bottom = 8.dp),
                    ) {
                        filteredProviders.forEachIndexed { index, provider ->
                            if (index > 0) {
                                NexoHairlineDivider(startInset = 60.dp, endInset = 16.dp)
                            }
                            val isGateway = provider.usesMagpieGateway || provider.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID
                            ProviderListItem(
                                provider = provider,
                                isSelected = provider.id == primary?.provider?.id,
                                credentialsReady = providerCredentialState[provider.id] == true,
                                health = connectionHealth[provider.id],
                                quota = if (isGateway) null else quotaSnapshots[provider.id],
                                onOpen = { onNavigate(AppRoute.ModelProviderDetail(provider.id)) },
                                onDelete = { providerToDelete = provider },
                                onSelect = {
                                    scope.launch {
                                        try {
                                            if (!NexoModelCatalog.selectProvider(provider.id)) {
                                                Toast.makeText(context, "没有切换模型，请检查提供商连接或模型顺序容量", Toast.LENGTH_LONG).show()
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            Toast.makeText(context, "没有切换模型，请检查提供商连接或模型顺序容量", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
            item(key = "create_section") {
                ProviderSection(title = stringResource(R.string.ui_add_new_provider_74df54)) {
                    ProviderActionRow(
                        title = "从 models.dev 添加",
                        leadingIcon = {
                            NexoIconTile(Icons.Rounded.TravelExplore, tone = NexoIconTone.MODEL, size = 32.dp, glyphSize = 18.dp)
                        },
                        onClick = { onNavigate(AppRoute.CommunityCatalog) },
                    )
                    NexoHairlineDivider(startInset = 60.dp, endInset = 16.dp)
                    ProviderActionRow(
                        title = stringResource(R.string.ui_added_openai_compatible_6bd471),
                        leadingIcon = { ProviderBrandIcon(ProviderSourceTypes.OPENAI) },
                        onClick = { onNavigate(AppRoute.ModelProviderNew(NewProviderType.OpenAiCompatible)) },
                    )
                    NexoHairlineDivider(startInset = 60.dp, endInset = 16.dp)
                    ProviderActionRow(
                        title = stringResource(R.string.ui_new_anthropic_db6098),
                        leadingIcon = { ProviderBrandIcon(ProviderSourceTypes.ANTHROPIC) },
                        onClick = { onNavigate(AppRoute.ModelProviderNew(NewProviderType.Anthropic)) },
                    )
                    NexoHairlineDivider(startInset = 60.dp, endInset = 16.dp)
                    ProviderActionRow(
                        title = "新增 Gemini",
                        leadingIcon = { ProviderBrandIcon(ProviderSourceTypes.GEMINI) },
                        onClick = { onNavigate(AppRoute.ModelProviderNew(NewProviderType.Gemini)) },
                    )
                    NexoHairlineDivider(startInset = 60.dp, endInset = 16.dp)
                    ProviderActionRow(
                        title = "新增本地 / 局域网服务",
                        summary = "Ollama · LM Studio · llama.cpp",
                        leadingIcon = { ProviderBrandIcon("local-runtime") },
                        onClick = { onNavigate(AppRoute.ModelProviderNew(NewProviderType.LocalRuntime)) },
                    )
                    if (restorableBuiltIns.isNotEmpty()) {
                        NexoHairlineDivider(startInset = 60.dp, endInset = 16.dp)
                        ProviderActionRow(
                            title = "恢复已删除的内置服务商（${restorableBuiltIns.size}）",
                            summary = restorableBuiltIns.take(3).joinToString(" · ") { it.name },
                            leadingIcon = {
                                NexoIconTile(Icons.Rounded.Refresh, tone = NexoIconTone.SYSTEM, size = 32.dp, glyphSize = 18.dp)
                            },
                            onClick = { showRestoreBuiltInsDialog = true },
                        )
                    }
                }
            }
        }
    }

    if (showDeleteUnavailableDialog) {
        UnavailableModelsConfirmDialog(
            refs = unavailableModels,
            deleting = deletingUnavailable,
            onDismiss = { showDeleteUnavailableDialog = false },
            onConfirm = {
                if (deletingUnavailable) return@UnavailableModelsConfirmDialog
                deletingUnavailable = true
                scope.launch {
                    try {
                        val deleted = deleteUnavailableModels(context, unavailableModels)
                        showDeleteUnavailableDialog = false
                        Toast.makeText(context, "已删除 $deleted 个不可用模型", Toast.LENGTH_SHORT).show()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Toast.makeText(context, "删除失败，请稍后重试", Toast.LENGTH_LONG).show()
                    } finally {
                        deletingUnavailable = false
                    }
                }
            },
        )
    }

    if (showRestoreBuiltInsDialog && restorableBuiltIns.isNotEmpty()) {
        OverlayDialog(
            show = true,
            title = "恢复已删除的内置服务商",
            summary = "点击条目即可恢复对应内置预设，或一键全部恢复。",
            onDismissRequest = { showRestoreBuiltInsDialog = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                restorableBuiltIns.forEach { preset ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                scope.launch {
                                    NexoModelCatalog.resetBuiltIn(preset.id)
                                    Toast.makeText(context, "已恢复 ${preset.name}", Toast.LENGTH_SHORT).show()
                                    if (restorableBuiltIns.size <= 1) showRestoreBuiltInsDialog = false
                                }
                            }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ProviderIcon(preset)
                        Text(
                            text = preset.name,
                            style = MiuixTheme.textStyles.body2,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TagChip("恢复", tone = TagChipTone.Emphasized)
                    }
                }
                MiuixDialogActions(
                    confirmText = "全部恢复",
                    cancelText = "关闭",
                    onCancel = { showRestoreBuiltInsDialog = false },
                    onConfirm = {
                        scope.launch {
                            val count = io.github.mangi.nexo.data.repository.ProviderRepository.restoreAllDeletedBuiltIns()
                            RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance)
                            showRestoreBuiltInsDialog = false
                            Toast.makeText(context, "已恢复 $count 个内置服务商", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
        }
    }

    if (providerToDelete != null) {
        OverlayDialog(
            show = true,
            title = stringResource(R.string.ui_remove_provider_9f848f),
            summary = stringResource(R.string.provider_delete_summary, providerToDelete?.name.orEmpty()),
            onDismissRequest = { providerToDelete = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.ui_delete_3755f5),
                destructive = true,
                onCancel = { providerToDelete = null },
                onConfirm = {
                    scope.launch {
                        providerToDelete?.let { provider ->
                            NexoModelCatalog.deleteProvider(provider.id)
                            withContext(Dispatchers.IO) {
                                ProviderConnectionHealthStore.clear(context, provider.id)
                            }
                        }
                        providerToDelete = null
                    }
                },
            )
        }
    }
}

@Composable
private fun FallbackModelPickerPage(
    providers: List<FallbackProviderChoice>,
    selected: FallbackModelSelection?,
    clearTitle: String,
    onDismissRequest: () -> Unit,
    onSelect: (ProviderSetting, Model) -> Unit,
    onClear: () -> Unit,
) {
    EntryBackHandler(enabled = true, onBack = onDismissRequest)
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    var searchQuery by remember { mutableStateOf("") }
    val expandedByProvider = remember { mutableStateMapOf<String, Boolean>() }
    val choiceByProvider = remember(providers) { providers.associateBy { it.provider.id } }
    val quotaSnapshots by io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.providerSnapshots.collectAsStateWithLifecycle()
    val allGroups = remember(providers, quotaSnapshots) {
        providers.map { choice ->
            val sourceType = io.github.mangi.nexo.data.provider.ProviderSourceRegistry.resolve(choice.provider)
            UnifiedModelPickerGroup(
                providerId = choice.provider.id,
                providerName = choice.provider.name,
                providerSourceType = sourceType,
                providerLogoRes = providerBrandLogoRes(choice.provider),
                balanceBadge = if (choice.provider.usesMagpieGateway || choice.provider.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID) {
                    null
                } else {
                    quotaSnapshots[choice.provider.id]?.primaryLabel
                },
                models = choice.models.map { model ->
                    val showUpstream = choice.provider.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID ||
                        !model.upstreamProviderName.isNullOrBlank()
                    val resolvedUpstreamName = if (showUpstream) {
                        model.upstreamDisplayLabel()
                    } else {
                        model.externalRelayUpstreamLabel(choice.provider.name)
                    }
                    UnifiedModelPickerItem(
                        id = model.id,
                        providerId = choice.provider.id,
                        providerName = choice.provider.name,
                        providerSourceType = sourceType,
                        modelId = model.modelId,
                        displayName = model.displayName.ifBlank { model.modelId },
                        contextWindow = model.effectiveContextWindow ?: model.contextWindow,
                        supportsTools = model.supportsTools,
                        supportsVision = model.supportsVision,
                        supportsReasoning = model.supportsReasoning,
                        upstreamProviderId = if (resolvedUpstreamName != null) model.effectiveUpstreamProviderId else null,
                        upstreamProviderName = resolvedUpstreamName,
                        upstreamAccountCount = if (showUpstream) model.upstreamAccountCount else null,
                    )
                },
            )
        }
    }
    val filteredGroups = remember(allGroups, searchQuery) {
        UnifiedModelPickerCatalog.filterByQuery(allGroups, searchQuery)
    }
    val hasSearch = searchQuery.isNotBlank()
    val singleProvider = filteredGroups.size == 1

    MiuixScaffoldPage(
        title = "选择模型",
        onBack = onDismissRequest,
    ) {
        item(key = "picker_search") {
            UnifiedModelSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索供应商或模型",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(top = 8.dp, bottom = 6.dp),
            )
        }
        if (!hasSearch) {
            item(key = "clear") {
                UnifiedSpecialOptionCard(
                    option = UnifiedModelSpecialOption(
                        title = clearTitle,
                        selected = selected == null,
                        icon = Icons.Rounded.Block,
                        onClick = onClear,
                    ),
                    modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 4.dp),
                )
            }
        }
        if (filteredGroups.isEmpty()) {
            item(key = "picker_empty") {
                Text(
                    text = "未找到匹配的可用模型",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                )
            }
        } else {
            filteredGroups.forEach { group ->
                item(key = "fallback_provider:${group.providerId}") {
                    val expanded = hasSearch || singleProvider || (expandedByProvider[group.providerId] == true)
                    val containsSelection = selected != null && selected.provider.id == group.providerId &&
                        group.models.any { it.id == selected.model.id }
                    UnifiedModelProviderAccordionCard(
                        group = group,
                        expanded = expanded,
                        containsSelection = containsSelection,
                        selectedProviderId = selected?.provider?.id,
                        selectedModelId = selected?.model?.id,
                        onToggleExpand = {
                            if (!hasSearch && !singleProvider) {
                                expandedByProvider[group.providerId] = !(expandedByProvider[group.providerId] == true)
                            }
                        },
                        onSelect = { item ->
                            val choice = choiceByProvider[item.providerId] ?: return@UnifiedModelProviderAccordionCard
                            val model = choice.models.firstOrNull { it.id == item.id } ?: return@UnifiedModelProviderAccordionCard
                            onSelect(choice.provider, model)
                        },
                        modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FallbackPickerRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    @DrawableRes logoRes: Int?,
    fallbackIcon: ImageVector = Icons.Rounded.Dns,
    avatarSize: Dp = 30.dp,
    trailingCheck: Boolean = false,
    trailingChevron: Boolean = false,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnifiedBrandAvatar(
            logoRes = logoRes,
            fallbackIcon = fallbackIcon,
            tint = if (fallbackIcon == Icons.Rounded.Block) scheme.onSurfaceVariantSummary else scheme.primary,
            size = avatarSize,
            cornerRadius = if (avatarSize >= 34.dp) 10.dp else 9.dp,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) scheme.primary else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote2,
                    color = scheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected && trailingCheck) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(18.dp),
            )
        } else if (trailingChevron) {
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = scheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

@Composable
private fun ProviderListItem(
    provider: ProviderSetting,
    isSelected: Boolean,
    credentialsReady: Boolean,
    health: ProviderHealthRecord?,
    quota: io.github.mangi.nexo.agent.runtime.AccountQuotaSnapshot?,
    onOpen: () -> Unit,
    onDelete: (() -> Unit)?,
    onSelect: () -> Unit,
) {
    val activeModelId = provider.models.firstOrNull { it.isEnabled }?.id
    val currentHealth = health?.takeIf { it.modelId.isBlank() || activeModelId != null && it.modelId == activeModelId }
    val balanceLabel = quota?.primaryLabel?.takeIf { it.isNotBlank() }
    ProviderListRow(
        name = provider.name,
        enabled = provider.isEnabled,
        selected = isSelected,
        status = when {
            !provider.isEnabled -> stringResource(R.string.ui_disabled_0fe5a9)
            !credentialsReady -> "待配置"
            currentHealth?.state == ProviderHealthState.HEALTHY -> "已连接"
            currentHealth?.state == ProviderHealthState.CATALOG_AVAILABLE -> "目录可用"
            currentHealth?.state == ProviderHealthState.FAILED -> "故障"
            else -> "待检查"
        },
        statusTone = when {
            !provider.isEnabled || !credentialsReady -> ProviderListStatusTone.Neutral
            currentHealth?.state == ProviderHealthState.HEALTHY ||
                currentHealth?.state == ProviderHealthState.CATALOG_AVAILABLE -> ProviderListStatusTone.Positive
            currentHealth?.state == ProviderHealthState.FAILED -> ProviderListStatusTone.Error
            else -> ProviderListStatusTone.Neutral
        },
        positiveStatusColor = NexoIconTone.SYSTEM.accent,
        modelCount = pluralStringResource(R.plurals.provider_models_count, provider.models.size, provider.models.size),
        onOpen = onOpen,
        onDelete = onDelete,
        onSelect = onSelect,
        surface = { modifier, content -> Box(modifier) { content() } },
        icon = { ProviderIcon(provider) },
        selectedBadge = { TagChip(text = stringResource(R.string.ui_current_25e74d), tone = TagChipTone.Emphasized) },
        balanceBadge = if (balanceLabel != null) {
            {
                TagChip(
                    text = balanceLabel,
                    tone = if (quota.lowWarning) TagChipTone.Emphasized else TagChipTone.Normal,
                )
            }
        } else null,
    )
}

@Composable
private fun ProviderRuntimeSwitch(title: String, prefKey: String, summary: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember(prefKey) { mutableStateOf(false) }
    val preferences = remember { Prefs.localAgentPreferences() }
    val default = Prefs.Keys.BOOLEAN_DEFAULTS[prefKey] ?: true
    var checked by remember(preferences, prefKey) {
        mutableStateOf(preferences?.getBoolean(prefKey, default) ?: default)
    }
    DisposableEffect(preferences, prefKey) {
        val target = preferences ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == prefKey) checked = changed.getBoolean(prefKey, default)
        }
        target.registerOnSharedPreferenceChangeListener(listener)
        onDispose { target.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SwitchPreference(
        title = title,
        summary = summary,
        checked = checked,
        enabled = preferences != null && !saving,
        onCheckedChange = { enabled ->
            if (preferences == null || saving) return@SwitchPreference
            saving = true
            scope.launch {
                try {
                    io.github.mangi.nexo.agent.control.NexoSettingsControlPlane.get(context).setRuntimePreferenceFromUi(prefKey, enabled)
                    checked = enabled
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.settings_write_failed, Toast.LENGTH_SHORT).show()
                } finally {
                    saving = false
                }
            }
        },
    )
}
