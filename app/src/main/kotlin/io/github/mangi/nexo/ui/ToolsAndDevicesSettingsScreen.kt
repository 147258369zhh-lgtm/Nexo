package io.github.mangi.nexo.ui

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.Context
import android.content.SharedPreferences
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.repository.CliPreferenceRepository
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.application.diagnostics.StorageDbHealthSnapshot
import io.github.mangi.nexo.application.diagnostics.StorageDiagnosticsService
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.config.HookPreferences.putBooleanSync
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.diagnostics.RuntimeDebugTrace
import io.github.mangi.nexo.ui.app.EnhancementSettingsHistory
import io.github.mangi.nexo.ui.app.rememberDeviceCapabilities
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.screens.permissions.RuntimeLimitsSettingsScreen
import io.github.mangi.nexo.ui.screens.skills.BoundaryToolsScreen
import io.github.mangi.nexo.ui.screens.skills.BoundaryToolsSectionState
import io.github.mangi.nexo.ui.screens.skills.customizableToolPermissionsContent
import io.github.mangi.nexo.ui.screens.skills.rememberBoundaryToolsSectionState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun virtualDisplayReadinessSummary(rootGranted: Boolean, xposedConnected: Boolean): String = when {
    rootGranted && xposedConnected -> "Root 与框架已就绪"
    rootGranted -> "仅 Root 就绪"
    xposedConnected -> "缺少 Root"
    else -> "需 Root 授权"
}

internal fun virtualDisplayReadinessBadge(rootGranted: Boolean, xposedConnected: Boolean): Pair<String, NexoStatusTone> = when {
    rootGranted && xposedConnected -> "就绪" to NexoStatusTone.Positive
    rootGranted -> "部分就绪" to NexoStatusTone.Warning
    else -> "缺 Root" to NexoStatusTone.Warning
}

@Composable
internal fun ToolsAndDevicesSettingsScreen(onBack: () -> Unit, onNavigate: (AppRoute) -> Unit) {
    var showBoundaryTools by rememberSaveable { mutableStateOf(false) }
    var showRuntimeLimits by rememberSaveable { mutableStateOf(false) }
    EntryBackHandler(enabled = showBoundaryTools || showRuntimeLimits) {
        showBoundaryTools = false
        showRuntimeLimits = false
    }
    if (showBoundaryTools) {
        BoundaryToolsScreen(onBack = { showBoundaryTools = false })
        return
    }
    if (showRuntimeLimits) {
        RuntimeLimitsSettingsScreen(onBack = { showRuntimeLimits = false })
        return
    }

    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val toolsPrefs = remember { Prefs.localAgentPreferences() }
    val capabilities = rememberDeviceCapabilities()
    val boundaryToolsState = rememberBoundaryToolsSectionState()
    val listState = rememberLazyListState()

    MiuixScaffoldPage(title = "工具边界", listState = listState, onBack = onBack) {
        toolBoundarySettingsContent(
            context = context,
            scope = coroutineScope,
            toolsPrefs = toolsPrefs,
            rootGranted = capabilities.root.isGranted,
            xposedConnected = capabilities.xposedConnected,
            boundaryToolsState = boundaryToolsState,
            onOpenBoundaryTools = { showBoundaryTools = true },
            onOpenRuntimeLimits = { showRuntimeLimits = true },
            onOpenToolsCatalog = { onNavigate(AppRoute.Tools) },
            onOpenSpeechModels = { onNavigate(AppRoute.SpeechRecognition) },
        )
    }
}

internal fun LazyListScope.toolBoundarySettingsContent(
    context: Context,
    scope: CoroutineScope,
    toolsPrefs: SharedPreferences?,
    rootGranted: Boolean,
    xposedConnected: Boolean,
    boundaryToolsState: BoundaryToolsSectionState,
    onOpenBoundaryTools: () -> Unit,
    onOpenRuntimeLimits: (() -> Unit)? = null,
    onOpenToolsCatalog: (() -> Unit)? = null,
    onOpenSpeechModels: (() -> Unit)? = null,
) {
    // 首栏直接呈现可自定义的工具权限策略、工具搜索与按分类精细控权开关，不再藏入二级页。
    customizableToolPermissionsContent(
        state = boundaryToolsState,
        showSectionHeader = true,
        onOpenRuntimeLimits = onOpenRuntimeLimits,
    )

    item(key = "model_tools") {
        var enabled by remember { mutableStateOf<Boolean?>(null) }
        var saving by remember { mutableStateOf(false) }
        var readFailed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try {
                enabled = withContext(Dispatchers.IO) { CliPreferenceRepository.enabled() }
            } catch (_: java.io.IOException) {
                readFailed = true
            }
        }
        NexoSettingsSectionTitle("模型与工具")
        NexoSettingsGroup {
            SwitchPreference(
                title = "极简 CLI 优先档",
                summary = if (readFailed) "读取失败，请重新打开此页" else "强模型在 Ubuntu 就绪且获准使用终端时优先使用命令行",
                checked = enabled == true,
                enabled = enabled != null && !saving,
                onCheckedChange = { next ->
                    if (!saving) {
                        saving = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { CliPreferenceRepository.setEnabled(next) }
                                enabled = next
                            } catch (_: java.io.IOException) {
                                NexoNotice.show(context, R.string.settings_write_failed, NexoNotice.SHORT)
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
            )
            if (onOpenSpeechModels != null) ArrowPreference(
                title = "语音模型管理", summary = "Silero VAD · Smart Turn", onClick = onOpenSpeechModels,
            )
        }
    }

    val (vdBadgeText, vdBadgeTone) = virtualDisplayReadinessBadge(rootGranted, xposedConnected)
    item(key = "access") {
        NexoSettingsSectionTitle(stringResource(R.string.settings_tool_access_title))
        ToolAccessPreferences(
            scope = scope,
            context = context,
            prefs = toolsPrefs,
            items = listOf(
                ToolToggleSpec(
                    title = stringResource(R.string.system_tools_browser),
                    summary = "内置浏览器操控",
                    key = Prefs.Keys.AGENT_BROWSER_TOOLS,
                    icon = NexoIcons.Language,
                    tone = NexoIconTone.MODEL,
                ),
                ToolToggleSpec(
                    title = stringResource(R.string.settings_virtual_display_title),
                    summary = virtualDisplayReadinessSummary(rootGranted, xposedConnected),
                    key = Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED,
                    icon = NexoIcons.Layers,
                    tone = NexoIconTone.SYSTEM,
                    statusBadge = vdBadgeText to vdBadgeTone,
                ),
                ToolToggleSpec(
                    title = stringResource(R.string.ui_enable_device_direct_tools_e2d595),
                    summary = "点击、输入与截屏",
                    key = Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS,
                    icon = NexoIcons.Smartphone,
                    tone = NexoIconTone.SYSTEM,
                ),
                ToolToggleSpec(
                    title = stringResource(R.string.ui_allow_reading_of_sensitive_device_information_feaec0),
                    summary = "剪贴板、通知与位置",
                    key = Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS,
                    icon = NexoIcons.Visibility,
                    tone = NexoIconTone.MODEL,
                ),
                ToolToggleSpec(
                    title = stringResource(R.string.ui_allow_sensitive_device_operation_3d42ea),
                    summary = "启停应用与系统设置",
                    key = Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
                    icon = NexoIcons.GppMaybe,
                    tone = NexoIconTone.AUTOMATION,
                ),
                ToolToggleSpec(
                    title = stringResource(R.string.ui_enable_terminal_file_tools_18bb43),
                    summary = "工作区与 Ubuntu 命令",
                    key = Prefs.Keys.AGENT_TERMINAL_TOOLS,
                    icon = NexoIcons.Terminal,
                    tone = NexoIconTone.TOOL,
                ),
            ),
        )
    }

    item(key = "boundaries_and_catalog") {
        NexoSettingsSectionTitle("工具目录与独立页")
        NexoSettingsGroup {
            if (onOpenToolsCatalog != null) {
                ArrowPreference(
                    title = stringResource(R.string.settings_tools_list),
                    summary = "查看全部工具能力说明与参数概览",
                    startAction = {
                        PreferenceIcon(
                            icon = NexoIcons.Build,
                            tone = NexoIconTone.TOOL,
                            modifier = Modifier.padding(end = 4.dp),
                        )
                    },
                    onClick = onOpenToolsCatalog,
                )
            }
            ArrowPreference(
                title = "全屏工具权限清单",
                summary = "独立全屏视图管理所有精细工具开关",
                startAction = {
                    PreferenceIcon(
                        icon = NexoIcons.Tune,
                        tone = NexoIconTone.AUTOMATION,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                },
                onClick = onOpenBoundaryTools,
            )
        }
    }
}

@Composable
internal fun DebugDiagnosticsCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by RuntimeDebugTrace.snapshot.collectAsStateWithLifecycle()
    var runtimeQuery by remember { mutableStateOf("查询中…") }
    var storageSnapshots by remember { mutableStateOf<List<StorageDbHealthSnapshot>>(emptyList()) }
    var storageLoading by remember { mutableStateOf(false) }
    var showDetailDialog by remember { mutableStateOf(false) }
    val client = remember(context.applicationContext) {
        AgentRuntimeClient(context.applicationContext, AndroidAgentLogger)
    }

    fun refreshDiagnostics() {
        runtimeQuery = "查询中…"
        storageLoading = true
        scope.launch {
            val (query, dbStats) = withContext(Dispatchers.IO) {
                val activeRuns = client.queryActiveRuns()
                val storage = StorageDiagnosticsService.snapshot(context.applicationContext)
                activeRuns to storage
            }
            runtimeQuery = when (query) {
                is AgentRuntimeClient.ActiveRunsQuery.Known -> {
                    RuntimeDebugTrace.activeRuntimeRuns(query.runs.size)
                    "${query.runs.size} 个运行中"
                }
                AgentRuntimeClient.ActiveRunsQuery.Unavailable -> {
                    RuntimeDebugTrace.activeRuntimeRuns(0)
                    "Runtime 不可用"
                }
            }
            storageSnapshots = dbStats
            storageLoading = false
        }
    }

    LaunchedEffect(client) { refreshDiagnostics() }
    val dbCompact = if (storageLoading && storageSnapshots.isEmpty()) {
        "4+1 存储检测中…"
    } else {
        StorageDiagnosticsService.formatCompactSummary(storageSnapshots)
    }

    NexoSettingsGroup {
        ArrowPreference(
            title = if (snapshot.serviceConnected) "Runtime 已连接" else "Runtime 空闲",
            summary = "$runtimeQuery · $dbCompact",
            startAction = {
                PreferenceIcon(
                    icon = NexoIcons.Dashboard,
                    tone = if (snapshot.serviceConnected) NexoIconTone.SYSTEM else NexoIconTone.MODEL,
                    modifier = Modifier.padding(end = 4.dp),
                )
            },
            onClick = {
                refreshDiagnostics()
                showDetailDialog = true
            },
        )
    }
    if (showDetailDialog) {
        WindowDialog(
            show = true,
            title = "Runtime 与 4+1 存储诊断",
            summary = if (snapshot.serviceConnected) "后台运行服务连接正常" else "后台运行服务当前空闲或未连接",
            onDismissRequest = { showDetailDialog = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "运行中：$runtimeQuery · 会议：${snapshot.activeMeetings} · 后台执行：${snapshot.backgroundRunCount} · 超时：${snapshot.timeoutCount}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = "Agent 累计：工具 ${snapshot.agentToolCallCount} 次（失败 ${snapshot.agentFailedToolCount}）· 输入 ${snapshot.agentInputTokens} · 输出 ${snapshot.agentOutputTokens} tokens",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = "连接 ${snapshot.connectionCount} · 绑定失败 ${snapshot.bindingFailureCount} · 任务失败 ${snapshot.taskFailureCount}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )

                NexoHairlineDivider()
                Text(
                    text = "4+1 数据库健康快照",
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                )
                if (storageSnapshots.isEmpty()) {
                    Text(
                        text = if (storageLoading) "正在采集 4+1 数据库状态…" else "暂无数据库统计信息",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                } else {
                    storageSnapshots.forEach { db ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                NexoSingleLineText(
                                    text = db.fileName,
                                    style = MiuixTheme.textStyles.footnote1,
                                    fontWeight = FontWeight.Medium,
                                )
                                val sizeText = Formatter.formatShortFileSize(context, db.fileBytes)
                                val backupTag = if (db.backedUp) "含备份" else "运行时"
                                NexoSingleLineText(
                                    text = "${db.ownerLabel} · $backupTag · $sizeText · ${db.tableCount} 表 / ${db.totalRows} 行",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            NexoStatusPill(
                                text = if (db.present) "正常" else "未创建",
                                tone = if (db.present) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                            )
                        }
                    }
                }

                if (snapshot.recentEvents.isNotEmpty()) {
                    NexoHairlineDivider()
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        snapshot.recentEvents.take(8).forEach { event ->
                            Text(
                                text = "${RuntimeDebugTrace.formatTime(event.at)}  ${event.type}  ${event.detail}",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(text = "刷新状态", onClick = ::refreshDiagnostics)
                    TextButton(
                        text = stringResource(R.string.action_close),
                        onClick = { showDetailDialog = false },
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
            }
        }
    }
}

private data class ToolToggleSpec(
    val title: String,
    val summary: String? = null,
    val key: String,
    val icon: ImageVector,
    val tone: NexoIconTone,
    val statusBadge: Pair<String, NexoStatusTone>? = null,
)

@Composable
private fun ToolAccessPreferences(
    scope: CoroutineScope,
    context: Context,
    prefs: SharedPreferences?,
    items: List<ToolToggleSpec>,
) {
    NexoSettingsGroup {
        items.forEach { item ->
            ToolAccessSwitch(scope = scope, context = context, prefs = prefs, item = item, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ToolAccessSwitch(
    scope: CoroutineScope,
    context: Context,
    prefs: SharedPreferences?,
    item: ToolToggleSpec,
    modifier: Modifier = Modifier,
) {
    var saving by remember(item.key) { mutableStateOf(false) }
    val default = Prefs.Keys.BOOLEAN_DEFAULTS[item.key] ?: true
    val history = remember(context.applicationContext) { EnhancementSettingsHistory(context) }
    var checked by remember(prefs, item.key) {
        mutableStateOf(prefs?.getBoolean(item.key, default) ?: history.checked(item.key, default))
    }
    DisposableEffect(prefs, item.key) {
        val target = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == item.key) checked = changed.getBoolean(item.key, default)
        }
        target.registerOnSharedPreferenceChangeListener(listener)
        onDispose { target.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun toggle() {
        if (prefs == null || saving) return
        val next = !checked
        saving = true
        scope.launch {
            try {
                io.github.mangi.nexo.agent.control.NexoSettingsControlPlane.get(context).setRuntimePreferenceFromUi(item.key, next)
                checked = next
                history.recordCommittedBoolean(item.key, next)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                NexoNotice.show(context, R.string.settings_write_failed, NexoNotice.SHORT)
            } finally {
                saving = false
            }
        }
    }
    SwitchPreference(
        title = item.title,
        summary = item.summary,
        checked = checked,
        endActions = {
            item.statusBadge?.let { (label, tone) ->
                NexoStatusPill(text = label, tone = tone)
            }
        },
        enabled = prefs != null && !saving,
        onCheckedChange = { toggle() },
        startAction = {
            NexoIconTile(
                icon = item.icon,
                tone = item.tone,
                enabled = prefs != null,
                modifier = Modifier.padding(end = 4.dp),
            )
        },
        modifier = modifier,
    )
}

/**
 * 单个布尔开关：状态随 [prefs]/[key] 变化重读，切换时同步写入。
 *
 * 配置来源由调用方按能力边界传入。Hook 开关仍可能因 LSPosed 未连接而禁用；Agent
 * Runtime 开关始终使用 App 本地配置。
 */
@Composable
internal fun SwitchPref(
    scope: CoroutineScope,
    context: Context,
    prefs: SharedPreferences?,
    title: String,
    summary: String? = null,
    key: String,
    icon: ImageVector,
    iconTint: Color,
) {
    var saving by remember(key) { mutableStateOf(false) }
    val enabled = prefs != null
    val history = remember(context.applicationContext) { EnhancementSettingsHistory(context) }
    val default = Prefs.Keys.BOOLEAN_DEFAULTS[key] ?: true
    var checked by remember(prefs, key) {
        mutableStateOf(prefs?.getBoolean(key, default) ?: history.checked(key, default))
    }
    DisposableEffect(prefs, key) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, changedKey ->
            if (changedKey == key) checked = changedPrefs.getBoolean(key, default)
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    SwitchPreference(
        title = title,
        summary = summary,
        checked = checked,
        onCheckedChange = { value ->
            if (key in Prefs.Keys.LOCAL_AGENT_KEYS) {
                if (saving) return@SwitchPreference
                saving = true
                scope.launch {
                    try {
                        io.github.mangi.nexo.agent.control.NexoSettingsControlPlane.get(context).setRuntimePreferenceFromUi(key, value)
                        checked = value
                        history.recordCommittedBoolean(key, value)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        NexoNotice.show(context, R.string.settings_write_failed, NexoNotice.SHORT)
                    } finally {
                        saving = false
                    }
                }
                return@SwitchPreference
            }
            val targetPrefs = prefs ?: return@SwitchPreference
            if (saving) return@SwitchPreference
            saving = true
            scope.launch {
                try {
                    if (withContext(Dispatchers.IO) { putBooleanSync(targetPrefs, key, value) }) {
                        checked = value
                        history.recordCommittedBoolean(key, value)
                    } else {
                        NexoNotice.show(context.applicationContext, context.getString(R.string.settings_write_failed), NexoNotice.SHORT)
                    }
                } finally {
                    saving = false
                }
            }
        },
        startAction = {
            NexoIconTile(
                icon = icon,
                accentColor = iconTint,
                enabled = enabled,
                modifier = Modifier.padding(end = 4.dp),
            )
        },
        enabled = enabled && !saving,
    )
}
