package io.github.mangi.nexo.ui.screens.plugin2

import io.github.mangi.nexo.agent.plugin2.Plugin2PageBlock
import io.github.mangi.nexo.agent.plugin2.plugin2PageBlock
import io.github.mangi.nexo.agent.plugin2.Plugin2ForgePromptBuilder
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.plugin2.MiniAppShowcaseCatalog
import io.github.mangi.nexo.agent.plugin2.NexoAppInspectReport
import io.github.mangi.nexo.agent.plugin2.Plugin2LiveSpaceInspector
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.application.plugin2.MiniAppCenterFacade
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.screens.capability.CapabilityCenterOverflowButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Plugin2CenterScreen(
    onBack: () -> Unit,
    onNavigate: (AppRoute) -> Unit,
    title: String = "应用工坊",
    initialPluginId: String? = null,
    initialApprovalPluginId: String? = null,
    onOpenReviewedPage: (() -> Unit)? = null,
    aboveContent: @Composable () -> Unit = {},
    onLaunchForgePrompt: ((String) -> Unit)? = null,
    embedded: Boolean = false,
    centerActions: List<Pair<String, () -> Unit>> = emptyList(),
) {
    val appContext = LocalContext.current.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val scope = rememberCoroutineScope()
    val facade = remember(appContext) { MiniAppCenterFacade.get(appContext) }

    val rev by facade.revisionFlow().collectAsStateWithLifecycle()
    val permRev by facade.permissionRevisionFlow().collectAsStateWithLifecycle()
    val auditLogs by facade.auditLogFlow().collectAsStateWithLifecycle()
    val residentStatuses by remember(appContext) {
        Plugin2LiveSpaceInspector.residentStatusFlow(appContext)
    }.collectAsStateWithLifecycle()
    val watcherSnapshots by remember(appContext) {
        Plugin2LiveSpaceInspector.watcherSnapshotsFlow(appContext)
    }.collectAsStateWithLifecycle()

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var embeddedSubPage by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    var detailTarget by remember(facade, initialApprovalPluginId) {
        mutableStateOf(initialApprovalPluginId?.let { id -> facade.listAllRecords().firstOrNull { it.id == id } })
    }
    var blockedLaunchTarget by remember { mutableStateOf<Plugin2Record?>(null) }
    var approvalTarget by remember { mutableStateOf<Plugin2Record?>(null) }
    var logsTarget by remember { mutableStateOf<Plugin2Record?>(null) }
    var uninstallTarget by remember { mutableStateOf<Plugin2Record?>(null) }
    var exportTarget by remember { mutableStateOf<Plugin2Record?>(null) }
    var showCreateHub by remember { mutableStateOf(false) }
    var showForgeSheet by remember { mutableStateOf(false) }
    var blankTemplateKind by remember { mutableStateOf<String?>(null) }
    var pendingPackageUri by remember { mutableStateOf<Uri?>(null) }
    var pendingPackageReport by remember { mutableStateOf<NexoAppInspectReport?>(null) }

    val miniApps = remember(facade, rev) { facade.listMiniApps() }
    val toolPlugins = remember(facade, rev) { facade.listToolPlugins() }
    val devDirs = remember(facade, rev) { facade.listDevDirectories() }
    val safeMode = remember(facade, rev) { facade.isSafeMode() }

    val appsListState = rememberLazyListState(
        initialFirstVisibleItemIndex = miniApps.indexOfFirst { it.id == initialPluginId }.coerceAtLeast(0),
    )
    val toolsListState = rememberLazyListState()
    val forgeListState = rememberLazyListState()
    val securityListState = rememberLazyListState()

    fun runOp(action: suspend () -> String) {
        scope.launch {
            busy = true
            errorMessage = null
            try {
                feedback = withContext(Dispatchers.IO) { action() }
            } catch (t: Throwable) {
                errorMessage = t.message ?: "操作失败"
            } finally {
                busy = false
            }
        }
    }

    val packagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            errorMessage = null
            try {
                val report = withContext(Dispatchers.IO) { facade.inspectZipUri(uri) }
                pendingPackageUri = uri
                pendingPackageReport = report
            } catch (t: Throwable) {
                errorMessage = t.message ?: "解析安装包失败"
            } finally {
                busy = false
            }
        }
    }

    val nexusAppExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val rec = exportTarget ?: return@rememberLauncherForActivityResult
        exportTarget = null
        if (uri == null) return@rememberLauncherForActivityResult
        runOp {
            val bytes = facade.exportNexusAppToUri(rec, uri, includeData = true)
            "已导出 ${rec.manifest.name.resolve()} v${rec.version} (${bytes / 1024} KB)"
        }
    }

    fun launchMiniApp(record: Plugin2Record) {
        plugin2PageBlock(record, safeMode)?.let { block ->
            when (block) {
                Plugin2PageBlock.APPROVAL -> blockedLaunchTarget = record
                Plugin2PageBlock.SAFE_MODE -> errorMessage = block.message
                else -> {
                    errorMessage = block.message
                    detailTarget = record
                }
            }
            return
        }
        if (record.id == initialApprovalPluginId && onOpenReviewedPage != null) {
            onOpenReviewedPage()
            return
        }
        val entry = record.manifest.primaryEntryPage()
        if (entry == null) {
            errorMessage = "该 Mini App 未声明入口页面"
            return
        }
        onNavigate(AppRoute.Plugin2Page(record.id, entry, record.manifest.name.resolve()))
    }

    val inEmbeddedSubPage = embedded && embeddedSubPage != null
    EntryBackHandler(enabled = inEmbeddedSubPage) { embeddedSubPage = null }
    val resolvedTitle = when {
        !embedded -> title
        embeddedSubPage == "forge" -> "开发工坊"
        embeddedSubPage == "security" -> "安全与权限"
        else -> title
    }
    val overflowActions = remember(embedded, devDirs.size, centerActions) {
        if (embedded) {
            listOf(
                "开发工坊 (${devDirs.size})" to { embeddedSubPage = "forge" },
                "安全与权限" to { embeddedSubPage = "security" },
            ) + centerActions
        } else {
            centerActions
        }
    }

    val renderMiniApps: LazyListScope.() -> Unit = {
        if (miniApps.isEmpty()) {
            item(key = "empty_miniapps") {
                if (embedded) SmallTitle("微应用 (0)")
                Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("还没有微应用", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "点击右上角 + 创建或安装标杆应用",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        } else {
            item(key = "apps_grid_title") {
                SmallTitle(if (embedded) "微应用 (${miniApps.size})" else "已安装应用 (${miniApps.size})")
            }
            val rows = miniApps.chunked(2)
            rows.forEachIndexed { rowIndex, pair ->
                item(key = "grid_row_$rowIndex") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = pageHorizontal, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { rec ->
                            val liveSpace = remember(rec, residentStatuses, watcherSnapshots, rev) {
                                Plugin2LiveSpaceInspector.inspect(appContext, rec, residentStatuses, watcherSnapshots)
                            }
                            Box(Modifier.weight(1f)) {
                                MiniAppLauncherTile(
                                    record = rec,
                                    safeMode = safeMode,
                                    liveSpace = liveSpace,
                                    onOpenLinuxEnvironment = { onNavigate(AppRoute.LinuxEnvironment) },
                                    onLaunch = { launchMiniApp(rec) },
                                    onInspect = { detailTarget = rec },
                                )
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    val renderToolPlugins: LazyListScope.() -> Unit = {
        if (embedded) {
            item(key = "tools_section_title") {
                SmallTitle("工具插件 (${toolPlugins.size})")
            }
        }
        if (toolPlugins.isEmpty()) {
            item(key = "empty_tools") {
                Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp)) {
                    Text(
                        "暂无工具插件",
                        modifier = Modifier.padding(16.dp),
                        fontSize = 14.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        } else {
            toolPlugins.forEach { rec ->
                item(key = "tool_${rec.id}") {
                    val liveSpace = remember(rec, residentStatuses, watcherSnapshots, rev) {
                        Plugin2LiveSpaceInspector.inspect(appContext, rec, residentStatuses, watcherSnapshots)
                    }
                    ToolPluginRecordCard(
                        record = rec,
                        safeMode = safeMode,
                        snapshots = facade.listSnapshots(rec.id),
                        liveSpace = liveSpace,
                        onOpenLinuxEnvironment = { onNavigate(AppRoute.LinuxEnvironment) },
                        onToggle = { enabled ->
                            runOp {
                                facade.setEnabled(rec.id, enabled)
                                if (enabled) "已启用 ${rec.id}" else "已停用 ${rec.id}"
                            }
                        },
                        onInspect = { detailTarget = rec },
                        onOpenPage = { pagePath, pageTitle ->
                            onNavigate(AppRoute.Plugin2Page(rec.id, pagePath, pageTitle))
                        },
                        onOpenPreferences = { onNavigate(AppRoute.Plugin2Preferences(rec.id)) },
                        onReviewApproval = { detailTarget = rec },
                        onReload = {
                            runOp {
                                val next = facade.reload(rec.id)
                                "热重载完成：${next.id} v${next.version}"
                            }
                        },
                        onRollback = { ver ->
                            runOp {
                                val next = facade.rollback(rec.id, ver)
                                "已回滚至 ${next.id} v${next.version}"
                            }
                        },
                        onLogs = { logsTarget = rec },
                        onUninstall = { uninstallTarget = rec },
                    )
                }
            }
        }
    }

    val renderForge: LazyListScope.() -> Unit = {
        item(key = "showcase_strip") {
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 8.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = MiuixTheme.colorScheme.primary)
                        Text("双标杆示例应用", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    MiniAppShowcaseCatalog.ITEMS.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(smoothShape(14.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.5f))
                                .padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text("${item.title} · ${item.category}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text(item.summary, fontSize = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                            }
                            val key = if (item.id == MiniAppShowcaseCatalog.ID_FIELD_INSPECTION) "field_inspection" else "data_studio"
                            NexoCompactAction("安装", enabled = !busy, onClick = {
                                runOp {
                                    val installed = facade.installShowcaseApp(key)
                                    "已安装 ${installed.manifest.name.resolve()} v${installed.version}"
                                }
                            })
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NexoCompactAction("新建空白 Mini App", enabled = !busy, onClick = {
                            blankTemplateKind = "mini-app"
                        })
                        NexoCompactAction("新建无界面工具插件", enabled = !busy, onClick = {
                            blankTemplateKind = "tool-only"
                        })
                    }
                }
            }
        }

        item(key = "dev_root_card") {
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("本地开发目录", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(facade.devRootPath(), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        }

        devDirs.forEach { dir ->
            item(key = dir.absolutePath) {
                val report = remember(dir, rev) { facade.validateDevDirectory(dir) }
                Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            report.manifest?.name?.resolve() ?: dir.name,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "${report.manifest?.id ?: "未校验"} · ${if (report.ok) "体检通过 (${report.manifest?.appType})" else "存在 ${report.errors.size} 个错误"}",
                            fontSize = 12.sp,
                            color = if (report.ok) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error,
                        )
                        if (!report.ok) {
                            Text(report.errors.joinToString("\n"), fontSize = 11.sp, color = MiuixTheme.colorScheme.error)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NexoCompactAction(
                                text = "安装 / 热更新",
                                enabled = !busy && report.ok,
                                onClick = {
                                    runOp {
                                        val installed = facade.installFromDevDir(dir)
                                        "已安装：${installed.id} v${installed.version}${if (installed.approved) "" else "，待在详情批准"}"
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    val renderSecurity: LazyListScope.() -> Unit = {
        item(key = "safe_mode") {
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.Security, contentDescription = null, tint = MiuixTheme.colorScheme.primary)
                            Text("全局安全模式", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "暂停全部微应用与扩展，保留数据",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    Switch(
                        checked = safeMode,
                        onCheckedChange = { next -> facade.setSafeMode(next) },
                    )
                }
            }
        }
        item(key = "isolation_arch") {
            Plugin2IsolationArchCard()
        }
        item(key = "audit_header") {
            SmallTitle("实时能力审计日志 (${auditLogs.size})")
        }
        if (auditLogs.isEmpty()) {
            item(key = "audit_empty") {
                Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                    Text(
                        "暂无审计记录",
                        modifier = Modifier.padding(14.dp),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        } else {
            auditLogs.take(40).forEach { entry ->
                item(key = "audit_${entry.id}") {
                    Plugin2AuditLogRowCard(entry)
                }
            }
        }
    }

    MiuixScaffoldPage(
        title = resolvedTitle,
        compactTitle = true,
        listState = when {
            embedded && embeddedSubPage == "forge" -> forgeListState
            embedded && embeddedSubPage == "security" -> securityListState
            embedded -> appsListState
            tab == 0 -> appsListState
            tab == 1 -> toolsListState
            tab == 2 -> forgeListState
            else -> securityListState
        },
        onBack = { if (inEmbeddedSubPage) embeddedSubPage = null else onBack() },
        aboveContent = {
            Column {
                if (!inEmbeddedSubPage) {
                    aboveContent()
                }
                if (!embedded) {
                    val subTabs = listOf(
                        "我的应用 (${miniApps.size})",
                        "工具插件 (${toolPlugins.size})",
                        "开发工坊 (${devDirs.size})",
                        "安全与权限",
                    )
                    NexoSettingsTabs(
                        tabs = subTabs,
                        selectedTab = tab,
                        onTabSelected = { tab = it },
                    )
                }
                if (busy) {
                    Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.Center) {
                        InfiniteProgressIndicator(size = 20.dp)
                    }
                }
                feedback?.let {
                    Text(
                        it,
                        color = MiuixTheme.colorScheme.primary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp),
                    )
                }
                errorMessage?.let {
                    Text(
                        it,
                        color = MiuixTheme.colorScheme.error,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp),
                    )
                }
            }
        },
        actions = {
            if (!inEmbeddedSubPage) {
                IconButton(
                    enabled = !busy,
                    onClick = { packagePicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                ) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = "导入 .nexusapp / .zip")
                }
                IconButton(
                    enabled = !busy,
                    onClick = { showCreateHub = true },
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = "创建或安装应用")
                }
                CapabilityCenterOverflowButton(actions = overflowActions, enabled = !busy)
            }
        },
    ) {
        if (embedded) {
            when (embeddedSubPage) {
                "forge" -> renderForge()
                "security" -> renderSecurity()
                else -> {
                    renderMiniApps()
                    renderToolPlugins()
                }
            }
        } else {
            when (tab) {
                0 -> renderMiniApps()
                1 -> renderToolPlugins()
                2 -> renderForge()
                else -> renderSecurity()
            }
        }
    }

    // ---- 1. Create Hub Sheet ----
    if (showCreateHub) {
        WindowDialog(
            show = true,
            title = "创造或导入扩展",
            onDismissRequest = { showCreateHub = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CreateOptionTile(
                    icon = Icons.Rounded.AutoAwesome,
                    title = "用自然语言创造（App Forge）",
                    subtitle = "描述需求自动生成应用或工具",
                    onClick = {
                        showCreateHub = false
                        showForgeSheet = true
                    },
                )
                CreateOptionTile(
                    icon = Icons.Rounded.VerifiedUser,
                    title = "一键体验双标杆应用",
                    subtitle = "安装工程巡检通与数析工作台",
                    onClick = {
                        showCreateHub = false
                        runOp {
                            val installed = facade.installBothShowcases()
                            "已安装 ${installed.joinToString("、") { it.manifest.name.resolve() }}"
                        }
                    },
                )
                CreateOptionTile(
                    icon = Icons.Rounded.FileUpload,
                    title = "导入 .nexusapp / .zip 安装包",
                    subtitle = "安装前校验权限清单",
                    onClick = {
                        showCreateHub = false
                        packagePicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                )
                CreateOptionTile(
                    icon = Icons.Rounded.Apps,
                    title = "新建空白工程骨架",
                    subtitle = "创建 Mini App 或工具目录",
                    onClick = {
                        showCreateHub = false
                        blankTemplateKind = "mini-app"
                    },
                )
            }
        }
    }

    // ---- 2. Natural-Language App Forge Sheet ----
    if (showForgeSheet) {
        var requirement by remember { mutableStateOf("") }
        var forgeMode by remember { mutableIntStateOf(Plugin2ForgePromptBuilder.MODE_AUTO) }
        var selectedRecipeId by remember { mutableStateOf<String?>(null) }
        WindowDialog(
            show = true,
            title = "Nexo App Forge",
            summary = "选择活体配方或描述需求",
            onDismissRequest = { showForgeSheet = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                ) {
                    Plugin2ForgePromptBuilder.LIVE_SPACE_RECIPES.forEach { recipe ->
                        NexoChoiceChip(
                            text = recipe.label,
                            selected = selectedRecipeId == recipe.id,
                            onClick = {
                                selectedRecipeId = recipe.id
                                forgeMode = Plugin2ForgePromptBuilder.MODE_LIVE_SPACE
                                requirement = recipe.defaultRequirement
                            },
                        )
                    }
                }
                TextField(
                    value = requirement,
                    onValueChange = { requirement = it },
                    label = "功能需求",
                    supportingText = "例如：价格追踪 / 行程看板 / 离线录音转写",
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    listOf("智能判断", "Mini App", "无界面工具", "活体微应用").forEachIndexed { idx, label ->
                        NexoCompactAction(
                            text = label,
                            selected = forgeMode == idx,
                            onClick = {
                                forgeMode = idx
                                if (idx != Plugin2ForgePromptBuilder.MODE_LIVE_SPACE) selectedRecipeId = null
                            },
                        )
                    }
                }
                MiuixDialogActions(
                    confirmText = if (onLaunchForgePrompt != null) "开始创造" else "复制指令",
                    confirmEnabled = requirement.isNotBlank(),
                    onCancel = { showForgeSheet = false },
                    onConfirm = {
                        val prompt = Plugin2ForgePromptBuilder.buildPrompt(requirement, forgeMode, selectedRecipeId)
                        showForgeSheet = false
                        if (onLaunchForgePrompt != null) {
                            onLaunchForgePrompt.invoke(prompt)
                        } else {
                            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Nexo App Forge", prompt))
                            feedback = "已复制 Forge 指令"
                        }
                    },
                )
            }
        }
    }

    // ---- 3. Clean Blank Project Dialog ----
    blankTemplateKind?.let { initialKind ->
        var kind by remember(initialKind) { mutableStateOf(initialKind) }
        var titleInput by remember { mutableStateOf("") }
        var idInput by remember { mutableStateOf("dev.my_${(System.currentTimeMillis() / 1000) % 10000}") }
        WindowDialog(
            show = true,
            title = "新建工程骨架",
            summary = "在 dev/ 下创建空白项目",
            onDismissRequest = { blankTemplateKind = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    NexoCompactAction("Mini App", selected = kind == "mini-app", onClick = { kind = "mini-app" })
                    NexoCompactAction("活体微应用", selected = kind == "live-space", onClick = { kind = "live-space" })
                    NexoCompactAction("QuickJS 工具", selected = kind == "tool-only", onClick = { kind = "tool-only" })
                    NexoCompactAction("Python 工具", selected = kind == "python-tool", onClick = { kind = "python-tool" })
                    NexoCompactAction("Node 工具", selected = kind == "node-tool", onClick = { kind = "node-tool" })
                }
                TextField(
                    value = titleInput,
                    onValueChange = { titleInput = it },
                    label = "显示名称",
                    supportingText = "例如：巡检清单",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = idInput,
                    onValueChange = { idInput = it.trim() },
                    label = "唯一 ID",
                    supportingText = "例如：dev.inspection_list",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MiuixDialogActions(
                    confirmText = "创建",
                    confirmEnabled = titleInput.isNotBlank() && idInput.contains('.'),
                    onCancel = { blankTemplateKind = null },
                    onConfirm = {
                        val chosenKind = kind
                        val cleanTitle = titleInput.trim()
                        val cleanId = idInput.trim()
                        blankTemplateKind = null
                        runOp {
                            val dir = facade.createCleanProject(cleanId, cleanTitle, chosenKind)
                            if (embedded) embeddedSubPage = "forge" else tab = 2
                            "已在 dev/${dir.name} 创建干净骨架（请补充真实业务后安装）"
                        }
                    },
                )
            }
        }
    }

    // ---- 4. Pre-Install .nexusapp / .zip Security Audit Review Dialog ----
    val inspectUri = pendingPackageUri
    val inspectReport = pendingPackageReport
    if (inspectUri != null && inspectReport != null) {
        Plugin2SecurityAuditDialog(
            report = inspectReport,
            onDismiss = {
                pendingPackageUri = null
                pendingPackageReport = null
            },
            onConfirmInstall = {
                val uri = inspectUri
                pendingPackageUri = null
                pendingPackageReport = null
                runOp {
                    val installed = facade.installFromZipUri(uri)
                    "已安装 ${installed.manifest.name.resolve()} v${installed.version}"
                }
            },
        )
    }

    // ---- 5. Mini App Detail, Permissions, Upgrade/Rollback & Export Sheet ----
    detailTarget?.let { target ->
        val fresh = remember(target.id, rev) {
            facade.listAllRecords().firstOrNull { it.id == target.id } ?: target
        }
        val permStates = remember(fresh, permRev) { facade.permissionStates(fresh) }
        val storage = remember(fresh, rev) { facade.storageSummary(fresh.id) }
        val snapshots = remember(fresh, rev) { facade.listSnapshots(fresh.id) }
        val liveSpace = remember(fresh, residentStatuses, watcherSnapshots, rev) {
            Plugin2LiveSpaceInspector.inspect(appContext, fresh, residentStatuses, watcherSnapshots)
        }
        Plugin2DetailDialog(
            fresh = fresh,
            permStates = permStates,
            storage = storage,
            snapshots = snapshots,
            busy = busy,
            liveSpace = liveSpace,
            onOpenLinuxEnvironment = {
                detailTarget = null
                onNavigate(AppRoute.LinuxEnvironment)
            },
            onRefreshWatchers = {
                runOp {
                    val outcomes = Plugin2LiveSpaceInspector.refreshPluginWatchers(appContext, fresh.id)
                    val okCount = outcomes.count { it.ok && it.skippedReason == null }
                    "已刷新 $okCount/${outcomes.size} 项"
                }
            },
            onToggleEnabled = { next ->
                runOp {
                    facade.setEnabled(fresh.id, next)
                    if (next) "已启用 ${fresh.id}" else "已停用 ${fresh.id}"
                }
            },
            onReviewApproval = { approvalTarget = fresh },
            onTogglePermission = { cap, next -> facade.setPermissionGrant(fresh.id, cap, next) },
            onUpgradeShowcaseV2 = {
                detailTarget = null
                runOp {
                    val next = facade.installShowcaseApp("field_inspection_v2")
                    "已无损升级 ${next.manifest.name.resolve()} 至 v${next.version}（保留历史 SQLite 工单）"
                }
            },
            onRollback = { ver ->
                detailTarget = null
                runOp {
                    val next = facade.rollback(fresh.id, ver)
                    "已回滚 ${next.manifest.name.resolve()} 至 v${next.version}"
                }
            },
            onExport = {
                detailTarget = null
                exportTarget = fresh
                nexusAppExportLauncher.launch("${fresh.id}-v${fresh.version}.nexusapp")
            },
            onLogs = {
                detailTarget = null
                logsTarget = fresh
            },
            onOpenPreferences = {
                detailTarget = null
                onNavigate(AppRoute.Plugin2Preferences(fresh.id))
            },
            onUninstall = {
                detailTarget = null
                uninstallTarget = fresh
            },
            onLaunch = {
                detailTarget = null
                launchMiniApp(fresh)
            },
            onDismiss = { detailTarget = null },
        )
    }

    blockedLaunchTarget?.let { target ->
        WindowDialog(
            show = true,
            title = target.manifest.name.resolve(),
            summary = PLUGIN2_APPROVAL_REQUIRED_MESSAGE,
            onDismissRequest = { blockedLaunchTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = "去批准",
                onCancel = { blockedLaunchTarget = null },
                onConfirm = {
                    blockedLaunchTarget = null
                    detailTarget = target
                },
            )
        }
    }

    approvalTarget?.let { reviewed ->
        WindowDialog(
            show = true,
            title = "批准高敏能力",
            summary = "${reviewed.manifest.name.resolve()} · ${reviewed.id} · v${reviewed.version}",
            onDismissRequest = { approvalTarget = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                plugin2ApprovalScopeLines(reviewed).forEach { line -> Text(line, fontSize = 13.sp) }
                Text("系统权限和应用内各项授权仍需分别确认。", fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                MiuixDialogActions(
                    confirmText = "确认批准",
                    confirmEnabled = !busy,
                    onCancel = { approvalTarget = null },
                    onConfirm = {
                        approvalTarget = null
                        runOp {
                            facade.approveInstallation(reviewed)
                            "已批准 ${reviewed.manifest.name.resolve()}"
                        }
                    },
                )
            }
        }
    }

    // ---- 6. Logs Dialog ----
    logsTarget?.let { target ->
        val logs = facade.logsFor(target.id)
        val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
        WindowDialog(
            show = true,
            title = "${target.manifest.name.resolve()} · 运行日志",
            summary = if (logs.isEmpty()) "暂无日志记录" else logs.takeLast(20).joinToString("\n") {
                "[${fmt.format(Date(it.timestamp))}] ${it.level}: ${it.message}"
            },
            onDismissRequest = { logsTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = "清空日志",
                onCancel = { logsTarget = null },
                onConfirm = {
                    facade.clearLogs(target.id)
                    logsTarget = null
                },
            )
        }
    }

    // ---- 7. Uninstall Confirmation Dialog ----
    uninstallTarget?.let { target ->
        WindowDialog(
            show = true,
            title = "彻底卸载？",
            summary = "卸载 ${target.manifest.name.resolve()} 并清理其数据与授权？",
            onDismissRequest = { uninstallTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = "彻底卸载",
                destructive = true,
                onCancel = { uninstallTarget = null },
                onConfirm = {
                    val victim = target
                    uninstallTarget = null
                    runOp {
                        facade.uninstallApp(victim.id)
                        "已卸载并清理 ${victim.id}"
                    }
                },
            )
        }
    }
}
