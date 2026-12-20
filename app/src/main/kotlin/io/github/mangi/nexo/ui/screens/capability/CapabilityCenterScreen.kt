package io.github.mangi.nexo.ui.screens.capability

import io.github.mangi.nexo.agent.connector.connectorConfigStore
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.capabilities.SkillMarketChrome
import io.github.zhh_lgtm.nexo.ui.capabilities.SkillMarketEntry
import io.github.zhh_lgtm.nexo.ui.capabilities.SkillMarketFilters as MarketFilters
import io.github.zhh_lgtm.nexo.ui.capabilities.SkillMarketItemCard
import io.github.zhh_lgtm.nexo.ui.capabilities.SkillMarketItemState
import io.github.zhh_lgtm.nexo.ui.capabilities.SkillMarketSearchState
import io.github.zhh_lgtm.nexo.ui.capabilities.SkillMarketVersionFilter as VersionFilter
import io.github.zhh_lgtm.nexo.ui.capabilities.projectSkillMarketResults
import io.github.zhh_lgtm.nexo.ui.capabilities.skillMarketResultItems
import io.github.zhh_lgtm.nexo.ui.capabilities.skillMarketSearchItem
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Source
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.capability.ToolPlatformService
import io.github.mangi.nexo.agent.capability.ToolPlatformSnapshot
import io.github.mangi.nexo.agent.cloud.CloudToolAvailability
import io.github.mangi.nexo.agent.model.AgentCloudToolCatalog
import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.mangi.nexo.agent.plugin2.Plugin2InventorySnapshot
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.runtime.AgentBoundaryStore
import io.github.mangi.nexo.agent.skill.SkillPrerequisiteReport
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.McpCredentialStatus
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import io.github.mangi.nexo.fork.a2a.A2ATaskEntity
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.flow.first
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.capability.SkillMarketDetails
import io.github.mangi.nexo.agent.capability.SkillMarketInstallOutcome
import io.github.mangi.nexo.agent.capability.SkillMarketItem
import io.github.mangi.nexo.agent.capability.SkillMarketService
import io.github.mangi.nexo.agent.capability.SkillMarketSnapshot
import io.github.mangi.nexo.agent.capability.SkillSourceDefinition
import io.github.mangi.nexo.agent.capability.SkillSourceTrust
import io.github.mangi.nexo.agent.capability.SkillUpdatePolicy
import io.github.mangi.nexo.agent.capability.SkillUpdateService
import io.github.mangi.nexo.agent.capability.SkillUpdateSettingsStore
import io.github.mangi.nexo.agent.capability.SkillUpdateState
import io.github.mangi.nexo.agent.capability.SkillUpdateStore
import io.github.mangi.nexo.agent.capability.SkillSourceType
import io.github.mangi.nexo.agent.capability.ApiConnectorAuthType
import io.github.mangi.nexo.agent.capability.ApiConnectorDefinition
import io.github.mangi.nexo.agent.capability.ApiConnectorService
import io.github.mangi.nexo.agent.skill.SkillIndexEntry
import io.github.mangi.nexo.agent.skill.SkillPrerequisiteStatus
import io.github.mangi.nexo.agent.skill.SkillReadinessInspector
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.screens.mcp.McpWorkshopScreen
import io.github.mangi.nexo.ui.screens.skills.CapabilitySkillWorkshopScreen
import io.github.mangi.nexo.ui.screens.skills.rememberCapabilitySkillWorkshop
import io.github.mangi.nexo.agent.mcp.McpServersLoadState
import io.github.mangi.nexo.ui.screens.mcp.rememberMcpServersLoadState
import io.github.mangi.nexo.ui.screens.mcp.rememberMcpExpiryTime
import io.github.mangi.nexo.ui.components.PreferenceIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAB_SKILL = 0
private const val TAB_MCP = 1
private const val TAB_CONNECTION = 2
private const val TAB_PLUGIN = 3
private const val TAB_USAGE = 4
private const val TAB_MARKET = 5
private const val TAB_SOURCES = 6
private const val TAB_UPDATES = 7
private const val TAB_SETTINGS = 8
private const val TAB_DEVICE = 9

internal val capabilityTabs = listOf("Skill", "MCP", "连接", "插件")

private data class LocalCapabilityData(
    val sources: List<SkillSourceDefinition>?,
    val skills: List<SkillIndexEntry>?,
    val apis: List<ApiConnectorDefinition>?,
    val updateState: SkillUpdateState?,
    val apiCredentialAvailable: Map<String, Boolean>,
    val skillChecks: Map<String, List<SkillPrerequisiteReport>>,
    val plugin2: Plugin2InventorySnapshot?,
    val savedConnections: List<SavedConnectorConfig>?,
    val a2aAgents: List<A2AAgentEntity>?,
    val platform: ToolPlatformSnapshot?,
    val boundary: AgentToolPolicy?,
    val cloudAvailability: Map<String, Boolean?>,
) {
    val complete: Boolean get() = sources != null && skills != null && apis != null && updateState != null
}

private data class McpInventoryFacts(
    val credentials: Map<String, McpCredentialStatus> = emptyMap(),
    val acceptedNames: Map<String, Set<String>> = emptyMap(),
)

private inline fun <T> readAbilityData(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

@Composable
internal fun CapabilityCenterScreen(
    onBack: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenMcpCatalog: (String) -> Unit,
    onOpenApiConnectors: () -> Unit,
    onOpenA2A: () -> Unit,
    onOpenTools: () -> Unit,
    onOpenLinux: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenLocalModels: () -> Unit,
    onLaunchForgePrompt: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = remember(context.applicationContext) {
        SkillMarketService(context.applicationContext)
    }
    val apiService = remember(context.applicationContext) {
        ApiConnectorService(context.applicationContext)
    }
    val updateService = remember(context.applicationContext) {
        SkillUpdateService(context.applicationContext)
    }
    var mcpRefreshKey by remember { mutableIntStateOf(0) }
    val mcpLoadState = rememberMcpServersLoadState(mcpRefreshKey)
    val mcpServers = (mcpLoadState as? McpServersLoadState.Loaded)?.servers.orEmpty()
    val mcpInventoryFacts by produceState(McpInventoryFacts(), mcpServers, mcpRefreshKey) {
        value = McpInventoryFacts()
        if (mcpServers.isNotEmpty()) value = withContext(Dispatchers.IO) {
            val credentials = mcpServers.filter { it.enabled && it.authorizationType != McpAuthorizationType.NONE }
                .mapNotNull { server -> readAbilityData { McpServerRepository.credentialStatus(server.id) }?.let { server.id to it } }
                .toMap()
            McpInventoryFacts(credentials, acceptedMcpNames(mcpServers))
        }
    }
    var tab by key("ability-center-sections-v5") { rememberSaveable { mutableIntStateOf(TAB_SKILL) } }
    var selectedServiceId by rememberSaveable { mutableStateOf<String?>(null) }
    var deviceInventoryName by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedInventoryKey by rememberSaveable { mutableStateOf<String?>(null) }
    var plugin2ManagementId by rememberSaveable { mutableStateOf<String?>(null) }
    var refreshGeneration by remember { mutableIntStateOf(0) }
    var localLoadGeneration by remember { mutableIntStateOf(0) }
    var localLoadJob by remember { mutableStateOf<Job?>(null) }
    var localData by remember { mutableStateOf<LocalCapabilityData?>(null) }
    val sources = localData?.sources.orEmpty()
    val installedSkills = localData?.skills.orEmpty()
    var market by remember { mutableStateOf<SkillMarketSnapshot?>(null) }
    var searching by remember { mutableStateOf(false) }
    var searchedQuery by remember { mutableStateOf("") }
    var showMarketSourceStatus by rememberSaveable { mutableStateOf(false) }
    var localLoading by remember { mutableStateOf(true) }
    var query by rememberSaveable { mutableStateOf("") }
    var notice by remember { mutableStateOf<CapabilityNotice?>(null) }
    var detailRequestState by remember { mutableStateOf(CapabilityDetailsRequestState<SkillMarketDetails>()) }
    val details = detailRequestState.details
    val detailLoading = detailRequestState.loading
    var detailJob by remember { mutableStateOf<Job?>(null) }
    var installing by remember { mutableStateOf(false) }
    var pendingUnverified by remember { mutableStateOf<SkillMarketItem?>(null) }
    var pendingReplacement by remember { mutableStateOf<PendingCapabilityReplacement?>(null) }
    var showAddSource by remember { mutableStateOf(false) }
    var sourceWorking by remember { mutableStateOf(false) }
    var showFilters by remember { mutableStateOf(false) }
    var filters by remember { mutableStateOf(MarketFilters()) }
    val updateState = localData?.updateState
    var checkingUpdates by remember { mutableStateOf(false) }
    var automaticUpdates by remember {
        mutableStateOf(SkillUpdateSettingsStore.enabled(context.applicationContext))
    }
    var sourcesReturnTab by key("ability-center-sources-return-v5") { rememberSaveable { mutableIntStateOf(TAB_SKILL) } }
    var localReturnTab by key("ability-center-local-return-v5") { rememberSaveable { mutableIntStateOf(TAB_SKILL) } }
    val localLoadFailed = !localLoading && localData?.complete != true
    val canReadUpdates = localData?.skills != null && localData?.sources != null && updateState != null
    val availableUpdates = remember(installedSkills, sources, updateState) {
        val enabledSourceIds = sources.filter { it.enabled }.mapTo(mutableSetOf()) { it.id }
        val installedById = installedSkills.associateBy { it.id }
        updateState?.updates.orEmpty().filter { update ->
            update.sourceId in enabledSourceIds && installedById[update.skillId]?.let {
                SkillUpdatePolicy.hasAvailableUpdate(update, it)
            } == true
        }
    }

    fun refreshLocal() {
        if (sourceWorking) return
        val generation = ++localLoadGeneration
        mcpRefreshKey++
        localLoadJob?.cancel()
        localLoading = true
        localLoadJob = scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val apis = readAbilityData { apiService.connectors() }
                    val credentials = apis.orEmpty().mapNotNull { connector ->
                        if (!connector.enabled || connector.authType == ApiConnectorAuthType.NONE) null
                        else readAbilityData { apiService.credentialAvailable(connector) }?.let { connector.id to it }
                    }.toMap()
                    val skills = readAbilityData {
                        SkillRuntime.createIndexService(context.applicationContext)
                            .listSkillsForManagement(forceRefresh = true)
                            .filter(SkillIndexEntry::installed)
                    }
                    val skillsWithRequirements = skills.orEmpty().filter { it.enabled && it.dependencies.isNotEmpty() }
                    val skillChecks = if (skillsWithRequirements.isEmpty()) emptyMap() else readAbilityData {
                        val environment = SkillReadinessInspector.capture(context)
                        skillsWithRequirements.associate { it.id to SkillReadinessInspector.inspect(it.dependencies, environment) }
                    }.orEmpty()
                    val connections = readAbilityData { connectorConfigStore(context).load() }
                    val platform = readAbilityData { ToolPlatformService(context).snapshot() }
                    val cloudToolIds = platform?.tools.orEmpty().map { it.descriptor.id }.filter { it in AgentCloudToolCatalog.names }
                    val cloudConfig = if (cloudToolIds.isEmpty()) null else readAbilityData {
                        CloudToolsSettingsRepository.resolveRuntimeConfig(context)
                    }
                    val cloudAvailability = cloudToolIds.associateWith { id ->
                        cloudConfig?.let { config -> readAbilityData { CloudToolAvailability.isAvailable(id, config) } }
                    }
                    LocalCapabilityData(
                        sources = readAbilityData { service.sources() },
                        skills = skills,
                        apis = apis,
                        updateState = readAbilityData { SkillUpdateStore(context.applicationContext).read() },
                        apiCredentialAvailable = credentials,
                        skillChecks = skillChecks,
                        plugin2 = readAbilityData { Plugin2Store.inventorySnapshot(context) },
                        savedConnections = connections,
                        a2aAgents = readAbilityData { abilityA2aRepository(context).observeAgents().first() },
                        platform = platform,
                        boundary = readAbilityData { AgentBoundaryStore.load() },
                        cloudAvailability = cloudAvailability,
                    )
                }
                if (generation == localLoadGeneration) localData = loaded
            } finally {
                if (generation == localLoadGeneration) {
                    localLoading = false
                    localLoadJob = null
                }
            }
        }
    }

    fun searchMarket() {
        if (searching || sourceWorking) return
        searching = true
        val submittedQuery = query.trim()
        scope.launch {
            try {
                val result = service.search(submittedQuery)
                searchedQuery = submittedQuery
                market = result
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                notice = CapabilityNotice(
                    title = "Skill 搜索失败",
                    message = safeMessage(failure),
                    isError = true,
                )
            } finally {
                searching = false
            }
        }
    }

    fun closeDetails() {
        detailRequestState = CapabilityDetailsRequestPolicy.invalidate(detailRequestState)
        detailJob?.cancel()
        detailJob = null
        detailRequestState = CapabilityDetailsRequestPolicy.close(detailRequestState)
    }

    fun openDetails(item: SkillMarketItem) {
        detailRequestState = CapabilityDetailsRequestPolicy.invalidate(detailRequestState)
        val generation = detailRequestState.generation
        detailJob?.cancel()
        detailRequestState = CapabilityDetailsRequestPolicy.begin(
            detailRequestState,
            SkillMarketDetails(item = item),
        )
        detailJob = scope.launch {
            try {
                val loaded = service.loadDetails(item)
                detailRequestState = CapabilityDetailsRequestPolicy.complete(detailRequestState, generation, loaded)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                detailRequestState = CapabilityDetailsRequestPolicy.complete(
                    detailRequestState,
                    generation,
                    SkillMarketDetails(item = item, detailWarning = safeMessage(failure)),
                )
            } finally {
                val isCurrent = CapabilityDetailsRequestPolicy.isCurrent(detailRequestState, generation)
                detailRequestState = CapabilityDetailsRequestPolicy.finish(detailRequestState, generation)
                if (isCurrent) detailJob = null
            }
        }
    }

    fun checkUpdates() {
        if (checkingUpdates) return
        checkingUpdates = true
        scope.launch {
            try {
                val result = updateService.check(notify = false)
                localData = localData?.copy(updateState = result)
                if (result.error != null) notice = CapabilityNotice("更新检查未完成", "请核对来源并重试。", true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = CapabilityNotice("更新检查未完成", "无法读取或保存检查记录。", true)
            } finally {
                checkingUpdates = false
            }
        }
    }

    fun install(
        item: SkillMarketItem,
        replaceSkillId: String? = null,
        allowUnverified: Boolean = false,
    ) {
        if (installing) return
        installing = true
        scope.launch {
            try {
                val outcome = service.install(
                    item = item,
                    replaceSkillId = replaceSkillId,
                    allowUnverified = allowUnverified,
                )
                when (outcome) {
                    is SkillMarketInstallOutcome.Success -> {
                        pendingUnverified = null
                        pendingReplacement = null
                        closeDetails()
                        val setupHint = if (outcome.setupRequiredSkillIds.isEmpty()) {
                            "已启用，将在下一轮对话中可用"
                        } else {
                            "已安装；" + outcome.setupRequiredSkillIds.size + " 个因依赖未满足暂未启用"
                        }
                        val warningHint = outcome.prerequisiteWarnings.firstOrNull()?.let { "\n" + it }.orEmpty()
                        notice = CapabilityNotice(
                            title = "Skill 已安装",
                            message = outcome.skills.joinToString { it.name } + " " + setupHint + warningHint,
                            isError = outcome.setupRequiredSkillIds.isNotEmpty(),
                        )
                        localData = localData?.let { current ->
                            current.copy(updateState = current.updateState?.let { state ->
                                state.copy(updates = state.updates.filterNot { it.key == item.key })
                            })
                        }
                        refreshLocal()
                        market = market?.copy(
                            items = market?.items.orEmpty().filterNot { it.key == item.key },
                        )
                    }
                    is SkillMarketInstallOutcome.Conflict -> {
                        val conflict = outcome.skills.firstOrNull()
                        if (conflict == null) {
                            notice = CapabilityNotice("无法替换", "安装器未返回可替换目标", true)
                        } else if (!conflict.replaceAllowed) {
                            notice = CapabilityNotice(
                                "同名 Skill 受保护",
                                "现有 " + conflict.name + " 不是可替换的用户 Skill",
                                true,
                            )
                        } else {
                            pendingReplacement = PendingCapabilityReplacement(
                                item = item,
                                skillId = conflict.id,
                                displayName = conflict.name,
                            )
                        }
                    }
                    is SkillMarketInstallOutcome.ConfirmationRequired -> {
                        pendingUnverified = item
                        notice = CapabilityNotice("需要确认来源", outcome.reason, false)
                    }
                    is SkillMarketInstallOutcome.Failure -> {
                        notice = CapabilityNotice(
                            title = if (outcome.recoveryRequired) "安装需要恢复" else "安装失败",
                            message = outcome.message,
                            isError = true,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = CapabilityNotice("安装未完成", "请核对 Skill 来源和本地存储后重试。", true)
            } finally {
                installing = false
            }
        }
    }

    LaunchedEffect(refreshGeneration) { refreshLocal() }
    LaunchedEffect(tab, sourceWorking) {
        if (tab == TAB_MARKET && !sourceWorking) searchMarket()
    }
    var resumedOnce by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        if (resumedOnce && !sourceWorking && !checkingUpdates && !installing) refreshGeneration++
        resumedOnce = true
        onPauseOrDispose { }
    }
    fun openSources() {
        sourcesReturnTab = tab
        tab = TAB_SOURCES
    }
    fun changeSources(failureTitle: String, onSuccess: () -> Unit = {}, change: () -> List<SkillSourceDefinition>) {
        if (searching || sourceWorking || localLoading || localData?.sources == null) return
        sourceWorking = true
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { change() }
                localData = localData?.copy(sources = updated)
                market = null
                onSuccess()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                notice = CapabilityNotice(failureTitle, safeMessage(failure), true)
            } finally {
                sourceWorking = false
            }
        }
    }
    DisposableEffect(service) {
        onDispose { service.close() }
    }

    fun openLocalTab(target: Int) { if (tab <= TAB_PLUGIN) localReturnTab = tab; tab = target }
    // Keep in-flight Skill changes alive when a user switches to another workshop.
    val skillWorkshop = rememberCapabilitySkillWorkshop(
        active = tab == TAB_SKILL,
        onFind = { openLocalTab(TAB_MARKET) },
        onUpdates = { openLocalTab(TAB_UPDATES) },
        onSources = ::openSources,
    )

    fun closeLocalPage() {
        when {
            tab == TAB_DEVICE -> { deviceInventoryName = null; selectedInventoryKey = null; tab = localReturnTab }
            tab == TAB_SOURCES -> tab = sourcesReturnTab
            tab > TAB_PLUGIN -> tab = localReturnTab
            else -> onBack()
        }
    }
    EntryBackHandler(enabled = tab > TAB_PLUGIN, onBack = ::closeLocalPage)
    val usageScroll = rememberLazyListState()
    val marketScroll = rememberLazyListState()
    val sourceScroll = rememberLazyListState()
    val updateScroll = rememberLazyListState()
    val diagnosticScroll = rememberLazyListState()
    val deviceScroll = rememberLazyListState()
    val workshopState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val workshopTabs: @Composable () -> Unit = {
        CapabilityCenterTabs(capabilityTabs, tab) { next -> tab = next }
    }
    var callsRefreshKey by remember { mutableIntStateOf(0) }
    var tasksRefreshKey by remember { mutableIntStateOf(0) }
    var callsExpanded by rememberSaveable { mutableStateOf(false) }
    var selectedCall by remember { mutableStateOf<AbilityCallEvent?>(null) }
    var selectedTask by remember { mutableStateOf<A2ATaskEntity?>(null) }
    val canChangeSources = localData?.sources != null && !localLoading && !searching && !sourceWorking
    val callsState = if (tab == TAB_USAGE) rememberAbilityCalls(callsRefreshKey) else null
    val tasksState = if (tab == TAB_USAGE) rememberAbilityTasks(tasksRefreshKey) else null
    val checkedAt = if (tab == TAB_SETTINGS) rememberMcpExpiryTime(mcpServers)
        else remember(localData, mcpLoadState, tab) { System.currentTimeMillis() }
    val builtinTitles = remember(context) {
        io.github.mangi.nexo.ui.app.buildToolsState(context).groups.flatMap { it.tools }.associate { it.id to it.title }
    }
    val inventory = remember(localData, mcpLoadState, mcpInventoryFacts, checkedAt, builtinTitles) {
        inventoryEntries(InventoryInputs(
            skills = localData?.skills, skillChecks = localData?.skillChecks.orEmpty(),
            plugin2 = localData?.plugin2,
            mcp = (mcpLoadState as? McpServersLoadState.Loaded)?.servers,
            mcpCredentials = mcpInventoryFacts.credentials, mcpAcceptedNames = mcpInventoryFacts.acceptedNames,
            apis = localData?.apis, apiCredentials = localData?.apiCredentialAvailable.orEmpty(),
            a2a = localData?.a2aAgents, connections = localData?.savedConnections,
            platform = localData?.platform, boundary = localData?.boundary, discoveryNames = NexoToolDiscoveryCatalog.NAMES,
            cloudAvailability = localData?.cloudAvailability.orEmpty(), builtinTitles = builtinTitles,
        ), now = checkedAt)
    }
    val inventoryMissing = buildList {
        if (localData?.skills == null) add("Skill")
        if (localData?.plugin2 == null) add("Plugin2")
        if (mcpLoadState !is McpServersLoadState.Loaded) add("MCP")
        if (localData?.apis == null) add("REST API")
        if (localData?.a2aAgents == null) add("A2A")
        if (localData?.savedConnections == null) add("其他连接")
        if (localData?.platform == null) add("内置工具与 Linux")
    }
    fun ownerAction(entry: InventoryEntry): Pair<String, () -> Unit> = when (entry.owner) {
        InventoryOwner.SKILL -> "打开 Skill 工坊" to { tab = TAB_SKILL }
        InventoryOwner.PLUGIN2 -> "打开插件管理" to { plugin2ManagementId = entry.id }
        InventoryOwner.MCP -> "打开 MCP 工坊" to { tab = TAB_MCP }
        InventoryOwner.API -> "打开 API 管理" to onOpenApiConnectors
        InventoryOwner.A2A -> "打开 A2A 管理" to onOpenA2A
        InventoryOwner.OTHER_CONNECTION -> "打开连接中心" to { tab = TAB_CONNECTION }
        InventoryOwner.BUILTIN -> "前往内置工具" to onOpenTools
        InventoryOwner.LINUX -> "前往 Linux 环境" to onOpenLinux
    }
    val sourceIssues = if (tab == TAB_SETTINGS) abilityAttentionItems(
        skills = null,
        mcpServers = null,
        apiConnectors = null,
        sources = localData?.sources,
        fetchedSources = market?.statuses.orEmpty(),
        now = checkedAt,
    ) else emptyList()
    val inventoryIssues = if (tab == TAB_SETTINGS) inventory.filter { entry ->
        entry.status == InventoryStatus.ISSUE ||
            (entry.status == InventoryStatus.BLOCKED && entry.group != InventoryGroup.BUILTIN)
    } else emptyList()
    val canRefresh = !localLoading && !sourceWorking && !checkingUpdates
    val centerActions = remember {
        listOf(
            "使用记录" to { openLocalTab(TAB_USAGE) },
            "能力诊断" to { refreshGeneration++; openLocalTab(TAB_SETTINGS) },
        )
    }
    plugin2ManagementId?.let { id ->
        val nav = io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator.current
        val back = { plugin2ManagementId = null; refreshGeneration++; Unit }
        EntryBackHandler(onBack = back)
        io.github.mangi.nexo.ui.screens.plugin2.Plugin2CenterScreen(
            onBack = back,
            onNavigate = { route -> nav?.invoke(route) },
            initialPluginId = id,
            onLaunchForgePrompt = onLaunchForgePrompt,
        )
        return
    }
    if (tab == TAB_SKILL) {
        workshopState.SaveableStateProvider("skills") {
            CapabilitySkillWorkshopScreen(
                state = skillWorkshop,
                onBack = onBack,
                aboveContent = workshopTabs,
                centerActions = centerActions,
            )
        }
        return
    }
    if (tab == TAB_PLUGIN) {
        workshopState.SaveableStateProvider("plugins") {
            val nav = io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator.current
            io.github.mangi.nexo.ui.screens.plugin2.Plugin2CenterScreen(
                onBack = onBack,
                onNavigate = { route -> nav?.invoke(route) },
                title = "扩展中心",
                aboveContent = workshopTabs,
                onLaunchForgePrompt = onLaunchForgePrompt,
                embedded = true,
                centerActions = centerActions,
            )
        }
        return
    }
    if (tab == TAB_MCP) {
        workshopState.SaveableStateProvider("mcp") {
            McpWorkshopScreen(
                onBack = onBack,
                onOpenCatalog = onOpenMcpCatalog,
                embedded = true,
                onNonMcpPreset = { id -> selectedServiceId = id; tab = TAB_CONNECTION },
                aboveContent = workshopTabs,
                centerActions = centerActions,
            )
        }
        return
    }
    if (tab == TAB_CONNECTION) {
        workshopState.SaveableStateProvider("connections") {
            ConnectorCenterScreen(
                onBack = onBack,
                onOpenA2A = onOpenA2A,
                onOpenMcp = onOpenMcp,
                onOpenRest = onOpenApiConnectors,
                workshopTabs = workshopTabs,
                onChanged = { refreshGeneration++ },
                selectedServiceId = selectedServiceId,
                onSelectedServiceHandled = { selectedServiceId = null },
                centerActions = centerActions,
            )
        }
        return
    }
    val deviceGroup = deviceInventoryName?.let { name -> InventoryGroup.entries.firstOrNull { it.name == name } }
    MiuixScaffoldPage(
        compactTitle = true,
        listState = when (tab) {
            TAB_USAGE -> usageScroll
            TAB_MARKET -> marketScroll
            TAB_SOURCES -> sourceScroll
            TAB_UPDATES -> updateScroll
            TAB_SETTINGS -> diagnosticScroll
            else -> deviceScroll
        },
        title = deviceGroup?.title ?: when (tab) {
            TAB_USAGE -> "使用记录"
            TAB_MARKET -> "查找 Skill"
            TAB_SOURCES -> "Skill 来源"
            TAB_UPDATES -> "Skill 更新"
            TAB_SETTINGS -> "能力诊断"
            else -> "能力中心"
        },
        onBack = ::closeLocalPage,
        actions = {
            if (tab != TAB_MARKET) {
                IconButton(enabled = canRefresh, onClick = {
                    if (tab == TAB_USAGE) {
                        callsRefreshKey++
                        tasksRefreshKey++
                    }
                    refreshGeneration++
                }) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = if (tab == TAB_USAGE) "刷新使用记录"
                        else stringResource(R.string.capability_center_refresh),
                    )
                }
            }
        },
    ) {
        when (tab) {
            TAB_DEVICE -> if (deviceGroup != null) {
                deviceInventoryContent(
                    entries = inventory.filter { it.group == deviceGroup },
                    group = deviceGroup, loading = localLoading,
                    available = localData?.platform != null,
                    onEntry = { selectedInventoryKey = it.key },
                    onOpenSettings = if (deviceGroup == InventoryGroup.BUILTIN) onOpenTools else onOpenLinux,
                    onRetry = { refreshGeneration++ },
                )
            }
            TAB_USAGE -> {
                if (callsState != null) abilityCallsContent(
                    state = callsState,
                    expanded = callsExpanded,
                    onToggleExpanded = { callsExpanded = !callsExpanded },
                    onSelect = { selectedCall = it },
                    onRetry = { callsRefreshKey++ },
                )
                if (tasksState != null) abilityTaskContent(
                    state = tasksState,
                    agents = localData?.a2aAgents,
                    onSelect = { selectedTask = it },
                    onOpenA2a = onOpenA2A,
                    onRetry = { tasksRefreshKey++ },
                )
            }
            TAB_SETTINGS -> {
                item("settings_permissions") {
                    SmallTitle("权限与诊断")
                    CapabilityGroup {
                        DetailListRow("权限与审批", icon = Icons.Rounded.Security,
                            tone = NexoIconTone.RISK, onClick = onOpenPermissions)
                    }
                }
                val diagnosisLoading = localLoading || mcpLoadState == McpServersLoadState.Loading
                val diagnosisIncomplete = localLoadFailed || inventoryMissing.isNotEmpty()
                if (inventoryIssues.isNotEmpty() || sourceIssues.isNotEmpty()) {
                    items(inventoryIssues.size, key = { "attention:${inventoryIssues[it].key}" }) { index ->
                        val entry = inventoryIssues[index]
                        CapabilityGroup {
                            DetailListRow(entry.title, "${entry.origin} · ${entry.summary}", Icons.Rounded.WarningAmber,
                                tone = NexoIconTone.RISK, onClick = { selectedInventoryKey = entry.key })
                        }
                    }
                    items(sourceIssues.size, key = { "source_attention:$it" }) { index ->
                        CapabilityGroup {
                            DetailListRow(sourceIssues[index].name, "最近一次搜索读取失败", Icons.Rounded.WarningAmber,
                                tone = NexoIconTone.RISK, onClick = ::openSources)
                        }
                    }
                } else if (!diagnosisLoading && !diagnosisIncomplete) item("attention_empty") {
                    CapabilityGroup {
                        DetailListRow("未发现配置问题", "仅基于已读取的配置", Icons.Rounded.CheckCircle)
                    }
                }
                if (diagnosisLoading || diagnosisIncomplete) item("attention_data_status") {
                    CapabilityGroup {
                        if (diagnosisLoading) {
                            LocalCapabilityDataStatus(true, onRetry = { refreshGeneration++ })
                        } else {
                            DetailListRow("部分检查数据不可用", (inventoryMissing + "点按重试").joinToString(" · "), Icons.Rounded.WarningAmber,
                                tone = NexoIconTone.RISK, onClick = { refreshGeneration++ })
                        }
                    }
                }
            }
            TAB_UPDATES -> {
                item("updates_automatic") {
                    CapabilityGroup {
                        SwitchPreference(title = "自动检查更新", checked = automaticUpdates,
                            onCheckedChange = { enabled ->
                                automaticUpdates = enabled
                                SkillUpdateSettingsStore.setEnabled(context.applicationContext, enabled)
                            })
                    }
                }
                item("updates_check") {
                    CapabilityGroup {
                        DetailListRow(
                            title = if (checkingUpdates) "正在检查更新" else "检查更新",
                            subtitle = when {
                                updateState?.error != null && availableUpdates.isNotEmpty() -> "检查未完成 · 显示保留结果"
                                else -> updateState?.let(::skillUpdateStatus) ?: "更新记录不可用"
                            },
                            icon = Icons.Rounded.Refresh,
                            enabled = !checkingUpdates && !localLoading,
                            onClick = ::checkUpdates,
                        )
                    }
                }
                if (!canReadUpdates) item("updates_unavailable") {
                    CapabilityGroup { LocalCapabilityDataStatus(localLoading, onRetry = { refreshGeneration++ }) }
                } else if (availableUpdates.isEmpty()) {
                    if (updateState?.checkedAt?.let { it > 0L } == true) item("updates_empty") {
                        CapabilityGroup { DetailListRow("没有已确认的待安装更新", icon = Icons.Rounded.CheckCircle) }
                    }
                } else {
                    item("updates_results_title") { SmallTitle("可更新 · ${availableUpdates.size}") }
                    availableUpdates.forEach { update ->
                        item("update:${update.key}") {
                            SkillMarketItemCard(update.marketCardState(installed = true, updateAvailable = true), AppSkillMarketChrome) { openDetails(update) }
                        }
                    }
                }
            }
            TAB_MARKET -> {
                skillMarketSearchItem(
                    state = SkillMarketSearchState(query, searching, sourceWorking, market != null, filters.activeCount),
                    chrome = AppSkillMarketChrome,
                    onQueryChange = { query = it },
                    onSearch = ::searchMarket,
                    onShowFilters = { showFilters = true },
                )
                market?.let { snapshot ->
                    val installedById = buildMap {
                        installedSkills.forEach { skill -> if (skill.installed && skill.id !in this) put(skill.id, skill) }
                    }
                    val results = projectSkillMarketResults(
                        entries = snapshot.items.map { SkillMarketEntry(it, it.key, it.sourceId, it.trust, it.tags) },
                        filters = filters,
                        canReadInstalledSkills = localData?.skills != null,
                        searchedQuery = searchedQuery,
                        sourceCount = snapshot.statuses.size,
                        failedSourceCount = snapshot.statuses.count { !it.succeeded },
                        isInstalled = { it.skillId in installedById },
                        hasUpdate = { item -> installedById[item.skillId]?.let { SkillUpdatePolicy.hasAvailableUpdate(item, it) } == true },
                    )
                    skillMarketResultItems(
                        results = results,
                        chrome = AppSkillMarketChrome,
                        sourceStatus = if (snapshot.statuses.isNotEmpty()) ({
                            val failedCount = snapshot.statuses.count { !it.succeeded }
                            CapabilityGroup {
                                CapabilityDisclosure(
                                    title = "来源状态",
                                    summary = if (failedCount > 0) "${failedCount} 个来源读取失败"
                                    else "${snapshot.statuses.size} 个来源已响应",
                                    expanded = showMarketSourceStatus,
                                    onClick = { showMarketSourceStatus = !showMarketSourceStatus },
                                )
                                if (showMarketSourceStatus) {
                                    CapabilityDivider()
                                    SourceHealthDetails(snapshot)
                                }
                            }
                        }) else null,
                        row = { item ->
                            val installed = installedById[item.skillId]
                            item.marketCardState(installed != null, installed?.let { SkillUpdatePolicy.hasAvailableUpdate(item, it) } == true)
                        },
                        onOpen = ::openDetails,
                    )
                }
            }

            TAB_SOURCES -> {
                item("sources_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (localData?.sources != null) Text(
                            text = "已启用 ${sources.count(SkillSourceDefinition::enabled)} / ${sources.size}",
                            modifier = Modifier.weight(1f),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        ) else Spacer(Modifier.weight(1f))
                        TextButton(
                            text = "添加来源",
                            enabled = canChangeSources,
                            onClick = { showAddSource = true },
                        )
                    }
                }
                item("sources_list") {
                    CapabilityGroup {
                        if (sourceWorking) AbilitySectionNote("正在保存来源…")
                        if (localData?.sources == null) {
                            LocalCapabilityDataStatus(localLoading, onRetry = { refreshGeneration++ })
                        } else if (sources.isEmpty()) {
                            CapabilityEmptyRow(
                                icon = Icons.Rounded.Source,
                                title = "没有 Skill 来源",
                                subtitle = "添加 GitHub 仓库或 Nexo Skill 目录",
                            )
                        } else {
                            sources.forEachIndexed { index, source ->
                                if (index > 0) CapabilityDivider()
                                SourceRow(
                                    source = source,
                                    status = market?.statuses?.firstOrNull { it.sourceId == source.id },
                                    enabled = canChangeSources,
                                    onToggle = { enabled ->
                                        changeSources("来源更新失败") { service.setSourceEnabled(source.id, enabled) }
                                    },
                                    onDelete = {
                                        changeSources("无法删除来源") { service.deleteSource(source.id) }
                                    },
                                )
                            }
                        }
                    }
                }
                item(key = "sources_reset") {
                    CapabilityGroup {
                        ArrowPreference(
                            title = "恢复内置来源",
                            summary = "保留自定义来源",
                            startAction = {
                                Icon(
                                    Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = MiuixTheme.colorScheme.primary,
                                )
                            },
                            enabled = canChangeSources,
                            onClick = { changeSources("无法恢复内置来源") { service.resetBuiltinSources() } },
                        )
                    }
                }
                item(key = "sources_note") {
                    CapabilityNote("GitHub 来源固定 commit 安装；无 SHA-256 包安装前需确认。")
                }
            }
        }

    }

    details?.let { current ->
        MarketDetailDialog(
            details = current,
            loading = detailLoading,
            installing = installing,
            onDismiss = {
                if (!installing) {
                    closeDetails()
                }
            },
            onInstall = { install(current.item) },
        )
    }

    pendingUnverified?.let { item ->
        WindowDialog(
            show = true,
            title = "安装未校验的 Skill？",
            summary = "来源未提供 SHA-256，无法校验发布者一致性。",
            onDismissRequest = { pendingUnverified = null },
        ) {
            MiuixDialogActions(
                confirmText = "确认安装",
                destructive = true,
                confirmEnabled = !installing,
                onCancel = { pendingUnverified = null },
                onConfirm = {
                    pendingUnverified = null
                    install(item, allowUnverified = true)
                },
            )
        }
    }

    pendingReplacement?.let { replacement ->
        WindowDialog(
            show = true,
            title = "替换现有 Skill？",
            summary = "${replacement.displayName} 已安装，替换前将备份旧版。",
            onDismissRequest = { pendingReplacement = null },
        ) {
            MiuixDialogActions(
                confirmText = "替换",
                destructive = true,
                confirmEnabled = !installing,
                onCancel = { pendingReplacement = null },
                onConfirm = {
                    pendingReplacement = null
                    install(
                        item = replacement.item,
                        replaceSkillId = replacement.skillId,
                        allowUnverified = !replacement.item.integrityVerified,
                    )
                },
            )
        }
    }

    if (showAddSource) {
        AddSourceDialog(
            working = sourceWorking,
            onDismiss = { if (!sourceWorking) showAddSource = false },
            onAdd = { type, name, location, ref, path ->
                changeSources("来源无效", onSuccess = {
                    showAddSource = false
                    notice = CapabilityNotice("来源已添加", "已启用，可在「查找 Skill」中搜索。", false)
                }) { service.addSource(type, name, location, ref, path) }
            },
        )
    }

    if (showFilters) {
        MarketFiltersDialog(
            filters = filters,
            sources = sources,
            items = market?.items.orEmpty(),
            onDismiss = { showFilters = false },
            onApply = {
                filters = it
                showFilters = false
            },
        )
    }

    selectedInventoryKey?.let { key ->
        inventory.firstOrNull { it.key == key }?.let { entry ->
            val (label, open) = ownerAction(entry)
            InventoryDetailDialog(entry, label to {
                selectedInventoryKey = null
                open()
            }, onDismiss = { selectedInventoryKey = null })
        }
    }
    selectedCall?.let { event -> AbilityCallDetailDialog(event, onDismiss = { selectedCall = null }) }
    selectedTask?.let { task ->
        val current = (tasksState as? AbilityTasksState.Loaded)?.tasks?.firstOrNull { it.localId == task.localId } ?: task
        val agentName = localData?.a2aAgents?.firstOrNull { it.id == current.agentId }?.displayName
        AbilityTaskDetailDialog(current, agentName, onDismiss = { selectedTask = null })
    }
    notice?.let { current ->
        WindowDialog(
            show = true,
            title = current.title,
            summary = current.message,
            onDismissRequest = { notice = null },
        ) {
            TextButton(
                text = "知道了",
                onClick = { notice = null },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun MarketFiltersDialog(
    filters: MarketFilters,
    sources: List<SkillSourceDefinition>,
    items: List<SkillMarketItem>,
    onDismiss: () -> Unit,
    onApply: (MarketFilters) -> Unit,
) {
    var draft by remember(filters) { mutableStateOf(filters) }
    val tags = remember(items) {
        items.flatMap(SkillMarketItem::tags)
            .groupingBy { it.trim() }
            .eachCount()
            .filterKeys(String::isNotBlank)
            .entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map(Map.Entry<String, Int>::key)
            .take(MAX_FILTER_TAGS)
    }
    WindowDialog(
        show = true,
        title = "筛选 Skill",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                FilterSectionLabel("来源")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    NexoChoiceChip(
                        text = "全部来源",
                        selected = draft.sourceId == null,
                        onClick = { draft = draft.copy(sourceId = null) },
                    )
                    sources.forEach { source ->
                        NexoChoiceChip(
                            text = compactFilterLabel(source.name, 20),
                            selected = draft.sourceId == source.id,
                            onClick = { draft = draft.copy(sourceId = source.id) },
                        )
                    }
                }
                FilterSectionLabel("信任级别")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    NexoChoiceChip(
                        text = "全部",
                        selected = draft.trust == null,
                        onClick = { draft = draft.copy(trust = null) },
                    )
                    listOf(
                        SkillSourceTrust.OFFICIAL,
                        SkillSourceTrust.CURATED,
                        SkillSourceTrust.COMMUNITY,
                        SkillSourceTrust.CUSTOM,
                    ).forEach { trust ->
                        NexoChoiceChip(
                            text = trustLabel(trust),
                            selected = draft.trust == trust,
                            onClick = { draft = draft.copy(trust = trust) },
                        )
                    }
                }
                if (tags.isNotEmpty()) {
                    FilterSectionLabel("分类与标签")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        NexoChoiceChip(
                            text = "全部分类",
                            selected = draft.tag == null,
                            onClick = { draft = draft.copy(tag = null) },
                        )
                        tags.forEach { tag ->
                            NexoChoiceChip(
                                text = compactFilterLabel(tag, 24),
                                selected = draft.tag.equals(tag, ignoreCase = true),
                                onClick = { draft = draft.copy(tag = tag) },
                            )
                        }
                    }
                }
                FilterSectionLabel("版本状态")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        VersionFilter.ALL to "全部版本",
                        VersionFilter.UPDATES to "可更新",
                        VersionFilter.NOT_INSTALLED to "未安装",
                    ).forEach { (state, label) ->
                        NexoChoiceChip(
                            text = label,
                            selected = draft.versionState == state,
                            onClick = { draft = draft.copy(versionState = state) },
                        )
                    }
                }
                if (tags.isEmpty()) {
                    CapabilityInlineWarning("当前结果没有分类标签，可先刷新来源或更换关键词。")
                }
                TextButton(
                    text = "清除全部筛选",
                    enabled = draft.activeCount > 0,
                    onClick = { draft = MarketFilters() },
                )
            }
            MiuixDialogActions(
                confirmText = if (draft.activeCount == 0) "应用" else "应用 ${draft.activeCount} 项筛选",
                onCancel = onDismiss,
                onConfirm = { onApply(draft) },
            )
        }
    }
}

@Composable
private fun FilterSectionLabel(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.body2,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun SourceHealthDetails(snapshot: SkillMarketSnapshot) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        snapshot.statuses.forEachIndexed { index, status ->
            if (index > 0) {
                Spacer(Modifier.height(1.dp).fillMaxWidth())
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (status.succeeded) {
                        Icons.Rounded.CheckCircle
                    } else {
                        Icons.Rounded.Security
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (status.succeeded) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.error
                    },
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = status.sourceName,
                        style = MiuixTheme.textStyles.body2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (status.succeeded) {
                            status.itemCount.toString() + " 个 Skill"
                        } else {
                            status.message ?: "暂时不可用"
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun SkillMarketItem.marketCardState(installed: Boolean, updateAvailable: Boolean) = SkillMarketItemState(
    displayName = displayName,
    description = description.ifBlank { skillId },
    trustLabel = trustLabel(trust),
    sourceName = sourceName,
    version = version,
    integrityVerified = integrityVerified,
    mirrorCount = archiveMirrors.size,
    installed = installed,
    updateAvailable = updateAvailable,
)

private object AppSkillMarketChrome : SkillMarketChrome {
    @Composable override fun Group(content: @Composable () -> Unit) = CapabilityGroup(content = content)
    @Composable override fun Title(text: String) = SmallTitle(text)
    @Composable override fun Note(text: String) = CapabilityNote(text)
    @Composable override fun Empty(title: String, subtitle: String) = CapabilityEmptyRow(Icons.Rounded.Search, title, subtitle)
    @Composable override fun ResultIcon(verified: Boolean) =
        PreferenceIcon(if (verified) Icons.Rounded.VerifiedUser else Icons.Rounded.AutoAwesome)

    @Composable
    override fun Query(value: String, onChange: (String) -> Unit, label: String, keyboardOptions: KeyboardOptions, modifier: Modifier) =
        TextField(value = value, onValueChange = onChange, label = label, singleLine = true,
            keyboardOptions = keyboardOptions, modifier = modifier)

    @Composable override fun Button(text: String, enabled: Boolean, onClick: () -> Unit) =
        TextButton(text = text, enabled = enabled, onClick = onClick)
}

@Composable
private fun MarketDetailDialog(
    details: SkillMarketDetails,
    loading: Boolean,
    installing: Boolean,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
) {
    val item = details.item
    val context = LocalContext.current.applicationContext
    val prerequisiteSummary by produceState<String?>(
        initialValue = null,
        key1 = item.key,
        key2 = details.dependencies,
    ) {
        value = if (details.dependencies.isEmpty()) {
            null
        } else withContext(Dispatchers.IO) {
            runCatching {
                val reports = SkillReadinessInspector.inspect(
                    details.dependencies,
                    SkillReadinessInspector.capture(context),
                )
                val blocked = reports.filter { it.status == SkillPrerequisiteStatus.BLOCKED }
                val unverified = reports.filter { it.status == SkillPrerequisiteStatus.UNVERIFIED }
                when {
                    blocked.isNotEmpty() -> "未满足：" + blocked.joinToString("、") { it.requirement }
                    unverified.isNotEmpty() -> "需要在运行前确认：" + unverified.joinToString("、") { it.requirement }
                    else -> "当前设备检查通过"
                }
            }.getOrElse { "暂时无法检查设备依赖" }
        }
    }
    WindowDialog(
        show = true,
        title = item.displayName,
        summary = trustLabel(item.trust) + " · " + item.sourceName,
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = item.description.ifBlank { "暂无简介" },
                    style = MiuixTheme.textStyles.body2,
                )
                DetailFactRow("来源", item.sourceName)
                DetailFactRow("发布者", item.publisher ?: "未提供")
                DetailFactRow("版本", item.version ?: "未声明")
                DetailFactRow(
                    "完整性",
                    if (item.integrityVerified) {
                        if (item.archiveSha256 != null) "SHA-256 校验" else "GitHub commit 固定"
                    } else {
                        "未提供 SHA-256，安装前需确认"
                    },
                )
                item.path?.let { DetailFactRow("路径", it) }
                if (item.tags.isNotEmpty()) {
                    DetailFactRow("标签", item.tags.joinToString(" · "))
                }
                if (details.dependencies.isNotEmpty()) {
                    DetailFactRow("依赖", details.dependencies.joinToString(" · "))
                    DetailFactRow("依赖状态", prerequisiteSummary ?: "正在检查")
                }
                if (details.permissions.isNotEmpty()) {
                    DetailFactRow("所需权限", details.permissions.joinToString(" · "))
                }
                if (loading) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        InfiniteProgressIndicator(size = 18.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在读取详细说明", style = MiuixTheme.textStyles.footnote1)
                    }
                }
                details.detailWarning?.let {
                    CapabilityInlineWarning(it)
                }
                details.readmeExcerpt?.takeIf(String::isNotBlank)?.let { content ->
                    Text(
                        text = "使用说明",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                    )
                    SelectionContainer {
                        Text(
                            text = content,
                            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 20.sp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                details.releaseNotes?.takeIf(String::isNotBlank)?.let {
                    Text(
                        text = "更新记录",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(it, style = MiuixTheme.textStyles.footnote1)
                }
                CapabilityInlineWarning(
                    "安装会检查 ZIP 路径、解压大小、文件数量与 SKILL.md 元数据；" +
                        "不会自动运行包内脚本。",
                )
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = if (installing) "安装中" else "安装 Skill",
                confirmEnabled = !loading && !installing,
                cancelEnabled = !installing,
                onCancel = onDismiss,
                onConfirm = onInstall,
            )
        }
    }
}

@Composable
private fun DetailFactRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.width(64.dp),
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.footnote1,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SourceRow(
    source: SkillSourceDefinition,
    status: io.github.mangi.nexo.agent.capability.SkillSourceFetchStatus?,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        SwitchPreference(
            title = source.name,
            summary = buildString {
                append(when (source.type) {
                    SkillSourceType.GITHUB_REPOSITORY -> "GitHub"
                    SkillSourceType.GITLAB_REPOSITORY -> "GitLab"
                    SkillSourceType.GITEE_REPOSITORY -> "Gitee"
                    else -> "HTTPS 目录"
                })
                append(" · ")
                append(source.location)
                if (status != null) {
                    append("\n")
                    append(
                        if (status.succeeded) {
                            "最近更新：" + status.itemCount + " 个 Skill"
                        } else {
                            status.message ?: "最近更新失败"
                        },
                    )
                }
            },
            checked = source.enabled,
            enabled = enabled,
            onCheckedChange = onToggle,
            startAction = {
                PreferenceIcon(
                    if (source.type in setOf(SkillSourceType.GITHUB_REPOSITORY, SkillSourceType.GITLAB_REPOSITORY, SkillSourceType.GITEE_REPOSITORY)) {
                        Icons.Rounded.Public
                    } else {
                        Icons.Rounded.Source
                    },
                )
            },
            endActions = {
                if (!source.builtIn) {
                    IconButton(enabled = enabled, onClick = onDelete) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = capabilitySourceDeleteDescription(
                                deleteLabel = stringResource(R.string.action_delete),
                                sourceName = source.name,
                            ),
                            tint = MiuixTheme.colorScheme.error,
                        )
                    }
                }
            },
        )
    }
}

internal fun capabilitySourceDeleteDescription(deleteLabel: String, sourceName: String): String =
    "$deleteLabel $sourceName"

@Composable
private fun AddSourceDialog(
    working: Boolean,
    onDismiss: () -> Unit,
    onAdd: (String, String, String, String?, String?) -> Unit,
) {
    var typeIndex by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var location by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    val type = when (typeIndex) { 0 -> SkillSourceType.GITHUB_REPOSITORY; 1 -> SkillSourceType.GITLAB_REPOSITORY; 2 -> SkillSourceType.GITEE_REPOSITORY; else -> SkillSourceType.HTTP_CATALOG }
    WindowDialog(
        show = true,
        title = "添加 Skill 来源",
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            NexoSettingsTabs(
                tabs = listOf("GitHub", "GitLab", "Gitee", "HTTPS 目录"),
                selectedTab = typeIndex,
                onTabSelected = { typeIndex = it },
                modifier = Modifier.padding(bottom = 14.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextField(
                    value = name,
                    onValueChange = { name = it.take(80) },
                    label = "显示名称",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = location,
                    onValueChange = { location = it.take(2_048) },
                    label = if (typeIndex == 3) "目录地址" else "仓库地址",
                    supportingText = when (typeIndex) { 0 -> "owner/repository 或 GitHub URL"; 1 -> "group/project 或 GitLab URL"; 2 -> "owner/project 或 Gitee URL"; else -> "HTTPS 目录 JSON 地址" },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (typeIndex in 0..2) {
                    TextField(
                        value = ref,
                        onValueChange = { ref = it.take(200) },
                        label = "版本引用（可选）",
                        supportingText = "分支、标签或 commit",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextField(
                        value = path,
                        onValueChange = { path = it.take(1_000) },
                        label = "仓库内路径（可选）",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                CapabilityInlineWarning(
                    when (typeIndex) {
                        0 -> "仅支持公共 github.com 仓库。搜索时解析并固定 commit，安装不会跟随分支变化。"
                        1 -> "仅支持公共 gitlab.com 仓库。搜索时解析并固定 commit，安装不会跟随分支变化。"
                        2 -> "仅支持公共 gitee.com 仓库。搜索时解析并固定 commit，安装不会跟随分支变化。"
                        else -> "目录必须使用 HTTPS，且需声明 schema=${io.github.mangi.nexo.agent.capability.SkillCatalogParser.SCHEMA}；建议为每个包提供 SHA-256。"
                    },
                )
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = "添加来源",
                cancelEnabled = !working,
                confirmEnabled = !working && name.isNotBlank() && location.isNotBlank(),
                onCancel = onDismiss,
                onConfirm = {
                    onAdd(
                        type,
                        name,
                        location,
                        ref.takeIf(String::isNotBlank),
                        path.takeIf(String::isNotBlank),
                    )
                },
            )
        }
    }
}

private data class CapabilityNotice(
    val title: String,
    val message: String,
    val isError: Boolean,
)

private data class PendingCapabilityReplacement(
    val item: SkillMarketItem,
    val skillId: String,
    val displayName: String,
)

private fun compactFilterLabel(value: String, maxLength: Int): String =
    value.trim().let { if (it.length <= maxLength) it else it.take(maxLength - 1) + "…" }

private fun trustLabel(trust: String): String = when (trust) {
    SkillSourceTrust.OFFICIAL -> "官方"
    SkillSourceTrust.CURATED -> "精选"
    SkillSourceTrust.COMMUNITY -> "社区"
    else -> "自定义"
}

private fun safeMessage(failure: Throwable): String = failure.message
    ?.lineSequence()
    ?.firstOrNull()
    ?.trim()
    ?.take(300)
    .orEmpty()
    .ifBlank { "未知错误，请稍后重试" }

private fun skillUpdateStatus(state: SkillUpdateState): String = when {
    state.error != null -> "上次检查未完成，可重试"
    state.checkedAt <= 0L -> "尚无检查记录"
    state.failedSourceCount > 0 -> "上次检查有 ${state.failedSourceCount} 个来源失败"
    state.updates.isEmpty() -> "上次检查：${formatCapabilityDateTime(state.checkedAt)} · 未发现更新"
    else -> "上次检查：${formatCapabilityDateTime(state.checkedAt)}"
}

private fun formatCapabilityDateTime(timestamp: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.getDefault()).format(Date(timestamp))

private const val MAX_FILTER_TAGS = 16
