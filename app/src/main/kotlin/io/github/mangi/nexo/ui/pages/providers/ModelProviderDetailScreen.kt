@file:android.annotation.SuppressLint("LocalContextGetResourceValueCall")

package io.github.mangi.nexo.ui.pages.providers

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.mangi.nexo.application.model.ProviderConfigDraft
import io.github.mangi.nexo.application.model.toProvider
import io.github.mangi.nexo.application.model.collectUnavailableModels
import io.github.mangi.nexo.data.repository.ProviderLoginPhase
import io.github.mangi.nexo.data.repository.providerLoginStore
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.model.withId
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.data.repository.ProviderConnectionProbe
import io.github.mangi.nexo.data.repository.ProviderHealthRecord
import io.github.mangi.nexo.data.repository.ProviderHealthState
import io.github.mangi.nexo.data.repository.connectionHealthFailure
import io.github.mangi.nexo.data.repository.providerSingleProbeTargets
import io.github.mangi.nexo.application.model.healthCheckedAt
import io.github.mangi.nexo.application.model.healthIsStale
import io.github.mangi.nexo.data.repository.RemoteModelFetcher
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.MiuixPageBottomSpacer
import io.github.mangi.nexo.ui.components.MiuixScaffold
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.zhh_lgtm.nexo.ui.foundation.horizontalCutoutPadding
import io.github.mangi.nexo.ui.navigation.NewProviderType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoOverlayDialog as OverlayDialog
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import androidx.compose.ui.unit.dp

@Composable
internal fun ModelProviderDetailScreen(
    providerId: String? = null,
    newType: NewProviderType? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val catalogSnapshot by remember { NexoModelCatalog.snapshot }.collectAsStateWithLifecycle()
    val connectionHealth = catalogSnapshot.providerHealth
    val modelHealth = catalogSnapshot.modelHealth
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) { ProviderConnectionHealthStore.observe(context) }
    }
    var createdId by remember { mutableStateOf<String?>(null) }
    var testingProviderId by remember { mutableStateOf<String?>(null) }
    val effectiveId = providerId ?: createdId
    val provider = effectiveId?.let { catalogSnapshot.providerById(it) }
    var batchProbeJob by remember(effectiveId) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var batchProbeProgress by remember(effectiveId) { mutableIntStateOf(0) }
    var batchProbeTotal by remember(effectiveId) { mutableIntStateOf(0) }
    var activeProbingModelId by remember(effectiveId) { mutableStateOf<String?>(null) }
    var showDeleteUnavailableDialog by remember(effectiveId) { mutableStateOf(false) }
    var deletingUnavailable by remember(effectiveId) { mutableStateOf(false) }
    val draft = remember(newType) {
        when (newType) {
            NewProviderType.OpenAiCompatible -> CustomProviderSetting(
                id = "",
                name = "",
                baseUrl = "",
                endpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
            )
            NewProviderType.LocalRuntime -> CustomProviderSetting(
                id = "",
                name = "本地模型服务",
                baseUrl = "http://127.0.0.1:11434/v1",
                endpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
                allowInsecureHttp = true,
            )
            NewProviderType.Anthropic -> AnthropicProviderSetting(
                id = "",
                name = "",
                baseUrl = "https://api.anthropic.com",
            )
            NewProviderType.Gemini -> GeminiProviderSetting(
                id = "",
                name = "",
            )
            null -> null
        }
    }

    LaunchedEffect(Unit) {
        RuntimeConfigRepository.ensureDefaults(NexoApp.serviceInstance)
    }

    if (provider == null && draft == null) {
        MiuixScaffoldPage(
            title = stringResource(R.string.route_provider_details),
            onBack = onBack,
        ) {
            item(key = "missing_provider") {
                Column(
                    modifier = Modifier.fillParentMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(when (catalogSnapshot.loadState) {
                        CatalogLoadState.LOADING -> "正在加载服务商信息…"
                        CatalogLoadState.FAILED -> "服务商信息加载失败，请重试"
                        CatalogLoadState.LOADED -> stringResource(R.string.ui_provider_does_not_exist_83cee6)
                    })
                    Spacer(modifier = Modifier.height(12.dp))
                    TextButton(text = stringResource(R.string.ui_return_11d024), onClick = onBack)
                }
            }
        }
        return
    }

    val initial = provider ?: draft!!
    val isNew = provider == null
    var currentTab by rememberSaveable(initial.id) { mutableIntStateOf(0) }
    LaunchedEffect(provider?.id, createdId, providerId) {
        if (providerId == null && createdId != null && provider?.id == createdId) {
            currentTab = 1
        }
    }
    // Keep draft in composition memory only: never serialize plaintext API keys, headers, or unbounded prompts into Bundle.
    var configDraft by remember(initial.id) {
        mutableStateOf(ProviderConfigDraft.from(initial))
    }
    val title = if (isNew) context.getString(R.string.page_create_new_provider_36cab9) else initial.name

    val unavailableModels = remember(initial, modelHealth, isNew) {
        if (isNew) emptyList() else collectUnavailableModels(listOf(initial), modelHealth)
    }

    MiuixScaffold(title = title, onBack = onBack) { paddingValues, scrollBehavior, sidePadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .horizontalCutoutPadding()
                .padding(top = paddingValues.calculateTopPadding()),
        ) {
            if (!isNew) {
                val probeTargets = remember(initial) { providerSingleProbeTargets(initial) }
                val okCount = probeTargets.count { model ->
                    val rec = modelHealth[ModelHealthKey(initial.id, model.id)]
                    rec != null && rec.wireModelId == model.modelId && !healthIsStale(rec.checkedAt) && rec.verified
                }
                val failCount = unavailableModels.size
                ProviderDetailStatusCard(
                    provider = initial,
                    health = connectionHealth[initial.id],
                    checking = testingProviderId == initial.id,
                    probingModels = batchProbeJob?.isActive == true,
                    probeProgress = batchProbeProgress,
                    probeTotal = batchProbeTotal,
                    canProbeModels = probeTargets.isNotEmpty() && initial.isEnabled && initial.hasUsableConnection(),
                    unavailableCount = failCount,
                    deletingUnavailable = deletingUnavailable,
                    modelProbeSummary = when {
                        okCount > 0 && failCount > 0 -> "模型测通：已通 $okCount · 不通 $failCount"
                        okCount > 0 -> "模型测通：已通 $okCount/${probeTargets.size}"
                        failCount > 0 -> "模型测通：不通 $failCount 个"
                        else -> null
                    },
                    onTest = {
                        if (testingProviderId != null) return@ProviderDetailStatusCard
                        testingProviderId = initial.id
                        scope.launch {
                            try {
                                ProviderConnectionProbe.testCatalog(context, initial)
                            } finally {
                                testingProviderId = null
                            }
                        }
                    },
                    onProbeModels = {
                        if (batchProbeJob?.isActive == true) {
                            batchProbeJob?.cancel()
                            batchProbeJob = null
                            activeProbingModelId = null
                            return@ProviderDetailStatusCard
                        }
                        if (probeTargets.isEmpty()) return@ProviderDetailStatusCard
                        batchProbeProgress = 0
                        batchProbeTotal = probeTargets.size
                        batchProbeJob = scope.launch {
                            try {
                                ProviderConnectionProbe.testProviderModels(context, initial.id, probeTargets) { progress, id ->
                                    batchProbeProgress = progress
                                    activeProbingModelId = id
                                }
                            } finally {
                                batchProbeJob = null
                                batchProbeProgress = 0
                                batchProbeTotal = 0
                                activeProbingModelId = null
                            }
                        }
                    },
                    onDeleteUnavailable = { showDeleteUnavailableDialog = true },
                    modifier = Modifier.padding(horizontal = sidePadding + 16.dp, vertical = 6.dp),
                )
            }
            val tabIds = if (isNew) listOf(0, 2, 3) else listOf(0, 1, 2, 3)
            NexoSettingsTabs(
                tabs = tabIds.map { tab ->
                    stringResource(when (tab) {
                        1 -> R.string.page_model_98fd0c
                        2 -> R.string.settings_tab_behavior
                        3 -> R.string.settings_tab_headers
                        else -> R.string.ui_connection_configuration_7d057b
                    })
                },
                selectedTab = tabIds.indexOf(currentTab).coerceAtLeast(0),
                onTabSelected = { currentTab = tabIds[it] },
                modifier = Modifier.padding(horizontal = sidePadding),
            )
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                ProviderConfigTab(
                    provider = initial,
                    draft = configDraft,
                    onDraftChange = { configDraft = it },
                    scope = scope,
                    isNew = isNew,
                    activeTab = currentTab,
                    scrollBehavior = scrollBehavior,
                    contentSidePadding = sidePadding,
                    onCreated = { id -> createdId = id },
                    onDeleted = onBack,
                )
                if (!isNew) {
                    ProviderModelsTab(
                        provider = initial,
                        visible = currentTab == 1,
                        scope = scope,
                        scrollBehavior = scrollBehavior,
                        contentSidePadding = sidePadding,
                        externalProbingModelId = activeProbingModelId,
                        unavailableCount = unavailableModels.size,
                        onDeleteUnavailable = if (unavailableModels.isNotEmpty() && !deletingUnavailable && batchProbeJob?.isActive != true) {
                            { showDeleteUnavailableDialog = true }
                        } else null,
                    )
                }
            }
        }
    }

    if (showDeleteUnavailableDialog) {
        UnavailableModelsConfirmDialog(
            refs = unavailableModels,
            deleting = deletingUnavailable,
            onDismiss = { showDeleteUnavailableDialog = false },
            onConfirm = { delete ->
                if (deletingUnavailable) return@UnavailableModelsConfirmDialog
                deletingUnavailable = true
                scope.launch {
                    try {
                        val count = NexoModelCatalog.cleanUnavailableModels(unavailableModels, delete)
                        showDeleteUnavailableDialog = false
                        val action = if (delete) "删除" else "隐藏"
                        val message = if (count == 0) "模型状态已变更，未处理" else "已$action $count 个不可用模型"
                        NexoNotice.show(context, message, NexoNotice.SHORT)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        NexoNotice.show(context, "本地处理失败，请检查列表后重试", NexoNotice.LONG)
                    } finally {
                        deletingUnavailable = false
                    }
                }
            },
        )
    }
}

@Composable
private fun ProviderDetailStatusCard(
    provider: ProviderSetting,
    health: ProviderHealthRecord?,
    checking: Boolean,
    probingModels: Boolean,
    probeProgress: Int,
    probeTotal: Int,
    canProbeModels: Boolean,
    unavailableCount: Int,
    deletingUnavailable: Boolean,
    modelProbeSummary: String?,
    onTest: () -> Unit,
    onProbeModels: () -> Unit,
    onDeleteUnavailable: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentHealth = health?.takeIf { it.modelId.isBlank() }
    val catalogSupported = provider !is io.github.mangi.nexo.data.model.GeminiProviderSetting ||
        !GeminiEndpointMode.isVertex(provider.geminiEndpointMode)
    val stale = currentHealth?.let { healthIsStale(it.checkedAt) } == true
    Card(modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .squircleSurface(MiuixTheme.colorScheme.secondaryContainer, 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ProviderIcon(provider)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "服务商连接状态",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                    NexoSingleLineText(
                        text = modelProbeSummary
                            ?: currentHealth?.let { "${it.message} · ${healthCheckedAt(it.checkedAt)}" }
                            ?: if (catalogSupported) "支持目录探测与逐模型测通" else "请在模型列表中单独测通",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                NexoStatusPill(
                    text = when {
                        !provider.isEnabled -> "停用"
                        probingModels -> "测通 $probeProgress/$probeTotal"
                        checking -> "查目录中"
                        !catalogSupported -> "无目录检测"
                        stale -> "记录过期"
                        currentHealth?.state == ProviderHealthState.CATALOG_AVAILABLE -> "目录可用"
                        currentHealth?.state == ProviderHealthState.FAILED -> "目录失败"
                        provider.hasUsableConnection() -> "待检查"
                        else -> "待配置"
                    },
                    tone = when {
                        !provider.isEnabled -> NexoStatusTone.Neutral
                        probingModels || checking -> NexoStatusTone.Warning
                        stale -> NexoStatusTone.Neutral
                        currentHealth?.state == ProviderHealthState.CATALOG_AVAILABLE -> NexoStatusTone.Positive
                        currentHealth?.state == ProviderHealthState.FAILED -> NexoStatusTone.Danger
                        else -> NexoStatusTone.Neutral
                    },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(
                    text = if (checking) "检测中…" else "检测目录",
                    enabled = catalogSupported && !checking && !probingModels && provider.hasUsableConnection(),
                    onClick = onTest,
                    modifier = Modifier.weight(1f),
                )
                NexoCompactAction(
                    text = if (probingModels) "停止测通 ($probeProgress/$probeTotal)" else "全部测通",
                    enabled = (canProbeModels || probingModels) && !checking,
                    onClick = onProbeModels,
                    modifier = Modifier.weight(1f),
                )
            }
            if (unavailableCount > 0 && !probingModels) {
                DestructiveCompactAction(
                    text = if (deletingUnavailable) "正在处理不可用模型…" else "处理不可用 ($unavailableCount)",
                    icon = NexoIcons.DeleteOutline,
                    enabled = !checking && !deletingUnavailable,
                    onClick = onDeleteUnavailable,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ProviderConfigTab(
    provider: ProviderSetting,
    draft: ProviderConfigDraft,
    onDraftChange: (ProviderConfigDraft) -> Unit,
    scope: CoroutineScope,
    isNew: Boolean,
    activeTab: Int,
    scrollBehavior: ScrollBehavior,
    contentSidePadding: Dp,
    onCreated: (String) -> Unit,
    onDeleted: () -> Unit,
) {
    val context = LocalContext.current
    var headersExpanded by rememberSaveable { mutableStateOf(true) }
    var status by remember { mutableStateOf<String?>(null) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showPublicEnableDialog by remember { mutableStateOf(false) }
    var isWorking by remember { mutableStateOf(false) }
    var creationCommitted by remember { mutableStateOf(false) }
    val connectionListState = rememberLazyListState()
    val behaviorListState = rememberLazyListState()
    val headersListState = rememberLazyListState()
    // 只恢复中断提示；回调监听、验证码和授权 URL 随登录会话销毁。
    var loginInProgress by rememberSaveable(provider.id) { mutableStateOf(false) }
    var pendingInterruption by remember(provider.id) { mutableStateOf(loginInProgress) }
    val loginStore = remember(provider.id, scope) { providerLoginStore(provider.id, scope) }
    val loginState by loginStore.state.collectAsStateWithLifecycle()
    var browserError by remember(loginState.prompt) { mutableStateOf<String?>(null) }
    val openBrowser: () -> Unit = {
        loginState.prompt?.let { browserError = openProviderAccountLink(context, it.authorizationUrl) }
    }
    DisposableEffect(loginStore) {
        onDispose { loginStore.close() }
    }
    LaunchedEffect(loginStore, draft.authMode, provider.authMode) {
        loginStore.load(draft.authMode, interrupted = pendingInterruption)
        pendingInterruption = false
    }
    LaunchedEffect(loginState.phase) {
        loginInProgress = loginState.phase == ProviderLoginPhase.Saving || loginState.phase == ProviderLoginPhase.Authorizing
    }
    LaunchedEffect(loginState.prompt) {
        val prompt = loginState.prompt
        if (prompt != null && prompt.userCode == null) openBrowser()
    }

    if (activeTab != 1) {
        LazyColumn(
            state = when (activeTab) {
                2 -> behaviorListState
                3 -> headersListState
                else -> connectionListState
            },
            modifier = Modifier
                .fillMaxSize()
                // 低层 MiuixScaffold 只负责把顶栏 Insets 传给调用方，输入法 Insets 由列表自行消费。
                .imePadding()
                .scrollEndHaptic()
                .overScrollVertical()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                start = contentSidePadding,
                end = contentSidePadding,
            ),
            overscrollEffect = null,
        ) {
            if (activeTab == 0) {
                item(key = "connection") {
                    ProviderSection(title = stringResource(R.string.ui_connection_configuration_7d057b)) {
                        ProviderConnectionFields(
                            provider = provider,
                            draft = draft,
                            onDraftChange = onDraftChange,
                            loginState = loginState,
                            enabled = !isWorking && !loginState.isBusy,
                            browserError = browserError,
                            onOpenBrowser = openBrowser,
                            onManageUsage = { browserError = openProviderAccountLink(context, "https://chatgpt.com/codex/settings/usage") },
                            onLogin = {
                                val validationError = validateProviderDraft(context, draft)
                                if (validationError != null) {
                                    status = context.getString(R.string.provider_error, validationError)
                                } else {
                                    loginStore.login(draft.toProvider(provider))
                                }
                            },
                            onDisconnect = loginStore::disconnect,
                            onCancel = loginStore::cancel,
                        )
                        BasicComponent(
                            title = if (GeminiEndpointMode.isVertex(draft.endpointMode))
                                "测试草稿连接（可能计费）" else "测试草稿目录",
                            summary = testStatus,
                            enabled = !isWorking && !loginState.isBusy &&
                                (!io.github.mangi.nexo.data.provider.PublicModelChannels.isPublic(provider.id) || provider.isEnabled),
                            onClick = {
                                val validationError = validateProviderDraft(context, draft)
                                if (validationError != null) {
                                    testStatus = context.getString(R.string.provider_error, validationError)
                                    return@BasicComponent
                                }
                                scope.launch {
                                    isWorking = true
                                    testStatus = context.getString(R.string.page_testing_f43705)
                                    try {
                                        testStatus = testConnection(
                                            context,
                                            draft.toProvider(provider)
                                        )
                                    } finally {
                                        isWorking = false
                                    }
                                }
                            },
                        )
                    }
                }
            }

            if (activeTab == 3 && !GeminiEndpointMode.isVertex(draft.endpointMode)) {
                providerHeadersEditor(
                    headers = draft.headers,
                    expanded = headersExpanded,
                    onExpandedChange = { headersExpanded = it },
                    onHeadersChange = { onDraftChange(draft.copy(headers = it)) },
                    enabled = !isWorking && !loginState.isBusy,
                )
            }

            if (activeTab == 2) {
                item(key = "preferences_and_prompt") {
                    ProviderSection(title = stringResource(R.string.ui_preferences_and_strategies_2abd3c)) {
                        SwitchPreference(
                            title = stringResource(R.string.ui_enable_this_provider_683a76),
                            checked = draft.isEnabled,
                            onCheckedChange = {
                                if (it && !provider.isEnabled && io.github.mangi.nexo.data.provider.PublicModelChannels.isPublic(provider.id)) {
                                    showPublicEnableDialog = true
                                } else onDraftChange(draft.copy(isEnabled = it))
                            },
                            enabled = !isWorking && !loginState.isBusy,
                        )
                    }
                    ProviderSection(title = stringResource(R.string.ui_system_prompt_word_193981)) {
                        TextField(
                            value = draft.systemPrompt,
                            onValueChange = { onDraftChange(draft.copy(systemPrompt = it)) },
                            label = stringResource(R.string.ui_leave_blank_to_use_the_default_mobile_agent_prompt_w_21e7c8),
                            useLabelAsPlaceholder = true,
                            singleLine = false,
                            minLines = 4,
                            enabled = !isWorking && !loginState.isBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                        )
                    }
                    if (!isNew && !provider.usesMagpieGateway && !provider.usesEmbeddedMagpie) {
                        ProviderBalanceConfigSection(provider = provider)
                    }
                }
            }

            item(key = "actions") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    TextButton(
                        text = when {
                            isWorking -> context.getString(R.string.page_saving_d70d42)
                            creationCommitted -> context.getString(R.string.page_created_62cfc5)
                            isNew -> context.getString(R.string.page_create_fcbd09)
                            else -> context.getString(R.string.page_save_configuration_817af1)
                        },
                        enabled = !isWorking && !loginState.isBusy && !creationCommitted,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            val validationError = validateProviderDraft(context, draft)
                            if (validationError != null) {
                                status = context.getString(R.string.provider_error, validationError)
                                return@TextButton
                            }
                            scope.launch {
                                isWorking = true
                                val built = draft.toProvider(provider)
                                try {
                                    if (isNew) {
                                        val added = io.github.mangi.nexo.data.repository.ProviderSettingsService(context).save(
                                            built.withId(ProviderRepository.newId())
                                        )
                                        RuntimeConfigRepository.syncToRemotePreferences(
                                            NexoApp.serviceInstance
                                        )
                                        status = context.getString(R.string.capability_provider_created)
                                        creationCommitted = true
                                        onCreated(added.id)
                                    } else {
                                        val saved = io.github.mangi.nexo.data.repository.ProviderSettingsService(context).save(built, provider)
                                        RuntimeConfigRepository.syncToRemotePreferences(
                                            NexoApp.serviceInstance
                                        )
                                        if (!provider.isEnabled && built.isEnabled &&
                                            io.github.mangi.nexo.data.provider.PublicModelChannels.isPublic(provider.id)) {
                                            try {
                                                val catalog = RemoteModelFetcher.fetchCatalog(saved).getOrThrow()
                                                io.github.mangi.nexo.data.repository.ModelRepository.addDiscoveredCatalog(catalog)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                status = "已启用，模型目录拉取失败：${failure.message ?: "请重试"}"
                                                return@launch
                                            }
                                        }
                                        status = when {
                                            !built.isEnabled -> context.getString(R.string.page_saved_provider_not_enabled_7afa54)
                                            else -> context.getString(R.string.capability_provider_saved)
                                        }
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (throwable: Throwable) {
                                    status = context.getString(
                                        R.string.provider_error,
                                        throwable.message ?: context.getString(R.string.provider_save_failed),
                                    )
                                } finally {
                                    isWorking = false
                                }
                            }
                        },
                    )
                    if (!isNew && activeTab == 2) {
                        if (provider.isBuiltIn) {
                            Spacer(modifier = Modifier.height(12.dp))
                            TextButton(
                                text = context.getString(R.string.page_reset_built_in_configuration_35b6ec),
                                enabled = !isWorking && !loginState.isBusy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { showResetDialog = true },
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        TextButton(
                            text = context.getString(R.string.page_remove_provider_9f848f),
                            enabled = !isWorking && !loginState.isBusy,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.textButtonColors(
                                textColor = MiuixTheme.colorScheme.error,
                            ),
                            onClick = { showDeleteDialog = true },
                        )
                    }
                    status?.let { message ->
                        Text(
                            text = message,
                            style = MiuixTheme.textStyles.footnote2,
                            color = if (message.startsWith(context.getString(R.string.page_fail_3e3c80))) StatusError else StatusSuccess,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }

            item(key = "bottom_spacer") {
                MiuixPageBottomSpacer()
            }
        }
    }

    if (showPublicEnableDialog) {
        io.github.zhh_lgtm.nexo.ui.providers.PublicChannelConfirmation(
            provider.name,
            onDismiss = { showPublicEnableDialog = false },
            onConfirm = {
                showPublicEnableDialog = false
                onDraftChange(draft.copy(isEnabled = true))
            },
            enabling = true,
        )
    }

    if (showDeleteDialog) {
        OverlayDialog(
            show = true,
            title = stringResource(R.string.ui_remove_provider_9f848f),
            summary = stringResource(R.string.provider_delete_summary, provider.name),
            onDismissRequest = { if (!isWorking) showDeleteDialog = false },
        ) {
            MiuixDialogActions(
                confirmText = if (isWorking) context.getString(R.string.page_deleting_6f941d) else context.getString(R.string.page_delete_3755f5),
                cancelEnabled = !isWorking,
                confirmEnabled = !isWorking,
                destructive = true,
                onCancel = { showDeleteDialog = false },
                onConfirm = {
                    scope.launch {
                        isWorking = true
                        try {
                            NexoModelCatalog.deleteProvider(provider.id)
                            ProviderConnectionHealthStore.clear(context, provider.id)
                            showDeleteDialog = false
                            onDeleted()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (throwable: Throwable) {
                            status = context.getString(
                                R.string.provider_error,
                                throwable.message ?: context.getString(R.string.provider_delete_failed),
                            )
                            showDeleteDialog = false
                        } finally {
                            isWorking = false
                        }
                    }
                },
            )
        }
    }

    if (showResetDialog) {
        OverlayDialog(
            show = true,
            title = stringResource(R.string.ui_reset_built_in_configuration_35b6ec),
            summary = stringResource(R.string.provider_reset_summary, provider.name),
            onDismissRequest = { if (!isWorking) showResetDialog = false },
        ) {
            MiuixDialogActions(
                confirmText = if (isWorking) context.getString(R.string.page_resetting_616090) else context.getString(R.string.page_reset_3d8134),
                cancelEnabled = !isWorking,
                confirmEnabled = !isWorking,
                // 重置会覆盖用户改过的连接与模型配置，与删除同属破坏性确认。
                destructive = true,
                onCancel = { showResetDialog = false },
                onConfirm = {
                    scope.launch {
                        isWorking = true
                        try {
                            NexoModelCatalog.resetBuiltIn(provider.id)
                            status = context.getString(R.string.page_reset_a0cc65)
                            showResetDialog = false
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (throwable: Throwable) {
                            status = context.getString(
                                R.string.provider_error,
                                throwable.message ?: context.getString(R.string.provider_reset_failed),
                            )
                            showResetDialog = false
                        } finally {
                            isWorking = false
                        }
                    }
                },
            )
        }
    }
}

private suspend fun testConnection(
    context: android.content.Context,
    provider: ProviderSetting,
): String {
    if (provider is io.github.mangi.nexo.data.model.GeminiProviderSetting && GeminiEndpointMode.isVertex(provider.geminiEndpointMode)) {
        return ProviderConnectionProbe.testDraft(provider)
            .fold({ it.message }, { context.getString(R.string.provider_error, connectionHealthFailure(it)) })
    }
    return RemoteModelFetcher.fetch(provider)
        .map { context.resources.getQuantityString(R.plurals.provider_models_fetched, it.size, it.size) }
        .getOrElse { throwable ->
            context.getString(
                R.string.provider_error,
                connectionHealthFailure(throwable),
            )
        }
}

@Composable
private fun ProviderBalanceConfigSection(provider: ProviderSetting) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshots by io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.providerSnapshots.collectAsStateWithLifecycle()
    val snap = snapshots[provider.id]
    val saved = remember(provider.id) {
        io.github.mangi.nexo.agent.runtime.CustomBalanceConfigStore.get(context, provider.id)
    }
    var customUrl by remember(provider.id) { mutableStateOf(saved?.url.orEmpty()) }
    var customPath by remember(provider.id) { mutableStateOf(saved?.jsonPath.orEmpty()) }
    var customToken by remember(provider.id) { mutableStateOf(saved?.token.orEmpty()) }
    var customUnit by remember(provider.id) { mutableStateOf(saved?.unit.orEmpty()) }
    var expanded by remember(provider.id) { mutableStateOf(saved?.isConfigured == true) }
    var querying by remember(provider.id) { mutableStateOf(false) }

    ProviderSection(title = "账户余额与自定义查询接口") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = snap?.primaryLabel ?: "未查询余额",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        color = if (snap?.hasData == true) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                    )
                    val note = snap?.secondaryLabel ?: snap?.error ?: "支持官方/中转站余额接口，也可配置自定义 JSONPath"
                    Text(
                        text = note,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 2,
                    )
                }
                NexoCompactAction(
                    text = if (querying) "查询中…" else "查余额",
                    enabled = !querying && provider.isEnabled,
                    onClick = {
                        querying = true
                        scope.launch {
                            try {
                                io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.refreshProvider(
                                    context = context,
                                    provider = provider,
                                    force = true,
                                )
                            } finally {
                                querying = false
                            }
                        }
                    },
                )
            }
            NexoCompactAction(
                text = if (expanded) "收起自定义余额接口" else "配置自定义余额接口（可选）",
                onClick = { expanded = !expanded },
            )
            if (expanded) {
                TextField(
                    value = customUrl,
                    onValueChange = { customUrl = it },
                    label = "余额接口 URL（如 https://relay.example.com/api/balance）",
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = customPath,
                    onValueChange = { customPath = it },
                    label = "JSON 路径（如 data.available_balance 或 balance_infos[0].total_balance）",
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextField(
                        value = customUnit,
                        onValueChange = { customUnit = it },
                        label = "单位（如 CNY / USD / 积分）",
                        useLabelAsPlaceholder = true,
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    TextField(
                        value = customToken,
                        onValueChange = { customToken = it },
                        label = "专用 Token（留空用 API Key）",
                        useLabelAsPlaceholder = true,
                        singleLine = true,
                        modifier = Modifier.weight(1.4f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoCompactAction(
                        text = "保存并测试",
                        enabled = !querying && customUrl.isNotBlank() && customPath.isNotBlank(),
                        onClick = {
                            val cfg = io.github.mangi.nexo.agent.runtime.CustomBalanceConfig(
                                url = customUrl.trim(),
                                jsonPath = customPath.trim(),
                                token = customToken.trim(),
                                unit = customUnit.trim(),
                            )
                            if (!io.github.mangi.nexo.agent.runtime.CustomBalanceConfigStore.isAllowedUrl(cfg.url, provider.allowInsecureHttp)) {
                                NexoNotice.show(context, "余额接口需使用 HTTPS（或开启局域网 HTTP）", NexoNotice.LONG)
                                return@NexoCompactAction
                            }
                            io.github.mangi.nexo.agent.runtime.CustomBalanceConfigStore.save(context, provider.id, cfg)
                            querying = true
                            scope.launch {
                                try {
                                    val result = io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.refreshProvider(
                                        context = context,
                                        provider = provider,
                                        force = true,
                                    )
                                    val msg = result?.primaryLabel?.let { "自定义余额：$it" }
                                        ?: result?.error
                                        ?: "未获取到余额"
                                    NexoNotice.show(context, msg, NexoNotice.LONG)
                                } finally {
                                    querying = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    NexoCompactAction(
                        text = "清除自定义",
                        enabled = !querying && (customUrl.isNotBlank() || customPath.isNotBlank()),
                        onClick = {
                            io.github.mangi.nexo.agent.runtime.CustomBalanceConfigStore.clear(context, provider.id)
                            customUrl = ""
                            customPath = ""
                            customToken = ""
                            customUnit = ""
                            NexoNotice.show(context, "已恢复默认余额适配", NexoNotice.SHORT)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}
