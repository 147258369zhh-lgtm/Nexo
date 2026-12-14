package io.github.mangi.nexo.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import java.util.concurrent.ConcurrentHashMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionStatus
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2ScreenEntry
import io.github.mangi.nexo.agent.terminal.DebianEnvironmentState
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.UbuntuEnvironmentInstaller
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.AutoBackupSettings
import io.github.mangi.nexo.data.repository.AutoBackupStore
import io.github.mangi.nexo.fork.a2a.A2AInboundApprovalRepository
import io.github.mangi.nexo.fork.conversations.ConversationArchiveSettings
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.app.SettingsRuntimeSnapshotStore
import io.github.mangi.nexo.ui.app.rememberDeviceCapabilities
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoInputField as InputField
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.navigation.SettingsNavigationHints
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal object SettingsIconColors {
    val Blue = NexoIconTone.MODEL.accent
    val Green = NexoIconTone.SYSTEM.accent
    val Orange = NexoIconTone.MEMORY.accent
    val Yellow = StatusWarning
    val Automation = NexoIconTone.AUTOMATION.accent
    val Tool = NexoIconTone.TOOL.accent
    val Data = NexoIconTone.DATA.accent
    val System = NexoIconTone.SYSTEM.accent
}

@Composable
internal fun SettingsGroupCard(content: @Composable () -> Unit) = NexoSettingsGroup(content = content)

@Composable
internal fun SettingsIcon(icon: ImageVector, tint: Color, enabled: Boolean = true) {
    NexoIconTile(icon = icon, modifier = Modifier.padding(end = 4.dp), accentColor = tint, enabled = enabled)
}

@Composable
internal fun SettingsSectionHeader(title: String) = NexoSettingsSectionTitle(title)

private val ubuntuStatusMemoryCache = ConcurrentHashMap<LinuxExecutionBackend, DebianEnvironmentState>()

/**
 * Nexo 2.0 设置首页：4 组 ColorOS 级精简中文信息架构（1 功能 1 归属，零重复）+ 实时状态摘要 + 全局可直达搜索。
 */
@Composable
internal fun SettingsScreen(
    context: Context,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
    @Suppress("UNUSED_PARAMETER") settingsTakeover: Plugin2ScreenEntry? = null,
) {
    // 扩展中心的插件仅归属「扩展中心」，禁止接管或注入设置首页。

    val appContext = context.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val appearance = LocalAppearanceSettings.current

    // ── 实时状态源（零主线程磁盘/DB 读取） ───────────────────────────────
    val catalogSnapshot by remember { NexoModelCatalog.snapshot }.collectAsStateWithLifecycle()
    val runtimeSnapshot by SettingsRuntimeSnapshotStore.state.collectAsStateWithLifecycle()
    val capabilities = rememberDeviceCapabilities()
    val approvalMode by remember { AgentPermissionPolicy.modeFlow() }
        .collectAsStateWithLifecycle(initialValue = AgentPermissionMode.SMART_APPROVAL)
    val pendingApprovals by remember(appContext) {
        flow {
            emitAll(PendingApprovalInboxService.observePending(appContext))
        }.flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val a2aPendingApprovals by remember(appContext) {
        flow {
            emitAll(A2AInboundApprovalRepository(appContext).observe())
        }.catch { emit(emptyList()) }.flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val memoryEnabled by remember { AgentMemoryRepository.enabledFlow() }
        .collectAsStateWithLifecycle(initialValue = true)
    val archiveSettings by remember(appContext) {
        flow {
            emitAll(ConversationExtensionRepository.observeArchiveSettings(appContext))
        }.flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = ConversationArchiveSettings())
    val autoBackupSettings by remember(appContext) {
        AutoBackupStore.observeSettings(appContext).flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = AutoBackupSettings())
    val linuxBackend by remember(appContext) {
        LinuxEnvironmentSettingsRepository.backendFlow(appContext, LinuxDistribution.UBUNTU).flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = LinuxExecutionBackend.PROOT)
    val cachedUbuntuState = ubuntuStatusMemoryCache[linuxBackend] ?: DebianEnvironmentState.NOT_INSTALLED
    val ubuntuState by produceState(initialValue = cachedUbuntuState, appContext, linuxBackend) {
        val resolved = withContext(Dispatchers.IO) {
            runCatching { UbuntuEnvironmentInstaller(appContext, backend = linuxBackend).status().state }
                .getOrDefault(DebianEnvironmentState.NOT_INSTALLED)
        }
        ubuntuStatusMemoryCache[linuxBackend] = resolved
        value = resolved
    }

    // ── 精简状态标签 ─────────────────────────────────────────────────────
    val providerSummary = when (catalogSnapshot.loadState) {
        CatalogLoadState.LOADING -> stringResource(R.string.settings_provider_loading)
        CatalogLoadState.FAILED -> stringResource(R.string.settings_provider_load_failed)
        CatalogLoadState.LOADED -> {
            val providerCount = catalogSnapshot.providers.size
            catalogSnapshot.primaryChat?.provider?.name
                ?: if (providerCount > 0) "$providerCount 服务商"
                else stringResource(R.string.settings_not_configured)
        }
    }
    val localModelsSummary = if (catalogSnapshot.localModels.isEmpty()) "未配置" else "已就绪"
    val speech = catalogSnapshot.speechSettings
    val speechSummary = when {
        speech.duplexConversation -> "双工开"
        speech.recognitionEnabled || speech.tts != TtsProvider.NONE -> "已配置"
        else -> null
    }
    val memorySummary = if (memoryEnabled) "已开启" else "已关闭"
    val approvalModeLabel = when (approvalMode) {
        AgentPermissionMode.FULL_ACCESS -> "完全访问"
        AgentPermissionMode.SMART_APPROVAL -> "智能审批"
        AgentPermissionMode.MANUAL_APPROVAL -> "手动审批"
    }
    val pendingCount = pendingApprovals.size + a2aPendingApprovals.size
    val channelTag = when {
        capabilities.root.isGranted -> "Root"
        runtimeSnapshot.accessibilityHealth.status == AccessibilityConnectionStatus.CONNECTED -> "无障碍"
        else -> "待授权"
    }
    val securitySummary = "$approvalModeLabel · $channelTag"
    val linuxSummary = when (ubuntuState) {
        DebianEnvironmentState.READY -> "Ubuntu"
        DebianEnvironmentState.BASE_READY -> "底座就绪"
        DebianEnvironmentState.NOT_INSTALLED -> "未安装"
    }
    val rootEnhanceSummary = when {
        capabilities.root.isGranted -> "已就绪"
        capabilities.xposedConnected -> "框架已连"
        else -> null
    }
    val appearanceSummary = if (appearance.skin.isGlass) "液态玻璃" else "经典"
    val archiveSummary = if (archiveSettings.enabled) "${archiveSettings.idleDays} 天归档" else null
    val backupSummary = if (autoBackupSettings.enabled) "每 ${autoBackupSettings.days} 天" else null
    val appVersionSummary = "v${BuildConfig.VERSION_NAME}"

    // ── 搜索状态与记忆化索引 ─────────────────────────────────────────────
    val homeList = rememberLazyListState()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var settingsQuery by rememberSaveable { mutableStateOf("") }
    val searchingSettings = settingsQuery.isNotBlank()

    EntryBackHandler(enabled = searchingSettings) {
        settingsQuery = ""
        focusManager.clearFocus()
        keyboardController?.hide()
    }
    LaunchedEffect(settingsQuery) {
        if (settingsQuery.isNotBlank()) {
            homeList.scrollToItem(0)
        }
    }

    val resSkills = stringResource(R.string.route_skills)
    val resMcp = stringResource(R.string.route_mcp_servers)
    val resA2a = stringResource(R.string.route_a2a_agents)
    val resTools = stringResource(R.string.route_tools)
    val resAppearance = stringResource(R.string.appearance_title)
    val resTypography = stringResource(R.string.message_typography_title)
    val matchingSettings = remember(
        searchingSettings,
        settingsQuery,
        resSkills,
        resMcp,
        resA2a,
        resTools,
        resAppearance,
        resTypography,
    ) {
        if (!searchingSettings) emptyList()
        else filterSettingsSearchEntries(
            defaultSettingsSearchEntries(
                skillsTitle = resSkills,
                mcpTitle = resMcp,
                a2aTitle = resA2a,
                toolsTitle = resTools,
                appearanceTitle = resAppearance,
                typographyTitle = resTypography,
            ),
            settingsQuery,
        )
    }

    fun dispatchSearchTarget(target: SettingsSearchTarget) {
        focusManager.clearFocus()
        keyboardController?.hide()
        when (target) {
            is SettingsSearchTarget.Route -> {
                target.permissionsTab?.let(SettingsNavigationHints::requestPermissionsTab)
                target.appearanceTab?.let(SettingsNavigationHints::requestAppearanceTab)
                onNavigate(target.route)
            }
            SettingsSearchTarget.PendingApprovalInbox -> PendingApprovalInboxService.openSheet()
        }
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.ui_set_up_7debf9),
        listState = homeList,
        aboveContent = {
            Box(
                Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                InputField(
                    query = settingsQuery,
                    onQueryChange = { settingsQuery = it },
                    onSearch = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                    },
                    expanded = false,
                    onExpandedChange = {},
                    label = stringResource(R.string.settings_find_label),
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = stringResource(R.string.settings_find_label),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier
                                .padding(start = 12.dp, end = 6.dp)
                                .size(18.dp),
                        )
                    },
                    trailingIcon = if (settingsQuery.isNotEmpty()) {
                        {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清除搜索",
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier
                                    .clickable { settingsQuery = "" }
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .size(18.dp),
                            )
                        }
                    } else null,
                    modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                )
            }
        },
        onBack = onBack,
    ) {
        if (searchingSettings) {
            if (matchingSettings.isEmpty()) item(key = "settings_search_empty", contentType = "settings_search_empty") {
                Text(
                    stringResource(R.string.settings_find_empty),
                    modifier = Modifier.padding(24.dp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (matchingSettings.isNotEmpty()) item(key = "settings_search_results", contentType = "settings_search_results") {
                SettingsSectionHeader("找到 ${matchingSettings.size} 个功能模块")
                SettingsGroupCard {
                    matchingSettings.forEach { entry ->
                        key(entry.group, entry.title) {
                            ArrowPreference(
                                title = entry.title,
                                summary = entry.group,
                                onClick = { dispatchSearchTarget(entry.target) },
                            )
                        }
                    }
                }
            }
        }

        // ── 1. 模型与语音 ──────────────────────────────────────────────────
        if (!searchingSettings) item(key = "section_models_voice", contentType = "settings_section_group") {
            SettingsSectionHeader("模型与语音")
            SettingsGroupCard {
                ArrowPreference(
                    title = "云端模型与路由",
                    summary = providerSummary,
                    startAction = { SettingsIcon(Icons.Rounded.Cloud, tint = SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.ModelProviders) },
                )
                ArrowPreference(
                    title = "本地离线模型",
                    summary = localModelsSummary,
                    startAction = { SettingsIcon(Icons.Rounded.Memory, tint = SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.LocalModels) },
                )
                ArrowPreference(
                    title = "语音与多模态",
                    summary = speechSummary,
                    startAction = { SettingsIcon(Icons.Rounded.AutoAwesome, tint = SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.CapabilitySettings) },
                )
            }
        }

        // ── 2. 智能体与扩展 ────────────────────────────────────────────────
        if (!searchingSettings) item(key = "section_agents_extensions", contentType = "settings_section_group") {
            SettingsSectionHeader("智能体与扩展")
            SettingsGroupCard {
                ArrowPreference(
                    title = "记忆与自学习",
                    summary = memorySummary,
                    startAction = { SettingsIcon(Icons.AutoMirrored.Rounded.MenuBook, tint = SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.Memory) },
                )
                ArrowPreference(
                    title = "角色库",
                    startAction = { SettingsIcon(Icons.Rounded.Face, tint = SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.Characters) },
                )
                ArrowPreference(
                    title = "指令注入",
                    startAction = { SettingsIcon(Icons.Rounded.EditNote, tint = SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.PromptInjection) },
                )
                ArrowPreference(
                    title = "子智能体",
                    startAction = { SettingsIcon(Icons.Rounded.AccountTree, tint = SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.Subagents) },
                )
                ArrowPreference(
                    title = "扩展中心",
                    startAction = { SettingsIcon(Icons.Rounded.Apps, tint = SettingsIconColors.Green) },
                    onClick = { onNavigate(AppRoute.CapabilityCenter) },
                )
                ArrowPreference(
                    title = "主动助手",
                    startAction = { SettingsIcon(Icons.Rounded.NotificationsActive, tint = SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.ProactiveAssistant) },
                )
                ArrowPreference(
                    title = "自动任务",
                    startAction = { SettingsIcon(Icons.Rounded.Schedule, tint = SettingsIconColors.Yellow) },
                    onClick = { onNavigate(AppRoute.TaskCenter) },
                )
                ArrowPreference(
                    title = "运行统计与费用",
                    startAction = { SettingsIcon(Icons.Rounded.BarChart, tint = SettingsIconColors.Green) },
                    onClick = { onNavigate(AppRoute.AgentMetrics) },
                )
            }
        }

        // ── 3. 安全、系统与环境 ────────────────────────────────────────────
        if (!searchingSettings) item(key = "section_security_system", contentType = "settings_section_group") {
            SettingsSectionHeader("安全、系统与环境")
            SettingsGroupCard {
                ArrowPreference(
                    title = "权限与安全",
                    summary = securitySummary,
                    startAction = { SettingsIcon(Icons.Rounded.VerifiedUser, tint = SettingsIconColors.Blue) },
                    endActions = {
                        NexoStatusPill(
                            text = if (pendingCount > 0) "待批 $pendingCount" else "收件箱",
                            tone = if (pendingCount > 0) NexoStatusTone.Warning else NexoStatusTone.Neutral,
                            modifier = Modifier.clickable { PendingApprovalInboxService.openSheet() },
                        )
                    },
                    onClick = {
                        SettingsNavigationHints.requestPermissionsTab(SettingsNavigationHints.PERMISSIONS_TAB_APPROVAL)
                        onNavigate(AppRoute.Permissions)
                    },
                )
                ArrowPreference(
                    title = "Linux 环境与远程开发",
                    summary = linuxSummary,
                    startAction = { SettingsIcon(Icons.Rounded.Terminal, tint = SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.LinuxEnvironment) },
                )
                ArrowPreference(
                    title = "Tailscale 组网",
                    startAction = { SettingsIcon(Icons.Rounded.Hub, tint = SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.TailscaleNetwork) },
                )
                ArrowPreference(
                    title = "Root 与系统增强",
                    summary = rootEnhanceSummary,
                    startAction = { SettingsIcon(Icons.Rounded.AdminPanelSettings, tint = SettingsIconColors.Green) },
                    onClick = { onNavigate(AppRoute.SystemEnhance) },
                )
            }
        }

        // ── 4. 外观、数据与关于 ────────────────────────────────────────────
        if (!searchingSettings) item(key = "section_appearance_data_about", contentType = "settings_section_group") {
            SettingsSectionHeader("外观、数据与关于")
            SettingsGroupCard {
                ArrowPreference(
                    title = "外观与材质",
                    summary = appearanceSummary,
                    startAction = { SettingsIcon(Icons.Rounded.Palette, tint = SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.AppearanceSettings) },
                )
                ArrowPreference(
                    title = "文件与归档",
                    summary = archiveSummary,
                    startAction = { SettingsIcon(Icons.Rounded.FolderOpen, tint = SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.Workspace) },
                )
                ArrowPreference(
                    title = "备份、恢复与迁移",
                    summary = backupSummary,
                    startAction = { SettingsIcon(Icons.Rounded.Backup, tint = SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.DataBackup) },
                )
                ArrowPreference(
                    title = "关于、更新与诊断",
                    summary = appVersionSummary,
                    startAction = { SettingsIcon(Icons.Rounded.Info, tint = SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.About) },
                )
            }
        }
    }
}
