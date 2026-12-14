package io.github.mangi.nexo.ui.screens.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.mangi.nexo.data.repository.*
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.BackupScanReport
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun DataBackupScreen(
    context: Context,
    onBack: () -> Unit,
    onExport: suspend (OutputStream, String?, (NexoBackupProgress) -> Unit, NexoBackupOptions) -> NexoBackupSummary,
    onImport: suspend (InputStream, String?, (String) -> Unit) -> NexoBackupSummary,
    onImportEta: suspend (InputStream, String?, (String) -> Unit) -> NexoBackupSummary,
    model: BackupViewModel = viewModel(),
) {
    val app = context.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val vm = model
    val scope = rememberCoroutineScope()
    var options by vm.optionsState
    var auto by remember { mutableStateOf(AutoBackupStore.read(app)) }
    val backupStatusFlow = remember(app) { AutoBackupStore.observeStatus(app) }
    val backupSettingsFlow = remember(app) { AutoBackupStore.observeSettings(app) }
    val autoStatusSnapshot by backupStatusFlow.collectAsStateWithLifecycle(
        initialValue = remember(app) { AutoBackupStore.status(app) to AutoBackupStore.lastSuccess(app) },
    )
    val (autoStatus, lastAutoSuccess) = autoStatusSnapshot
    val currentAutoSettings by backupSettingsFlow.collectAsStateWithLifecycle(initialValue = auto)
    LaunchedEffect(currentAutoSettings) { auto = currentAutoSettings }
    val activityFlow = remember(app) { AutoBackupScheduler.observeActivity(app) }
    val autoActivity by activityFlow.collectAsStateWithLifecycle(initialValue = AutoBackupActivity())
    var backupDirectoryGranted by remember { mutableStateOf(false) }
    var exportDialog by vm.exportDialogState
    var importUri by vm.importUriState
    var etaImport by remember { mutableStateOf(false) }
    var importDialog by vm.importDialogState
    var autoPasswordDialog by remember { mutableStateOf(false) }
    var autoEncrypted by remember { mutableStateOf(AutoBackupPassword.configured(app)) }
    var restartRequested by remember { mutableStateOf(false) }
    var preview by vm.previewState
    var importSha256 by vm.importSha256State
    var password by vm.passwordState
    var optionalEncryptEnabled by remember { mutableStateOf(false) }
    var destinationPassword by vm.destinationPasswordState
    var selectedOptions by vm.selectedOptionsState
    var exportPasswordRequired by remember { mutableStateOf(false) }
    var checkingExportPolicy by remember { mutableStateOf(false) }
    var exportPolicyError by remember { mutableStateOf<String?>(null) }
    var autoPasswordRequired by remember { mutableStateOf(false) }
    var pendingAutoSettings by remember { mutableStateOf<AutoBackupSettings?>(null) }
    var pendingAutoExpected by remember { mutableStateOf<AutoBackupSettings?>(null) }
    var passwordExpected by remember { mutableStateOf<AutoBackupSettings?>(null) }
    var savingAuto by remember { mutableStateOf(false) }
    val localBusy = vm.operation != null || savingAuto
    val busy = localBusy || autoActivity.running
    val pending = vm.pendingRestart
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    val backupListState = rememberLazyListState()
    val automaticListState = rememberLazyListState()
    LaunchedEffect(selectedTab) { if (selectedTab !in 0..1) selectedTab = 0 }
    val listState = if (selectedTab == 1) automaticListState else backupListState
    EntryBackHandler(enabled = localBusy) { vm.status = "正在处理备份，可先取消操作再返回" }

    LaunchedEffect(app, auto.options.includeNotepad) {
        vm.scan(app, includeNotepad = auto.options.includeNotepad)
    }
    LaunchedEffect(vm.operation) {
        vm.pendingRestart = withContext(Dispatchers.IO) { NexoFullBackupArchive.hasPendingRestore(app) }
        if (vm.pendingRestart && vm.operation == null) vm.status = "备份已暂存，请重启完成恢复"
        if (vm.status == null && vm.operation == null) vm.status = withContext(Dispatchers.IO) { NexoFullBackupArchive.restoreResult(app) }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, app, auto.tree) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) scope.launch {
                backupDirectoryGranted = withContext(Dispatchers.IO) { backupDirectoryGrantValid(app, auto.tree) }
                autoEncrypted = AutoBackupPassword.configured(app)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(exportDialog, options) {
        if (!exportDialog) return@LaunchedEffect
        checkingExportPolicy = true; exportPolicyError = null
        try {
            exportPasswordRequired = NexoBackupOperations.requiresPassword(app, options)
            if (exportPasswordRequired) optionalEncryptEnabled = true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            exportPolicyError = "无法检查备份凭据，请稍后重试"
        } finally {
            checkingExportPolicy = false
        }
    }
    LaunchedEffect(auto.options) {
        try { autoPasswordRequired = NexoBackupOperations.requiresPassword(app, auto.options) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { autoPasswordRequired = true }
    }
    LaunchedEffect(auto.tree) {
        backupDirectoryGranted = withContext(Dispatchers.IO) { backupDirectoryGrantValid(app, auto.tree) }
    }

    fun saveAuto(value: AutoBackupSettings, expected: AutoBackupSettings = auto) {
        if (savingAuto) return
        savingAuto = true
        scope.launch {
            try {
                if (withContext(Dispatchers.IO) { AutoBackupStore.read(app) } != expected) {
                    auto = withContext(Dispatchers.IO) { AutoBackupStore.read(app) }
                    vm.status = "自动备份设置已更改，请核对后重试"
                    return@launch
                }
                val required = NexoBackupOperations.requiresPassword(app, value.options)
                autoPasswordRequired = required
                if (value.enabled && required && !autoEncrypted) {
                    pendingAutoSettings = value; pendingAutoExpected = expected; password = ""; autoPasswordDialog = true
                } else {
                    auto = withContext(Dispatchers.IO) { AutoBackupSettingsRepository.saveFromUi(app, expected, value) }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                vm.status = failure.message ?: "设置保存失败"
            } finally {
                savingAuto = false
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val secret = destinationPassword
        destinationPassword = null
        if (uri != null) vm.start(BackupOperation.EXPORT) { progress ->
            val summary = NexoBackupDocumentExport.export(app, uri, secret, progress) { output, pass, update ->
                onExport(output, pass, update, selectedOptions)
            }
            formatBackupExportResult(summary, vm.scanReport)
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { etaImport = false; importUri = uri; password = ""; preview = null; importSha256 = null; importDialog = true }
    }
    val etaImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { etaImport = true; importUri = uri; password = ""; preview = null; importSha256 = null; importDialog = true }
    }
    val directoryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) try {
            app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            saveAuto(auto.copy(tree = uri.toString()))
        } catch (_: Exception) { vm.status = "目录授权失败，请重新选择可写目录" }
    }

    MiuixScaffoldPage(
        title = "备份与恢复",
        onBack = { if (!localBusy) onBack() else vm.status = "正在处理备份，可先取消操作再返回" },
        listState = listState,
        aboveContent = {
            Column {
                NexoSegmentedTabs(
                    tabs = listOf("手动与配置", "自动计划"),
                    selectedTabIndex = selectedTab,
                    onTabSelected = { selectedTab = it },
                    modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp),
                )
                if (pending) {
                    Card(Modifier.padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                        ArrowPreference(
                            title = "重启完成恢复",
                            summary = "换机恢复数据已校验并暂存",
                            enabled = !restartRequested && !busy,
                            startAction = { PreferenceIcon(Icons.Rounded.RestartAlt, NexoIconTone.DATA) },
                            onClick = {
                                if (!restartRequested) {
                                    restartRequested = true
                                    try {
                                        context.startActivity(
                                            Intent(context, BackupRestartActivity::class.java)
                                                .putExtra("previous_pid", Process.myPid())
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    } catch (failure: Exception) {
                                        restartRequested = false
                                        vm.status = failure.message ?: "无法启动恢复重启，请手动关闭并重新打开 Nexo"
                                    }
                                }
                            },
                        )
                    }
                }
                vm.progress?.let { progress -> BackupProgressBanner(context = app, progress = progress, onCancel = vm::cancel) }
                if (autoActivity.running && vm.operation == null) BackupStatusBanner("目录备份正在进行，请稍候")
                vm.status?.let { BackupStatusBanner(it) }
            }
        },
        overlay = {
            if (autoPasswordDialog) WindowDialog(
                show = true,
                title = "目录备份密码",
                summary = "密码加密保存在本机，换机恢复时需要输入。",
                onDismissRequest = { autoPasswordDialog = false; password = ""; pendingAutoSettings = null; pendingAutoExpected = null; passwordExpected = null },
            ) {
                PasswordInput(password, { password = it }, required = autoPasswordRequired)
                MiuixDialogActions(
                    confirmText = "保存",
                    cancelText = "取消",
                    confirmEnabled = password.isNotEmpty() || !autoPasswordRequired || (!auto.enabled && pendingAutoSettings == null),
                    onCancel = { autoPasswordDialog = false; password = ""; pendingAutoSettings = null; pendingAutoExpected = null; passwordExpected = null },
                    onConfirm = {
                        val newPassword = password
                        val pendingAuto = pendingAutoSettings
                        val expected = pendingAutoExpected ?: passwordExpected ?: auto
                        autoPasswordDialog = false; password = ""; pendingAutoSettings = null; pendingAutoExpected = null; passwordExpected = null
                        savingAuto = true
                        scope.launch {
                            try {
                                if (pendingAuto != null) auto = AutoBackupSettingsRepository.saveFromUi(app, expected, pendingAuto, newPassword)
                                else AutoBackupSettingsRepository.savePasswordFromUi(app, expected, newPassword)
                                autoEncrypted = AutoBackupPassword.configured(app)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                vm.status = failure.message ?: "密码保存失败，请重试"
                            } finally {
                                savingAuto = false
                            }
                        }
                    },
                )
            }

            if (exportDialog) {
                val report = vm.scanReport
                val estBytes = if (options.format == NexoBackupFormat.FULL && report != null) {
                    report.estimatedBytes(options.selectedModules)
                } else null
                val hasSelection = if (options.format == NexoBackupFormat.FULL) {
                    options.selectedModules.isNotEmpty()
                } else options.contents.isNotEmpty()
                val effectiveEncrypt = exportPasswordRequired || optionalEncryptEnabled
                WindowDialog(
                    show = true,
                    title = "步骤 3/3 · 加密与导出",
                    onDismissRequest = { exportDialog = false; password = "" },
                ) {
                    Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            buildString {
                                append(options.format.title)
                                if (options.format == NexoBackupFormat.FULL) {
                                    append(" · 已选 ${options.selectedModules.size}/${BackupModuleId.entries.size} 个模块")
                                }
                                if (estBytes != null) append(" · 约 ${Formatter.formatShortFileSize(app, estBytes)}")
                            },
                            style = MiuixTheme.textStyles.body2,
                        )
                        if (options.format == NexoBackupFormat.FULL) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                BackupModuleId.entries.filter { it in options.selectedModules }.forEach { mod ->
                                    val hasSecret = report?.module(mod)?.hasSecrets == true
                                    TagChip(
                                        text = if (hasSecret) "${mod.title} · 含凭据" else mod.title,
                                        tone = if (hasSecret) TagChipTone.Emphasized else TagChipTone.Normal,
                                    )
                                }
                            }
                        }
                        SmallTitle("加密策略")
                        if (exportPasswordRequired) {
                            Text(
                                "含凭据，需密码加密导出。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.primary,
                            )
                            PasswordInput(password, { password = it }, required = true)
                        } else {
                            SwitchPreference(
                                title = "启用密码加密（可选）",
                                checked = optionalEncryptEnabled,
                                onCheckedChange = { enabled ->
                                    optionalEncryptEnabled = enabled
                                    if (!enabled) password = ""
                                },
                            )
                            if (optionalEncryptEnabled) {
                                PasswordInput(password, { password = it }, required = true)
                            }
                        }
                        exportPolicyError?.let {
                            Text(it, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error)
                        }
                    }
                    MiuixDialogActions(
                        confirmText = "选择位置",
                        cancelText = "取消",
                        confirmEnabled = hasSelection && !checkingExportPolicy && exportPolicyError == null &&
                            (!effectiveEncrypt || password.isNotEmpty()),
                        onCancel = { exportDialog = false; password = "" },
                        onConfirm = {
                            selectedOptions = options.validated()
                            destinationPassword = if (effectiveEncrypt) password.takeIf(String::isNotEmpty) else null
                            val suffix = if (destinationPassword != null && options.format == NexoBackupFormat.JSON) {
                                NexoBackupFormat.FULL.suffix
                            } else options.format.suffix
                            password = ""; exportDialog = false
                            exportLauncher.launch("Nexo-backup-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}$suffix")
                        },
                    )
                }
            }

            if (importDialog) {
                val inspected = preview
                val effectiveEtaMerge = etaImport || inspected?.legacySource == true
                WindowDialog(
                    show = true,
                    title = if (inspected == null) "校验备份"
                    else if (inspected.inspectionOnly) "查看备份"
                    else if (effectiveEtaMerge) "确认合并导入"
                    else "确认恢复",
                    onDismissRequest = { importDialog = false; password = ""; preview = null },
                ) {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (inspected == null) {
                        Text("先校验清单与 SHA-256，通过后再确认恢复。", style = MiuixTheme.textStyles.footnote1)
                        PasswordInput(password, { password = it })
                    } else {
                        SmallTitle("备份来源与加密")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            TagChip(
                                if (inspected.legacySource || inspected.inspectionOnly) "旧版备份"
                                else listOfNotNull("Nexo", inspected.sourceVersionName).joinToString(" "),
                                TagChipTone.Emphasized,
                            )
                            TagChip(if (inspected.encrypted) "AES-256-GCM 已加密" else "未加密")
                        }
                        SmallTitle("包含模块与条目")
                        if (inspected.selectedModules.isNotEmpty()) {
                            BackupModuleId.entries.filter { it in inspected.selectedModules }.forEach { mod ->
                                val count = inspected.moduleItemCounts[mod] ?: 0
                                val bytes = inspected.moduleBytes[mod] ?: 0L
                                Text(
                                    "• ${mod.title}：$count 项 · ${Formatter.formatShortFileSize(app, bytes)}",
                                    style = MiuixTheme.textStyles.footnote1,
                                )
                            }
                        } else {
                            Text(inspected.includedContents.joinToString("、") { it.title }, style = MiuixTheme.textStyles.body2)
                        }
                        Text(
                            formatBackupInspectMetrics(inspected),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        if (effectiveEtaMerge && inspected.fullArchive) {
                            Text(
                                "完整包已校验。此迁移会合并导入逻辑备份中的模型配置、会话、角色与记忆，Eta 私有应用文件不会覆盖 Nexo 数据。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        SmallTitle(if (effectiveEtaMerge) "合并方式" else "恢复影响")
                        Text(
                            if (inspected.inspectionOnly) {
                                "仅可查看，不可恢复。"
                            } else if (effectiveEtaMerge) {
                                "合并导入 Eta 的模型、会话、角色与记忆，完整保留 Nexo 现有的会话、模型与配置，不覆盖已有数据，无需重启。"
                            } else if (inspected.fullArchive) {
                                "仅替换备份内模块，保留 Linux 镜像与本地模型；完成后需重启。"
                            } else {
                                "仅替换所含数据类别。"
                            },
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                }
                MiuixDialogActions(
                    confirmText = if (inspected == null) "开始校验" else if (effectiveEtaMerge) "合并导入" else "恢复数据",
                    cancelText = "取消",
                    confirmEnabled = inspected?.inspectionOnly != true,
                    destructive = inspected != null && !effectiveEtaMerge,
                    onCancel = { importDialog = false; password = ""; preview = null },
                    onConfirm = {
                        val uri = importUri ?: return@MiuixDialogActions
                        importDialog = false
                        if (inspected == null) vm.start(BackupOperation.INSPECT) { progress ->
                            preview = NexoBackupDocumentImport.read(app, uri, progress, onSnapshot = { importSha256 = it }) {
                                if (etaImport) EtaBackupMigration.inspect(app, it, password.takeIf(String::isNotEmpty))
                                else NexoFullBackupArchive.inspect(
                                    context = app,
                                    input = it,
                                    password = password.takeIf(String::isNotEmpty),
                                    onPhase = { phase -> progress(NexoBackupProgress(phase)) },
                                )
                            }
                            importDialog = true
                            if (preview?.inspectionOnly == true) "旧版备份已校验，仅可查看" else "备份校验通过，请确认恢复内容"
                        } else {
                            val secret = password.takeIf(String::isNotEmpty); val inspectedHash = importSha256
                            password = ""; preview = null
                            vm.start(BackupOperation.IMPORT) { update ->
                                checkNotNull(inspectedHash) { "预览信息已失效，请重新选择备份" }
                                val summary = NexoBackupDocumentImport.read(app, uri, update, expectedSha256 = inspectedHash) { input ->
                                    if (effectiveEtaMerge) onImportEta(input, secret) { update(NexoBackupProgress(it)) } else onImport(input, secret) { update(NexoBackupProgress(it)) }
                                }
                                vm.pendingRestart = summary.restartRequired
                                formatBackupImportResult(summary)
                            }
                        }
                    },
                )
            }
            }
        },
    ) {
        if (selectedTab == 0) item(key = "actions") {
            SmallTitle("换机备份与恢复")
            Row(
                Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 2.dp).padding(bottom = NexoUiMetrics.groupGap),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BackupActionTile(
                    title = "手动备份",
                    caption = if (isExportOperation(vm.operation)) "正在导出" else "已选 ${auto.options.selectedModules.size} 个模块",
                    icon = Icons.Rounded.Upload,
                    tone = NexoIconTone.DATA,
                    enabled = !busy && !pending,
                    busy = isExportOperation(vm.operation),
                    onClick = {
                        options = auto.options
                        password = ""
                        optionalEncryptEnabled = vm.scanReport?.requiresPassword(auto.options.selectedModules) == true
                        exportDialog = true
                    },
                    modifier = Modifier.weight(1f),
                )
                BackupActionTile(
                    title = "恢复数据",
                    caption = if (isImportOperation(vm.operation)) "正在校验或恢复" else "支持 Nexo / Eta 加密包",
                    icon = Icons.Rounded.Download,
                    tone = NexoIconTone.SYSTEM,
                    enabled = !busy && !pending,
                    busy = isImportOperation(vm.operation),
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                )
            }
            EtaMigrationGuideCard(
                enabled = !busy && !pending,
                onOpenImport = { etaImportLauncher.launch(arrayOf("*/*")) },
            )
        }
        if (selectedTab == 0) item(key = "switch_phone_modules") {
            SwitchPhoneModuleSelectorCard(
                context = app,
                options = auto.options,
                scanReport = vm.scanReport,
                scanning = vm.scanning,
                scanError = vm.scanError,
                enabled = !busy && !pending,
                onRescan = { vm.scan(app, includeNotepad = auto.options.includeNotepad) },
                onOptionsChange = { saveAuto(auto.copy(options = it)) },
            )
        }
        if (selectedTab == 1) item(key = "backup_overview") {
            BackupOverviewCard(
                auto = auto,
                autoStatus = when {
                    autoActivity.running -> "正在自动备份"
                    autoActivity.immediatePending && backupStatusKind(autoStatus) == BackupStatusKind.ERROR -> autoStatus
                    autoActivity.immediatePending -> "备份已安排，等待系统执行"
                    else -> autoStatus
                },
                autoEncrypted = autoEncrypted,
                autoPasswordRequired = autoPasswordRequired,
                lastSuccess = lastAutoSuccess,
                directoryGranted = backupDirectoryGranted,
            )
        }
        if (selectedTab == 1) item(key = "directory_settings") {
            BackupGroup(
                title = "目录备份设置",
                icon = Icons.Rounded.Shield,
                tone = NexoIconTone.SYSTEM,
                status = when {
                    !backupDirectoryGranted -> "未选目录"
                    autoEncrypted -> "已加密"
                    autoPasswordRequired -> "需设密码"
                    else -> "未加密"
                },
            ) {
                ArrowPreference(
                    title = "备份目录",
                    summary = if (auto.tree.isNotBlank() && !backupDirectoryGranted) "目录授权已失效，请重新选择" else backupDirectoryLabel(auto.tree),
                    enabled = !busy && !pending,
                    onClick = { directoryLauncher.launch(auto.tree.takeIf(String::isNotBlank)?.let(Uri::parse)) },
                )
                val keepOptions = (1..30).map { "最近 $it 份" }
                DialogChoicePreference(
                    title = "保留份数",
                    value = keepOptions[auto.keep - 1],
                    options = keepOptions,
                    selectedIndex = auto.keep - 1,
                    enabled = !busy && !pending,
                    onSelectedIndexChange = { saveAuto(auto.copy(keep = it + 1)) },
                )
                ArrowPreference(
                    title = "目录备份加密",
                    summary = if (autoEncrypted) "已设置密码" else if (autoPasswordRequired) "需设置密码" else "未设置",
                    enabled = !busy && !pending,
                    onClick = { password = ""; passwordExpected = auto; autoPasswordDialog = true },
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                    NexoCompactAction(
                        text = if (autoActivity.immediatePending) "已安排备份" else "立即备份一次",
                        icon = Icons.Rounded.Backup,
                        enabled = !busy && !pending && backupDirectoryGranted && !autoActivity.immediatePending,
                        onClick = { AutoBackupScheduler.enqueue(app) },
                    )
                }
            }
        }
        if (selectedTab == 1) item(key = "automatic_schedule") {
            BackupGroup("备份计划", Icons.Rounded.Schedule, NexoIconTone.AUTOMATION, if (auto.enabled) "已启用" else "未启用") {
                SwitchPreference(
                    title = "定期备份",
                    summary = if (!backupDirectoryGranted) "请先选择备份目录" else null,
                    checked = auto.enabled,
                    enabled = !busy && !pending && (auto.enabled || backupDirectoryGranted),
                    onCheckedChange = { saveAuto(auto.copy(enabled = it)) },
                )
                SwitchPreference(title = "仅充电时备份", checked = auto.chargingOnly, enabled = !busy && !pending, onCheckedChange = { saveAuto(auto.copy(chargingOnly = it)) })
                SwitchPreference(title = "仅非计费网络", checked = auto.unmeteredOnly, enabled = !busy && !pending, onCheckedChange = { saveAuto(auto.copy(unmeteredOnly = it)) })
                val dayOptions = (1..30).map { "每 $it 天" }
                DialogChoicePreference(title = "备份间隔", value = dayOptions[auto.days - 1], options = dayOptions, selectedIndex = auto.days - 1, enabled = !busy && !pending, onSelectedIndexChange = { saveAuto(auto.copy(days = it + 1)) })
                val hourOptions = (0..23).map { "%02d:00".format(it) }
                DialogChoicePreference(title = "执行时间", value = hourOptions[auto.hour], options = hourOptions, selectedIndex = auto.hour, enabled = !busy && !pending, onSelectedIndexChange = { saveAuto(auto.copy(hour = it)) })
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun SwitchPhoneModuleSelectorCard(
    context: Context,
    options: NexoBackupOptions,
    scanReport: BackupScanReport?,
    scanning: Boolean,
    scanError: String?,
    enabled: Boolean,
    onRescan: () -> Unit,
    onOptionsChange: (NexoBackupOptions) -> Unit,
) {
    val requiresPwd = scanReport?.requiresPassword(options.selectedModules) == true
    val estimated = scanReport?.estimatedBytes(options.selectedModules)
    BackupGroup(
        title = "备份模块",
        icon = Icons.Rounded.Inventory2,
        tone = NexoIconTone.DATA,
        status = if (scanning) "扫描中" else if (requiresPwd) "需密码" else "可选加密",
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (scanning) "正在扫描模块…"
                    else if (estimated != null) "已选 ${options.selectedModules.size}/8 · 约 ${Formatter.formatShortFileSize(context, estimated)}"
                    else "已选 ${options.selectedModules.size}/8",
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium,
                )
                scanError?.let { Text(it, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error) }
            }
            NexoCompactAction(
                text = if (scanning) "扫描中" else "重新扫描",
                icon = Icons.Rounded.Refresh,
                enabled = enabled && !scanning,
                onClick = onRescan,
            )
        }
        if (scanReport != null) {
            ExcludedArtifactsBanner(context = context, report = scanReport)
        }
        BackupOptionsPanel(
            options = options,
            change = onOptionsChange,
            enabled = enabled,
            scanReport = scanReport,
            context = context,
        )
    }
}

@Composable
private fun ExcludedArtifactsBanner(context: Context, report: BackupScanReport) {
    val linuxSize = Formatter.formatShortFileSize(context, report.excludedLinuxBytes)
    val modelSize = Formatter.formatShortFileSize(context, report.excludedLocalModelBytes)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NexoStatusPill(text = "跳过大文件", tone = NexoStatusTone.Neutral)
        Text(
            "跳过 Linux 镜像 ($linuxSize) 与本地模型 ($modelSize)",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun BackupOptionsPanel(
    options: NexoBackupOptions,
    change: (NexoBackupOptions) -> Unit,
    enabled: Boolean = true,
    scanReport: BackupScanReport? = null,
    context: Context? = null,
) {
    val formatOptions = NexoBackupFormat.entries.map { it.title }
    DialogChoicePreference(
        title = "备份格式",
        value = formatOptions[options.format.ordinal],
        options = formatOptions,
        selectedIndex = options.format.ordinal,
        enabled = enabled,
        onSelectedIndexChange = { change(options.copy(format = NexoBackupFormat.entries[it])) },
    )
    if (options.format == NexoBackupFormat.FULL) {
        SmallTitle("迁移模块")
        BackupModuleId.entries.forEach { module ->
            val checked = module in options.selectedModules
            val item = scanReport?.module(module)
            val statsText = if (item != null && context != null) {
                val sizeLabel = Formatter.formatShortFileSize(context, item.estimatedBytes)
                val base = item.detail.ifBlank { "${item.itemCount} 项" }
                if (item.hasSecrets) "$base · $sizeLabel · 需密码" else "$base · $sizeLabel"
            } else if (module.containsPotentialSecrets) {
                "含凭据 · 需密码"
            } else {
                null
            }
            SwitchPreference(
                title = module.title,
                summary = statsText,
                checked = checked,
                enabled = enabled && (options.selectedModules.size > 1 || !checked),
                onCheckedChange = { next ->
                    val updated = if (next) options.selectedModules + module else options.selectedModules - module
                    if (updated.isNotEmpty()) change(options.copy(selectedModules = updated))
                },
            )
        }
        SwitchPreference(
            title = "包含独立记事本",
            checked = options.includeNotepad,
            enabled = enabled && BackupModuleId.CONVERSATIONS_AND_BRANCHES in options.selectedModules,
            onCheckedChange = { change(options.copy(includeNotepad = it)) },
        )
        val compressionOptions = NexoBackupCompression.entries.map { it.title }
        DialogChoicePreference(
            title = "打包方式",
            value = options.compression.title,
            options = compressionOptions,
            selectedIndex = options.compression.ordinal,
            enabled = enabled,
            onSelectedIndexChange = { change(options.copy(compression = NexoBackupCompression.entries[it])) },
        )
    } else {
        SmallTitle("选择兼容 JSON 数据类别")
        NexoBackupContent.entries.forEach { content ->
            SwitchPreference(
                title = content.title,
                summary = content.detail,
                checked = content in options.contents,
                enabled = enabled && (options.contents.size > 1 || content !in options.contents),
                onCheckedChange = {
                    change(options.copy(contents = if (it) options.contents + content else options.contents - content))
                },
            )
        }
    }
}
