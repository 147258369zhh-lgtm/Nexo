package io.github.mangi.nexo.ui.screens.terminal

import android.content.Context
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon
import io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager
import io.github.mangi.nexo.agent.network.TailscaleConnectionState
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import android.os.SystemClock
import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.terminal.*
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.ui.app.*
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.navigation.AppRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import kotlinx.coroutines.job

private const val BASE = "base"
private const val TOOLS = "tools"
private const val APK_ANALYSIS = "apk_analysis"
private const val REPAIR_SELINUX = "repair_selinux"

@Composable
internal fun LinuxEnvironmentScreen(context: Context, onNavigate: (AppRoute) -> Unit, onBack: () -> Unit) {
    val appContext = context.applicationContext
    val capabilities = rememberDeviceCapabilities()
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val coroutineScope = rememberCoroutineScope()
    var screenActive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { screenActive = false } }
    var selectionRetry by remember { mutableIntStateOf(0) }
    var selectionError by remember { mutableStateOf<String?>(null) }
    val selection by produceState<LinuxExecutionSelection?>(initialValue = null, key1 = appContext, key2 = selectionRetry) {
        selectionError = null
        try {
            value = withContext(Dispatchers.IO) { LinuxEnvironmentSettingsRepository.executionSelection(appContext) }
            LinuxEnvironmentSettingsRepository.selectedFlow(appContext).flowOn(Dispatchers.IO).collectLatest { distribution ->
                LinuxEnvironmentSettingsRepository.backendFlow(appContext, distribution).flowOn(Dispatchers.IO).collect { selectedBackend ->
                    value = LinuxExecutionSelection(distribution, selectedBackend)
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { selectionError = context.getString(R.string.linux_toolbox_check_failed) }
    }
    val selectedInstance = selection
    if (selectedInstance == null) {
        MiuixScaffoldPage(title = "系统与环境", onBack = onBack) {
            item(key = "loading-selection") {
                LinuxToolboxCard(stringResource(R.string.linux_toolbox_title), selectionError ?: stringResource(R.string.linux_toolbox_checking), NexoIcons.Terminal, busy = selectionError == null) {
                    if (selectionError != null) NexoCompactAction(stringResource(R.string.linux_toolbox_refresh), { selectionRetry++ })
                }
            }
        }
        return
    }
    val selectedDistribution = selectedInstance.distribution
    val backend = selectedInstance.backend
    val requiresRoot = backend == LinuxExecutionBackend.CHROOT && !capabilities.root.isGranted
    val ubuntuInstaller = remember(appContext, backend) { UbuntuEnvironmentInstaller(appContext, backend = backend) }
    val apkAnalysisInstaller = remember(appContext, selectedDistribution, backend) { LinuxApkAnalysisInstaller(appContext, selectedDistribution, backend = backend) }
    val profiles = remember(selectedDistribution, backend) {
        ((LinuxPackageProfiles.ALL + LinuxPlaywrightProfile.profile).filter { it.specs.containsKey(selectedDistribution) } +
            listOfNotNull(LinuxFridaClientProbe.profile(backend).takeIf { LinuxFridaClientProbe.supports(selectedDistribution) }))
    }
    val profileInstallers = remember(appContext, selectedDistribution, backend) {
        profiles.associate { it.id to LinuxPackageProfileInstaller(appContext, selectedDistribution, it, backend = backend) }
    }
    // No file traversal or command probe runs during composition. A single background batch refreshes this instance.
    var debianStatus by remember(ubuntuInstaller) { mutableStateOf<UbuntuEnvironmentStatus?>(null) }
    var profileStatuses by remember(selectedDistribution, backend) { mutableStateOf<Map<String, LinuxPackageProfileStatus>>(emptyMap()) }
    var failedChecks by remember(selectedDistribution, backend) { mutableStateOf<Set<String>>(emptySet()) }
    var apkAnalysisMarker by remember(selectedDistribution, backend) { mutableStateOf(false) }
    var apkAnalysisReady by remember(selectedDistribution, backend) { mutableStateOf(false) }
    var refreshing by remember(selectedDistribution, backend) { mutableStateOf(false) }
    var cacheRevision by remember(selectedDistribution, backend) { mutableIntStateOf(0) }
    var installedMarkers by remember(selectedDistribution, backend) { mutableStateOf<Set<String>>(emptySet()) }
    var visibleProbeJob by remember { mutableStateOf<Job?>(null) }
    val currentInstance = rememberUpdatedState(LinuxExecutionSelection(selectedDistribution, backend))
    var busyTarget by remember { mutableStateOf<String?>(null) }
    var debianProgress by remember { mutableStateOf<DebianInstallProgress?>(null) }
    var profileProgressSummary by remember { mutableStateOf<String?>(null) }
    var profileResults by remember(selectedDistribution, backend) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var apkAnalysisProgress by remember { mutableStateOf<ApkAnalysisInstallProgress?>(null) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    var selinuxRepairRecommended by remember(selectedDistribution, backend) { mutableStateOf(false) }
    val sharedRootfsDir = remember(appContext) { LinuxEnvironmentPaths.sharedUbuntuRootfsDir(appContext) }
    val workspaceDirPath = remember(appContext) {
        TerminalRuntime.userWorkspacePath.ifBlank { TerminalPrivateStorage.workspace(appContext.filesDir).absolutePath }
    }
    val progressGate = remember { LinuxToolboxProgressGate() }
    val selectedBaseReady = debianStatus?.state?.let { it != DebianEnvironmentState.NOT_INSTALLED } == true
    val selectedToolsReady = debianStatus?.state == DebianEnvironmentState.READY
    val checked = debianStatus != null
    val idle = busyTarget == null

    suspend fun refreshStatus() {
        val instance = LinuxExecutionSelection(selectedDistribution, backend)
        refreshing = true
        try {
            val snapshot = withContext(Dispatchers.IO) {
                LinuxToolboxStatusSnapshot(
                    debian = ubuntuInstaller.status(),
                    apkAnalysisMarker = apkAnalysisInstaller.hasInstallationMarker(),
                    profiles = profileInstallers.mapValues { (_, value) -> value.cachedStatus() },
                    installed = profileInstallers.filterValues { it.hasInstallationMarker() }.keys.toSet(),
                    selinuxRepairRecommended = UbuntuEnvironmentInstaller.needsSharedRootfsSelinuxRepair(sharedRootfsDir),
                )
            }
            currentCoroutineContext().ensureActive()
            if (currentInstance.value != instance) return
            Snapshot.withMutableSnapshot {
                debianStatus = snapshot.debian
                apkAnalysisMarker = snapshot.apkAnalysisMarker
                apkAnalysisReady = false
                profileStatuses = snapshot.profiles
                installedMarkers = snapshot.installed
                selinuxRepairRecommended = snapshot.selinuxRepairRecommended
                failedChecks = emptySet()
                cacheRevision++
            }
        } finally { refreshing = false }
    }
    LaunchedEffect(selectedDistribution, backend, capabilities.root.isGranted) {
        try { refreshStatus() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { resultMessage = context.getString(R.string.linux_toolbox_check_failed) }
    }

    fun launchInstallation(target: String, block: suspend () -> Unit) {
        if (busyTarget != null || requiresRoot || refreshing) return
        progressGate.reset()
        visibleProbeJob?.cancel()
        busyTarget = target
        resultMessage = null
        val operationInstance = LinuxExecutionSelection(selectedDistribution, backend)
        val operation: suspend () -> Unit = {
            try {
                block()
                if (screenActive && currentInstance.value == operationInstance) refreshStatus()
            }
            catch (cancelled: CancellationException) {
                if (screenActive && currentInstance.value == operationInstance) withContext(NonCancellable) {
                    try { refreshStatus() } catch (_: Exception) { }
                    resultMessage = context.getString(R.string.linux_toolbox_operation_cancelled)
                    profileResults = profileResults + (target to resultMessage.orEmpty())
                }
                throw cancelled
            }
            catch (error: Exception) {
                if (screenActive && currentInstance.value == operationInstance) {
                    resultMessage = context.getString(R.string.linux_toolbox_operation_failed) +
                        linuxPackageDiagnosticText(error.message.orEmpty(), 400).takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                    profileResults = profileResults + (target to resultMessage.orEmpty())
                    try { refreshStatus() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
                }
            }
            finally { debianProgress = null; profileProgressSummary = null; apkAnalysisProgress = null; busyTarget = null }
        }
        if (backend == LinuxExecutionBackend.PROOT) {
            requestExecutionNotifications()
            coroutineScope.launchForegroundExecution(context = appContext, onUnavailable = {
                // Android 17+ 可能在部分状态拒绝前台服务，降级为前台协程继续安装，避免直接报“操作已取消”或中断。
                coroutineScope.launch { operation() }
            }, block = operation)
        } else coroutineScope.launch { operation() }
    }
    fun installBase(upgrade: Boolean = false) = launchInstallation(BASE) {
        val callback: suspend (DebianInstallProgress) -> Unit = { withContext(Dispatchers.Main.immediate) {
            if (progressGate.accept(it.stage, it.downloadedBytes)) debianProgress = it
        } }
        resultMessage = (if (upgrade) ubuntuInstaller.upgradeBase(callback) else ubuntuInstaller.installBase(callback)).toMessage(context)
    }
    fun installTools() = launchInstallation(TOOLS) {
        resultMessage = ubuntuInstaller.installTools { withContext(Dispatchers.Main.immediate) {
            if (progressGate.accept(it.stage, it.downloadedBytes)) debianProgress = it
        } }.toMessage(context)
    }
    fun installProfile(profile: LinuxPackageProfile, maintain: Boolean) = launchInstallation(profile.id) {
        val title = profile.resolveToolboxTitle(context)
        val result = profileInstallers.getValue(profile.id).install(force = maintain, repair = maintain) {
            withContext(Dispatchers.Main.immediate) {
                val step = Triple(it.stage, it.profileId, it.detail?.takeIf { _ -> it.totalBytes > 0 })
                if (progressGate.accept(step, it.downloadedBytes)) {
                    profileProgressSummary = it.summary(context, title, retrying = progressGate.retrying)
                }
            }
        }
        val message = result.toMessage(context, title)
        profileResults = profileResults + (profile.id to message)
    }
    fun switchBackend(targetBackend: LinuxExecutionBackend) {
        if (busyTarget != null || refreshing) return
        if (targetBackend == LinuxExecutionBackend.CHROOT && !capabilities.root.isGranted) return
        progressGate.reset()
        visibleProbeJob?.cancel()
        busyTarget = "switch"
        resultMessage = null
        profileProgressSummary = "正在切换并校验运行环境…"
        val targetDistribution = selectedDistribution
        val operation: suspend () -> Unit = {
            try {
                val switched = LinuxBackendSwitchManager.switchAndPrepare(
                    context = appContext,
                    distribution = targetDistribution,
                    targetBackend = targetBackend,
                ) { hint ->
                    withContext(Dispatchers.Main.immediate) {
                        profileProgressSummary = hint
                    }
                }
                if (screenActive) {
                    resultMessage = when (switched) {
                        is LinuxBackendSwitchResult.Switched -> switched.summary
                        is LinuxBackendSwitchResult.Failed -> switched.reason
                    }
                    refreshStatus()
                }
            } catch (cancelled: CancellationException) {
                if (screenActive) withContext(NonCancellable) {
                    try { refreshStatus() } catch (_: Exception) { }
                    resultMessage = context.getString(R.string.linux_toolbox_operation_cancelled)
                }
                throw cancelled
            } catch (error: Exception) {
                if (screenActive) {
                    resultMessage = context.getString(R.string.linux_toolbox_operation_failed) +
                        linuxPackageDiagnosticText(error.message.orEmpty(), 400).takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                    try { refreshStatus() } catch (_: Exception) { }
                }
            } finally {
                profileProgressSummary = null
                busyTarget = null
            }
        }
        if (targetBackend == LinuxExecutionBackend.PROOT) {
            requestExecutionNotifications()
            coroutineScope.launchForegroundExecution(context = appContext, onUnavailable = {
                coroutineScope.launch { operation() }
            }, block = operation)
        } else {
            coroutineScope.launch { operation() }
        }
    }
    fun repairOwnershipAndSelinux() {
        if (busyTarget != null || refreshing) return
        if (!capabilities.root.isGranted) {
            resultMessage = "需要 Root 授权"
            return
        }
        visibleProbeJob?.cancel()
        busyTarget = REPAIR_SELINUX
        resultMessage = null
        profileProgressSummary = "正在修复权限与 SELinux 标签…"
        coroutineScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(appContext, sharedRootfsDir)
                    LinuxOfflinePackageStore.restoreWorkspaceOwnership(appContext, workspaceDirPath)
                }
                if (screenActive) {
                    refreshStatus()
                    resultMessage = "权限与 SELinux 标签已修复"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (screenActive) {
                    resultMessage = context.getString(R.string.linux_toolbox_operation_failed) +
                        linuxPackageDiagnosticText(error.message.orEmpty(), 400).takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                }
            } finally {
                profileProgressSummary = null
                busyTarget = null
            }
        }
    }
    var category by rememberSaveable { mutableIntStateOf(0) }
    var toolCategory by rememberSaveable { mutableIntStateOf(0) }
    // Only an installed capability in the visible category starts a guest probe. Uninstalled packages use the cache.
    LaunchedEffect(selectedDistribution, backend, category, toolCategory, cacheRevision, requiresRoot, busyTarget, refreshing) {
        if (category != 1 || requiresRoot || busyTarget != null || refreshing || !selectedToolsReady) return@LaunchedEffect
        val instance = LinuxExecutionSelection(selectedDistribution, backend)
        val probeJob = currentCoroutineContext().job
        visibleProbeJob = probeJob
        try {
            if (toolCategory == 0 && apkAnalysisMarker) {
                try {
                    val measured = apkAnalysisInstaller.status()
                    currentCoroutineContext().ensureActive()
                    if (currentInstance.value != instance) return@LaunchedEffect
                    apkAnalysisReady = measured.ready
                    failedChecks = if (measured.ready) failedChecks - APK_ANALYSIS else failedChecks + APK_ANALYSIS
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { if (currentInstance.value == instance) failedChecks = failedChecks + APK_ANALYSIS }
            }
            for (profile in profiles.filter { it.toolboxCategory() == toolCategory &&
                    (it.id in installedMarkers || it.id == LinuxFridaClientProbe.PROFILE_ID) }) {
                try {
                    val measured = withContext(Dispatchers.IO) { profileInstallers.getValue(profile.id).status() }
                    currentCoroutineContext().ensureActive()
                    if (currentInstance.value != instance) return@LaunchedEffect
                    profileStatuses = profileStatuses + (profile.id to measured)
                    failedChecks = failedChecks - profile.id
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { if (currentInstance.value == instance) failedChecks = failedChecks + profile.id }
            }
        } finally {
            if (visibleProbeJob == probeJob) visibleProbeJob = null
        }
    }
    val overviewScroll = rememberLazyListState()
    val toolsScroll = rememberLazyListState()
    val workScroll = rememberLazyListState()
    val activeProgress = when (busyTarget) {
        BASE, TOOLS -> debianProgress?.summary(context, progressGate.retrying)
        APK_ANALYSIS -> apkAnalysisProgress?.summary(context, progressGate.retrying)
        else -> profileProgressSummary
    }
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    MiuixScaffoldPage(listState = listOf(overviewScroll, toolsScroll, workScroll)[category], aboveContent = {
        NexoSegmentedTabs(listOf(stringResource(R.string.linux_toolbox_overview), stringResource(R.string.linux_toolbox_tools), stringResource(R.string.linux_toolbox_work)), category, { category = it }, Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp))
    }, title = "系统与环境", onBack = onBack) {
        item(key = "instance") {
            LinuxToolboxCard(title = listOfNotNull(selectedDistribution.displayName(), debianStatus?.version).joinToString(" "),
                summary = backend.displayName() + " · " + stringResource(if (backend == LinuxExecutionBackend.CHROOT) R.string.linux_toolbox_root_identity else R.string.linux_toolbox_normal_identity),
                icon = NexoIcons.Terminal, busy = !idle || refreshing,
                status = when {
                    requiresRoot -> stringResource(R.string.capability_linux_root_lost)
                    busyTarget != null -> (activeProgress.takeIf { category != 1 || busyTarget == BASE || busyTarget == TOOLS }) ?: stringResource(R.string.linux_installing)
                    !checked -> stringResource(R.string.linux_toolbox_checking)
                    selectedToolsReady -> stringResource(R.string.linux_environment_tools_ready)
                    selectedBaseReady -> stringResource(R.string.linux_environment_base_ready)
                    else -> stringResource(R.string.linux_not_installed)
                }) {
                if (requiresRoot) NexoCompactAction(stringResource(R.string.capability_enhancements), { onNavigate(AppRoute.SystemEnhance) }, enabled = idle)
                else if (!selectedToolsReady) NexoCompactAction(stringResource(if (selectedBaseReady) R.string.linux_install_base_tools else R.string.linux_install_base), { if (selectedBaseReady) installTools() else installBase() }, enabled = idle && checked && !refreshing)
                else NexoCompactAction(stringResource(R.string.linux_toolbox_upgrade_system), { installBase(true) }, enabled = idle && !refreshing)
                NexoCompactAction(stringResource(R.string.linux_toolbox_refresh), { coroutineScope.launch {
                    try { refreshStatus() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { resultMessage = context.getString(R.string.linux_toolbox_check_failed) }
                } }, enabled = idle && !refreshing)
            }
        }
        resultMessage?.let { message -> item(key = "result") { Text(message, modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 8.dp)) } }
        if (category == 0) {
            item(key = "quick-actions") { LinuxToolboxQuickActions(stringResource(R.string.linux_toolbox_terminal), stringResource(R.string.linux_files_entry_title), selectedBaseReady && idle && !requiresRoot,
                { onNavigate(AppRoute.Terminal) }, { onNavigate(AppRoute.LinuxFiles(selectedDistribution.wireName)) }) }
            item(key = "runtime_overview") {
                val snapshot by remember(appContext) {
                    NexoGlobalTailscaleManager.get(appContext).snapshot
                }.collectAsStateWithLifecycle()
                val running by produceState<Boolean?>(null, cacheRevision) {
                    value = EmbeddedMagpieDaemon.health()
                }
                val proxy = buildList {
                    if (NexoNetworkProxyProvider.socksProxy() != null) add("SOCKS5")
                    if (NexoNetworkProxyProvider.httpProxy() != null) add("HTTP")
                }.joinToString(" / ").ifEmpty { "未启用" }
                val network = when (snapshot.state) {
                    TailscaleConnectionState.CONNECTED -> "已连接"
                    TailscaleConnectionState.SYSTEM_FALLBACK -> "系统接管"
                    TailscaleConnectionState.NEEDS_LOGIN -> "待登录"
                    TailscaleConnectionState.STARTING -> "启动中"
                    TailscaleConnectionState.ERROR -> "连接异常"
                    TailscaleConnectionState.STOPPED -> "未连接"
                }
                NexoSettingsGroup {
                    NexoSettingsArrowPreference(
                        title = "喜鹊 Go 守护进程",
                        summary = when (running) {
                            true -> "当前进程运行中"
                            false -> "当前进程按需待命"
                            null -> "检查中…"
                        },
                        onClick = { onNavigate(AppRoute.MagpieAccounts) },
                    )
                    NexoSettingsArrowPreference(title = "网络代理与 Tailscale",
                        summary = "代理 $proxy · Tailscale $network",
                        onClick = { onNavigate(AppRoute.TailscaleNetwork) })
                }
            }
            item(key = "shared-ubuntu-base") {
                UbuntuSharedBaseCard(
                    backend = backend,
                    rootfsPath = sharedRootfsDir.absolutePath,
                    workspacePath = workspaceDirPath,
                    baseReady = selectedBaseReady,
                    rootGranted = capabilities.root.isGranted,
                    selinuxRepairRecommended = selinuxRepairRecommended,
                    busy = !idle || refreshing,
                    repairing = busyTarget == REPAIR_SELINUX,
                    onSwitchBackend = ::switchBackend,
                    onRepairOwnership = ::repairOwnershipAndSelinux,
                )
            }
            item(key = "remote-dev-quick") {
                RemoteDevQuickCard(
                    context = appContext,
                    ubuntuReady = selectedBaseReady && !requiresRoot,
                    externalBusy = !idle || refreshing,
                )
            }
            if (!capabilities.root.isGranted) item(key = "root-permission") {
                NexoSettingsCard(Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp)) {
                    DetailListRow(stringResource(R.string.capability_enhancements), "需要 Root", NexoIcons.Security, enabled = idle, tone = NexoIconTone.RISK, onClick = { onNavigate(AppRoute.SystemEnhance) })
                }
            }
            item(key = "tool-shortcut") { NexoSettingsCard(Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp)) { DetailListRow(stringResource(R.string.linux_toolbox_tools), null, NexoIcons.Build, tone = NexoIconTone.TOOL, onClick = { category = 1 }) } }
            item(key = "sources") { LinuxSourceSettingsRow(appContext) }
            item(key = "limits") { LinuxResourceSettingsRow(appContext) }
        }
        if (category == 1) {
            item(key = "tool-categories") {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = pageHorizontal, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(R.string.linux_toolbox_development, R.string.linux_toolbox_documents, R.string.linux_toolbox_data, R.string.linux_toolbox_services, R.string.linux_toolbox_network_security, R.string.linux_toolbox_utilities).forEachIndexed { index, res ->
                        NexoCompactAction(stringResource(res), { toolCategory = index }, selected = toolCategory == index)
                    }
                }
            }
            if (!selectedToolsReady) item(key = "setup-note") { Text(stringResource(R.string.settings_linux_extensions_require_setup), modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 8.dp)) }
            profiles.filter { it.toolboxCategory() == toolCategory }.forEach { profile -> item(key = profile.id) {
                val measured = profileStatuses[profile.id]
                val ready = measured?.ready == true
                val isBusy = busyTarget == profile.id
                val title = profile.toolboxTitleRes()?.let { stringResource(it) } ?: profile.displayName.ifBlank { profile.id }
                LinuxToolboxCapabilityCard(title, when (toolCategory) { 0 -> NexoIcons.Code; 1 -> NexoIcons.Description; 2 -> NexoIcons.Storage; 4 -> NexoIcons.Security; 5 -> NexoIcons.Build; else -> NexoIcons.Cloud },
                    busy = isBusy, tone = when (toolCategory) { 0 -> NexoIconTone.AUTOMATION; 1 -> NexoIconTone.MEMORY; 2 -> NexoIconTone.DATA; 4 -> NexoIconTone.RISK; 5 -> NexoIconTone.TOOL; else -> NexoIconTone.SYSTEM },
                    status = when {
                        isBusy -> profileProgressSummary ?: stringResource(R.string.linux_installing)
                        profileResults[profile.id] != null -> profileResults[profile.id]
                        !selectedToolsReady -> stringResource(R.string.linux_base_required)
                        requiresRoot -> stringResource(R.string.capability_linux_root_lost)
                        profile.id in failedChecks -> stringResource(R.string.linux_toolbox_check_failed)
                        measured == null -> stringResource(R.string.linux_toolbox_checking)
                        ready -> stringResource(R.string.linux_toolbox_version, measured.installedVersion.toolboxVersion(context))
                        measured.installedVersion != null -> stringResource(R.string.linux_toolbox_repair_needed, measured.installedVersion.toolboxVersion(context))
                        else -> stringResource(R.string.linux_not_installed)
                    }) {
                    val canInstall = idle && !refreshing && selectedToolsReady && !requiresRoot
                    val maintain = ready || measured?.installedVersion != null || profile.id in installedMarkers
                    NexoCompactAction(
                        stringResource(if (maintain) R.string.linux_toolbox_maintain else R.string.linux_install),
                        { installProfile(profile, maintain) }, enabled = canInstall, horizontalPadding = 8.dp,
                    )
                }
            } }
            if (toolCategory == 0) item(key = APK_ANALYSIS) {
                LinuxToolboxCapabilityCard(stringResource(R.string.ui_apk_analysis_95ad17), NexoIcons.Android,
                    status = when {
                        busyTarget == APK_ANALYSIS -> apkAnalysisProgress?.summary(context, progressGate.retrying) ?: stringResource(R.string.linux_installing)
                        profileResults[APK_ANALYSIS] != null -> profileResults[APK_ANALYSIS]
                        !selectedToolsReady -> stringResource(R.string.linux_base_required)
                        requiresRoot -> stringResource(R.string.capability_linux_root_lost)
                        apkAnalysisReady -> stringResource(R.string.linux_apk_tools_ready)
                        APK_ANALYSIS in failedChecks -> stringResource(R.string.linux_toolbox_check_failed)
                        apkAnalysisMarker || refreshing -> stringResource(R.string.linux_toolbox_checking)
                        else -> stringResource(R.string.linux_not_installed)
                    }, busy = busyTarget == APK_ANALYSIS) {
                    NexoCompactAction(stringResource(if (apkAnalysisMarker) R.string.linux_toolbox_maintain else R.string.linux_install), { launchInstallation(APK_ANALYSIS) {
                        val result = apkAnalysisInstaller.install(force = apkAnalysisMarker) {
                            withContext(Dispatchers.Main.immediate) {
                                if (progressGate.accept(it.stage to it.artifactName, it.downloadedBytes)) apkAnalysisProgress = it
                            }
                        }
                        val message = result.toMessage(context)
                        profileResults = profileResults + (APK_ANALYSIS to message)
                    } }, enabled = idle && !refreshing && selectedToolsReady && !requiresRoot, horizontalPadding = 8.dp)
                }
            }
        }
        if (category == 2) {
            item(key = "files") {
                NexoSettingsCard(Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp)) {
                    DetailListRow(stringResource(R.string.capability_workspace), null, NexoIcons.FolderOpen, tone = NexoIconTone.MEMORY, onClick = { onNavigate(AppRoute.Workspace) })
                    DetailListRow(stringResource(R.string.shared_folders_entry_title), null, NexoIcons.FolderShared, enabled = selectedBaseReady && idle, tone = NexoIconTone.TOOL, onClick = { onNavigate(AppRoute.SharedFolders) })
                    DetailListRow(stringResource(R.string.linux_files_entry_title), null, NexoIcons.Folder, enabled = selectedBaseReady && idle && !requiresRoot, tone = NexoIconTone.SYSTEM, onClick = { onNavigate(AppRoute.LinuxFiles(selectedDistribution.wireName)) })
                    DetailListRow(stringResource(R.string.linux_toolbox_terminal), null, NexoIcons.Terminal, enabled = selectedBaseReady && idle && !requiresRoot, tone = NexoIconTone.AUTOMATION, onClick = { onNavigate(AppRoute.Terminal) })
                }
            }
        }
    }
}


private data class LinuxToolboxStatusSnapshot(
    val debian: DebianEnvironmentStatus?,
    val apkAnalysisMarker: Boolean,
    val profiles: Map<String, LinuxPackageProfileStatus>,
    val installed: Set<String>,
    val selinuxRepairRecommended: Boolean = false,
)

// Only the current artifact owns its counters. A decreasing counter is a new attempt, not lost progress.
internal class LinuxToolboxProgressGate(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private var stage: Any? = null
    private var lastBytes = 0L
    private var lastUpdate = 0L
    var retrying = false
        private set

    fun reset() {
        stage = null
        lastBytes = 0L
        lastUpdate = 0L
        retrying = false
    }

    fun accept(key: Any, bytes: Long): Boolean {
        val now = clock()
        val differentStep = key != stage
        val restart = !differentStep && bytes > 0L && bytes < lastBytes
        if (differentStep || restart || now - lastUpdate >= 350L) {
            stage = key
            lastBytes = bytes
            lastUpdate = now
            retrying = restart
            return true
        }
        return false
    }
}

private fun Long.toReadableSize(context: Context): String = Formatter.formatShortFileSize(context, this)

private fun DebianInstallProgress.summary(context: Context, retrying: Boolean): String {
    if (retrying) return context.getString(R.string.linux_toolbox_retrying_download)
    val stageName = stage.displayName(context)
    if (stage != DebianInstallStage.DOWNLOADING || totalBytes <= 0L) return stageName
    val percent = (downloadedBytes * 100L / totalBytes).coerceIn(0L, 100L)
    return context.getString(R.string.linux_progress_percent, stageName, percent)
}

private fun PackageProfileInstallProgress.summary(context: Context, profileTitle: String, retrying: Boolean = false): String {
    val actualTitle = profileId?.let { id -> (LinuxPackageProfiles.ALL + LinuxPlaywrightProfile.profile).firstOrNull { it.id == id } }
        ?.resolveToolboxTitle(context) ?: profileTitle
    val stageText = when (stage) {
        PackageProfileInstallStage.WAITING -> context.getString(R.string.linux_profile_stage_waiting)
        PackageProfileInstallStage.CHECKING -> context.getString(R.string.linux_profile_stage_checking)
        PackageProfileInstallStage.DOWNLOADING -> if (retrying) {
            context.getString(R.string.linux_toolbox_retrying_download)
        } else if (totalBytes > 0L && downloadedBytes > 0) {
            context.getString(
                R.string.linux_profile_stage_downloading_percent,
                actualTitle,
                (downloadedBytes * 100L / totalBytes).coerceIn(0L, 100L),
            )
        } else {
            context.getString(R.string.linux_profile_stage_downloading, actualTitle)
        }
        PackageProfileInstallStage.CHECKSUM -> context.getString(R.string.linux_profile_stage_checksum, actualTitle)
        PackageProfileInstallStage.INSTALLING ->
            context.getString(R.string.linux_profile_stage_installing, actualTitle)
        PackageProfileInstallStage.VERIFYING -> context.getString(R.string.linux_profile_stage_verifying, actualTitle)
        PackageProfileInstallStage.COMPLETE -> context.getString(R.string.linux_profile_stage_complete)
    }
    return stageText
}

private fun ApkAnalysisInstallProgress.summary(context: Context, retrying: Boolean): String {
    if (retrying) return context.getString(R.string.linux_toolbox_retrying_download)
    val stageName = stage.displayName(context)
    if (stage != ApkAnalysisInstallStage.DOWNLOADING || totalBytes <= 0L) {
        return stageName
    }
    val percent = (downloadedBytes * 100L / totalBytes).coerceIn(0L, 100L)
    val name = when (artifactName) {
        "jadx" -> "JADX"
        "apktool" -> "Apktool"
        "smali" -> "smali"
        "baksmali" -> "baksmali"
        else -> context.getString(R.string.linux_tool)
    }
    return context.getString(R.string.linux_tool_progress_percent, stageName, name, percent)
}

private fun DebianInstallResult.toMessage(context: Context): String = when (this) {
    DebianInstallResult.AlreadyReady -> context.getString(R.string.linux_ubuntu_already_ready)
    is DebianInstallResult.BaseInstalled -> context.getString(R.string.linux_ubuntu_base_install_complete, version)
    is DebianInstallResult.ToolsInstalled -> context.getString(R.string.linux_ubuntu_install_complete, version)
    DebianInstallResult.BaseNotInstalled -> context.getString(R.string.linux_base_required)
    is DebianInstallResult.UnsupportedAbi -> context.getString(R.string.linux_unsupported_abi, abi)
    DebianInstallResult.RootUnavailable -> context.getString(R.string.linux_root_unavailable)
    DebianInstallResult.BusyBoxUnavailable -> context.getString(R.string.linux_busybox_unavailable)
    DebianInstallResult.EnvironmentUnavailable -> context.getString(R.string.linux_environment_unavailable)
    is DebianInstallResult.Failed -> message ?: context.getString(R.string.linux_stage_failed, stage.displayName(context))
}

private fun PackageProfileInstallResult.toMessage(
    context: Context,
    profileTitle: String,
): String = when (this) {
    PackageProfileInstallResult.AlreadyReady ->
        context.getString(R.string.linux_profile_already_ready, profileTitle)
    PackageProfileInstallResult.EnvironmentNotReady -> context.getString(R.string.linux_base_required)
    is PackageProfileInstallResult.DependencyMissing -> {
        val dependencyTitle = LinuxPackageProfiles.ALL.firstOrNull { it.id == profileId }?.resolveToolboxTitle(context) ?: profileId
        context.getString(R.string.linux_profile_dependency_missing, dependencyTitle)
    }
    PackageProfileInstallResult.Installed ->
        context.getString(R.string.linux_profile_installed, profileTitle)
    is PackageProfileInstallResult.Failed -> buildString {
        append(context.getString(R.string.linux_profile_failure_detail,
            PackageProfileInstallProgress(stage, profileId = profileId).summary(context, profileTitle)))
        val codeText = when (exitCode) {
            -2 -> context.getString(R.string.linux_profile_failure_timeout)
            -1 -> context.getString(R.string.linux_profile_failure_start)
            null -> null
            else -> context.getString(R.string.linux_profile_failure_exit_code, exitCode)
        }
        codeText?.let { append("\n").append(it) }
        reason?.takeIf { it.isNotBlank() }?.let { append("\n").append(it) }
    }
}

private fun ApkAnalysisInstallResult.toMessage(context: Context): String = when (this) {
    ApkAnalysisInstallResult.AlreadyReady -> context.getString(R.string.linux_apk_analysis_ready)
    ApkAnalysisInstallResult.EnvironmentNotReady -> context.getString(R.string.linux_base_required)
    is ApkAnalysisInstallResult.InsufficientSpace ->
        context.getString(
            R.string.linux_insufficient_space,
            requiredBytes.toReadableSize(context),
            availableBytes.toReadableSize(context),
        )
    ApkAnalysisInstallResult.Installed -> context.getString(R.string.linux_apk_analysis_installed)
    is ApkAnalysisInstallResult.Failed -> buildString {
        append(context.getString(R.string.linux_apk_stage_failed, stage.displayName(context)))
        append("\n").append(failure.reason())
        failure.exitCode?.takeIf { it >= 0 }?.let { append("\n").append(context.getString(R.string.linux_profile_failure_exit_code, it)) }
    }
}

private fun DebianInstallStage.displayName(context: Context): String = context.getString(
    when (this) {
        DebianInstallStage.CHECKING -> R.string.linux_stage_checking
        DebianInstallStage.DOWNLOADING -> R.string.linux_stage_downloading
        DebianInstallStage.EXTRACTING -> R.string.linux_stage_extracting
        DebianInstallStage.INSTALLING_TOOLS -> R.string.linux_stage_installing_tools
        DebianInstallStage.COMPLETE -> R.string.linux_stage_complete
    },
)

private fun ApkAnalysisInstallStage.displayName(context: Context): String = context.getString(
    when (this) {
        ApkAnalysisInstallStage.CHECKING -> R.string.linux_apk_stage_checking
        ApkAnalysisInstallStage.DOWNLOADING -> R.string.linux_apk_stage_downloading
        ApkAnalysisInstallStage.PREPARING -> R.string.linux_apk_stage_preparing
        ApkAnalysisInstallStage.INSTALLING_JAVA -> R.string.linux_apk_stage_installing_java
        ApkAnalysisInstallStage.ACTIVATING -> R.string.linux_apk_stage_activating
        ApkAnalysisInstallStage.VERIFYING -> R.string.linux_apk_stage_verifying
        ApkAnalysisInstallStage.COMPLETE -> R.string.linux_apk_stage_complete
    },
)

internal fun LinuxPackageProfile.toolboxTitleRes(): Int? = when (id) {
    "python" -> R.string.linux_toolbox_profile_python
    "node" -> R.string.linux_toolbox_profile_node
    "c_cpp" -> R.string.linux_toolbox_profile_c_cpp
    "go" -> R.string.linux_toolbox_profile_go
    "rust" -> R.string.linux_toolbox_profile_rust
    "playwright_browser" -> R.string.linux_toolbox_profile_playwright
    LinuxFridaClientProbe.PROFILE_ID -> R.string.linux_toolbox_profile_frida
    "java" -> R.string.linux_toolbox_profile_java
    "java_build" -> R.string.linux_toolbox_profile_java_build
    "node_dev" -> R.string.linux_toolbox_profile_node_dev
    "python_dev" -> R.string.linux_toolbox_profile_python_dev
    "dev_cli" -> R.string.linux_toolbox_profile_dev_cli
    "ai_web_service" -> R.string.linux_toolbox_profile_ai_web_service
    "media" -> R.string.linux_toolbox_profile_media
    "media_pro" -> R.string.linux_toolbox_profile_media_pro
    "pdf" -> R.string.linux_toolbox_profile_pdf
    "pdf_fonts" -> R.string.linux_toolbox_profile_pdf_fonts
    "ocr" -> R.string.linux_toolbox_profile_ocr
    "tex" -> R.string.linux_toolbox_profile_tex
    "office_modern" -> R.string.linux_toolbox_profile_office_modern
    "doc_convert" -> R.string.linux_toolbox_profile_doc_convert
    "data" -> R.string.linux_toolbox_profile_data
    "data_modern" -> R.string.linux_toolbox_profile_data_modern
    "duckdb" -> R.string.linux_toolbox_profile_duckdb
    "scientific" -> R.string.linux_toolbox_profile_scientific
    "ssh" -> R.string.linux_toolbox_profile_ssh
    "kimi" -> R.string.linux_toolbox_profile_kimi
    "nginx" -> R.string.linux_toolbox_profile_nginx
    "caddy" -> R.string.linux_toolbox_profile_caddy
    "network_diagnostics" -> R.string.linux_toolbox_profile_network_diagnostics
    "network_scan" -> R.string.linux_toolbox_profile_network_scan
    "packet_analysis" -> R.string.linux_toolbox_profile_packet_analysis
    "web_sqlmap" -> R.string.linux_toolbox_profile_web_sqlmap
    "web_nikto" -> R.string.linux_toolbox_profile_web_nikto
    "file_forensics" -> R.string.linux_toolbox_profile_file_forensics
    "system_performance" -> R.string.linux_toolbox_profile_system_performance
    "database_clients" -> R.string.linux_toolbox_profile_database_clients
    "file_sync" -> R.string.linux_toolbox_profile_file_sync
    "cloud_git_sync" -> R.string.linux_toolbox_profile_cloud_git_sync
    "vector_graphics" -> R.string.linux_toolbox_profile_vector_graphics
    "archive_utilities" -> R.string.linux_toolbox_profile_archive_utilities
    "webp_tools" -> R.string.linux_toolbox_profile_webp_tools
    "pandoc" -> R.string.linux_toolbox_profile_pandoc
    "structured_data" -> R.string.linux_toolbox_profile_structured_data
    "excel_workbooks" -> R.string.linux_toolbox_profile_excel_workbooks
    "ocr_chi_tra" -> R.string.linux_toolbox_profile_ocr_chi_tra
    else -> null
}

internal fun LinuxPackageProfile.resolveToolboxTitle(context: Context): String =
    toolboxTitleRes()?.let(context::getString) ?: displayName.ifBlank { id }

private fun LinuxPackageProfile.toolboxSummary(): Int = when (id) {
    "python" -> R.string.linux_toolbox_profile_python_summary
    "node" -> R.string.linux_toolbox_profile_node_summary
    "c_cpp" -> R.string.linux_toolbox_profile_c_cpp_summary
    "go" -> R.string.linux_toolbox_profile_go_summary
    "rust" -> R.string.linux_toolbox_profile_rust_summary
    "java" -> R.string.linux_toolbox_profile_java_summary
    "java_build" -> R.string.linux_toolbox_profile_java_build_summary
    "node_dev" -> R.string.linux_toolbox_profile_node_dev_summary
    "python_dev" -> R.string.linux_toolbox_profile_python_dev_summary
    "media" -> R.string.linux_toolbox_profile_media_summary
    "pdf" -> R.string.linux_toolbox_profile_pdf_summary
    "pdf_fonts" -> R.string.linux_toolbox_profile_pdf_fonts_summary
    "ocr" -> R.string.linux_toolbox_profile_ocr_summary
    "tex" -> R.string.linux_toolbox_profile_tex_summary
    "data" -> R.string.linux_toolbox_profile_data_summary
    "duckdb" -> R.string.linux_toolbox_profile_duckdb_summary
    "scientific" -> R.string.linux_toolbox_profile_scientific_summary
    "ssh" -> R.string.linux_toolbox_profile_ssh_summary
    "kimi" -> R.string.linux_toolbox_profile_kimi_summary
    "nginx" -> R.string.linux_toolbox_profile_nginx_summary
    "caddy" -> R.string.linux_toolbox_profile_caddy_summary
    else -> R.string.linux_toolbox_tools_summary
}

internal fun LinuxPackageProfile.toolboxCategory(): Int = when (id) {
    "python" -> 0
    "node" -> 0
    "c_cpp" -> 0
    "go" -> 0
    "rust" -> 0
    "java" -> 0
    "java_build" -> 0
    "node_dev" -> 0
    "python_dev", "dev_cli", "playwright_browser", "ai_web_service", LinuxFridaClientProbe.PROFILE_ID -> 0
    "media", "media_pro", "webp_tools", "pandoc", "office_modern", "doc_convert" -> 1
    "pdf" -> 1
    "pdf_fonts" -> 1
    "ocr", "ocr_chi_tra" -> 1
    "tex" -> 1
    "data", "data_modern", "structured_data", "excel_workbooks" -> 2
    "duckdb" -> 2
    "scientific" -> 2
    "ssh" -> 3
    "kimi" -> 3
    "nginx" -> 3
    "caddy" -> 3
    "network_diagnostics" -> 4
    "network_scan" -> 4
    "packet_analysis" -> 4
    "web_sqlmap" -> 4
    "web_nikto" -> 4
    "file_forensics" -> 5
    "system_performance" -> 5
    "database_clients" -> 5
    "file_sync", "cloud_git_sync" -> 5
    "vector_graphics" -> 5
    else -> 0
}

// Keep complete CLI evidence in backend status; the interface displays concise version numbers.
private fun String?.toolboxVersion(context: Context): String = Regex("\\d+(?:\\.\\d+){1,4}")
    .findAll(orEmpty()).map { it.value }.distinct().joinToString(" / ")
    .ifBlank { context.getString(R.string.linux_toolbox_version_unknown) }
