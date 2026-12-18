package io.github.mangi.nexo.ui.screens.mcp

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.McpToolToggle
import io.github.zhh_lgtm.nexo.ui.capabilities.mcp.mcpDetailTools
import io.github.mangi.nexo.agent.mcp.McpConnectorAuthorization
import io.github.mangi.nexo.agent.mcp.McpExecutionProcess
import io.github.mangi.nexo.agent.mcp.McpProcessManager
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.agent.mcp.McpServerLifecycleService
import io.github.mangi.nexo.agent.mcp.validateMcpEndpoint
import io.github.mangi.nexo.agent.capability.McpPortableCodec
import io.github.mangi.nexo.agent.capability.McpPortableConfigService
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.data.repository.McpCredentialStatus
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.screens.capability.CapabilityCenterOverflowButton
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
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
import org.json.JSONObject

@Composable
internal fun McpServersScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) = McpServersContent(
    onOpenServer = { onNavigate(AppRoute.McpServerDetail(it)) },
    onBack = onBack,
)

/** Owns a single page scaffold. The host's tab bar is shown on the installed list only. */
@Composable
internal fun McpWorkshopScreen(
    onBack: () -> Unit,
    onOpenCatalog: (String) -> Unit,
    embedded: Boolean = false,
    onNonMcpPreset: (String) -> Unit = {},
    aboveContent: @Composable () -> Unit = {},
    centerActions: List<Pair<String, () -> Unit>> = emptyList(),
) {
    var serverId by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedServer = serverId
    var localMcp by rememberSaveable { mutableStateOf(false) }
    var automaticAuthorization by rememberSaveable { mutableStateOf(false) }
    val stateHolder = rememberSaveableStateHolder()
    EntryBackHandler(enabled = selectedServer != null) { serverId = null }
    if (localMcp) {
        McpServerHostScreen { localMcp = false }
    } else if (selectedServer == null) {
        stateHolder.SaveableStateProvider("mcp-workshop-list") {
            McpServersContent(
                onOpenServer = { automaticAuthorization = false; serverId = it },
                onAuthorizePreset = { automaticAuthorization = true; serverId = it },
                onLocalMcp = { localMcp = true },
                onBack = onBack,
                workshop = true,
                compactTitle = embedded,
                onNonMcpPreset = onNonMcpPreset,
                aboveContent = aboveContent,
                centerActions = centerActions,
            )
        }
    } else {
        McpServerDetailScreen(
            serverId = selectedServer,
            onBack = { serverId = null },
            onOpenCatalog = { onOpenCatalog(selectedServer) },
            workshop = true,
            startAuthorization = automaticAuthorization,
            onAuthorizationPresented = { automaticAuthorization = false },
        )
    }
}

@Composable
private fun McpServersContent(
    onOpenServer: (String) -> Unit,
    onBack: () -> Unit,
    onLocalMcp: (() -> Unit)? = null,
    workshop: Boolean = false,
    compactTitle: Boolean = false,
    onAuthorizePreset: (String) -> Unit = onOpenServer,
    onNonMcpPreset: (String) -> Unit = {},
    aboveContent: @Composable () -> Unit = {},
    centerActions: List<Pair<String, () -> Unit>> = emptyList(),
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var refreshServersKey by remember { mutableIntStateOf(0) }
    val serversLoad = rememberMcpServersLoadState(refreshServersKey)
    val servers = (serversLoad as? McpServersLoadState.Loaded)?.servers.orEmpty()
    val directoryByCatalogId by produceState<Map<String, ConnectorCatalogEntry>>(emptyMap(), workshop, context.applicationContext) {
        if (workshop) value = withContext(Dispatchers.IO) {
            runCatchingPreservingCancellation { ConnectorCatalog.read(context.applicationContext).associateBy { it.id } }
                .getOrDefault(emptyMap())
        }
    }
    var showAdd by remember { mutableStateOf(false) }
    var showPresets by rememberSaveable { mutableStateOf(false) }
    var localSetup by remember { mutableStateOf<ConnectorCatalogEntry?>(null) }
    var addingPreset by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var transportType by remember { mutableStateOf(McpTransportType.HTTP) }
    var stdioCommand by remember { mutableStateOf("") }
    var stdioArguments by remember { mutableStateOf("") }
    var launchCommand by remember { mutableStateOf("") }
    var workingDirectory by remember { mutableStateOf("") }
    var executionTarget by remember { mutableStateOf("android") }
    var linuxBackend by remember { mutableStateOf(McpExecutionProcess.activeLinuxBackendWireName(context)) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val portableService = remember(context.applicationContext) {
        McpPortableConfigService(context.applicationContext)
    }
    var batchWorking by remember { mutableStateOf(false) }
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    val connectionsListState = rememberLazyListState()
    val transferListState = rememberLazyListState()

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || batchWorking) return@rememberLauncherForActivityResult
        scope.launch {
            batchWorking = true
            val result = withContext(Dispatchers.IO) {
                runCatchingPreservingCancellation {
                    portableService.importJson(readBoundedMcpConfig(context, uri))
                }
            }
            batchWorking = false
            result.onSuccess { imported ->
                val credentialHint = if (imported.credentialRequired > 0) {
                    "；${imported.credentialRequired} 个连接需要配置令牌后才能使用"
                } else ""
                val duplicateHint = if (imported.skippedDuplicates > 0) {
                    "；跳过 ${imported.skippedDuplicates} 个重复地址"
                } else ""
                Toast.makeText(
                    context,
                    "已导入 ${imported.imported} 个 MCP 连接$credentialHint$duplicateHint",
                    Toast.LENGTH_LONG,
                ).show()
            }.onFailure {
                Toast.makeText(context, it.message ?: "MCP 连接导入失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null || batchWorking) return@rememberLauncherForActivityResult
        scope.launch {
            batchWorking = true
            val result = withContext(Dispatchers.IO) {
                runCatchingPreservingCancellation {
                    val json = portableService.exportJson()
                    val output = context.contentResolver.openOutputStream(uri)
                        ?: error("无法写入所选文件")
                    output.bufferedWriter(Charsets.UTF_8).use { it.write(json) }
                    servers.size
                }
            }
            batchWorking = false
            Toast.makeText(
                context,
                result.fold(
                    onSuccess = { "已导出 $it 个 MCP 连接，未包含任何令牌" },
                    onFailure = { it.message ?: "MCP 连接导出失败" },
                ),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    val catalogOpen = workshop && showPresets
    val showConnections = workshop || selectedTab == 0
    val directoryTime = if (showConnections && !catalogOpen) rememberMcpExpiryTime(servers) else 0L
    val installedConnections = remember(serversLoad, directoryTime, showConnections, catalogOpen) {
        if (showConnections && !catalogOpen) serversLoad.toInstalledConnectionsState(directoryTime) else null
    }
    val workshopServers = remember(servers, workshop, catalogOpen) {
        if (workshop && !catalogOpen) servers.associateBy { it.id } else null
    }
    fun openAdd() {
        if (workshop) showPresets = true else showAdd = true
    }
    fun selectPreset(preset: McpWorkshopPreset) {
        if (addingPreset != null || batchWorking || serversLoad !is McpServersLoadState.Loaded) return
        addingPreset = preset.id
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatchingPreservingCancellation {
                        // Recheck current storage; the deterministic ID also protects concurrent preset adds.
                        // Enable OAuth presets on creation so first-tap authorization binds without BINDING_MISMATCH.
                        val draft = preset.draft(enabled = preset.opensAuthorization)
                        preset.installedIn(McpServerRepository.servers()) ?: try {
                            McpServerRepository.addUnconfigured(draft)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            preset.installedIn(McpServerRepository.servers()) ?: throw failure
                        }
                    }
                }
            } finally {
                addingPreset = null
            }
            result.onSuccess { saved ->
                showPresets = false
                if (preset.opensAuthorization && (McpConnectorAuthorization.acceptsOAuthRegistration(saved) ||
                    McpConnectorAuthorization.officialCredentialPage(saved) != null)) {
                    val existingCredential = withContext(Dispatchers.IO) {
                        runCatchingPreservingCancellation { McpServerRepository.credentialStatus(saved.id) }
                            .getOrDefault(McpCredentialStatus.UNAVAILABLE)
                    }
                    if (existingCredential == McpCredentialStatus.MISSING) {
                        if (!saved.enabled) {
                            withContext(Dispatchers.IO) {
                                runCatchingPreservingCancellation {
                                    McpServerRepository.update(saved, saved.copy(enabled = true))
                                }
                            }
                        }
                        onAuthorizePreset(saved.id)
                    } else onOpenServer(saved.id)
                } else onOpenServer(saved.id)
            }.onFailure {
                Toast.makeText(context, "未能添加预设，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    EntryBackHandler(enabled = catalogOpen) {
        if (addingPreset == null && !batchWorking) showPresets = false
    }
    if (catalogOpen) {
        McpWorkshopPresetCatalog(
            serversLoad = serversLoad,
            addingPreset = addingPreset,
            transferRunning = batchWorking,
            onBack = { if (addingPreset == null && !batchWorking) showPresets = false },
            onPreset = ::selectPreset,
            onManual = { entry ->
                name = entry?.name.orEmpty()
                url = if (entry?.id == "lexiang") entry.endpoint.orEmpty() + "?company_from=" else entry?.endpoint.orEmpty()
                token = ""
                transportType = McpTransportType.HTTP
                stdioCommand = ""
                stdioArguments = ""
                launchCommand = ""
                workingDirectory = ""
                executionTarget = "android"
                linuxBackend = McpExecutionProcess.activeLinuxBackendWireName(context)
                error = null
                showAdd = true
            },
            onLocalSetup = { localSetup = it },
            onNonMcpPreset = { id ->
                showPresets = false
                onNonMcpPreset(id)
            },
            onImport = { importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
            onExport = { exportLauncher.launch("nexo-mcp-connections.json") },
            onRetry = { refreshServersKey++ },
        )
    } else MiuixScaffoldPage(
        title = if (workshop) "MCP 工坊" else stringResource(R.string.route_mcp_servers),
        onBack = onBack,
        compactTitle = compactTitle,
        listState = if (showConnections) connectionsListState else transferListState,
        aboveContent = {
            Column {
                if (workshop) aboveContent() else NexoSettingsTabs(
                    tabs = listOf(stringResource(R.string.settings_tab_connections), stringResource(R.string.settings_tab_transfer)),
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it },
                )
                if (batchWorking) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        InfiniteProgressIndicator(size = 18.dp)
                        Text("正在迁移 MCP 连接…", style = MiuixTheme.textStyles.footnote1)
                    }
                }
                if (serversLoad is McpServersLoadState.Failed) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.mcp_servers_load_failed), modifier = Modifier.weight(1f), color = MiuixTheme.colorScheme.error)
                        TextButton(text = stringResource(R.string.action_retry), onClick = { refreshServersKey++ })
                    }
                }
            }
        },
        actions = {
            if (workshop) {
                TextButton(
                    text = "添加",
                    enabled = !batchWorking,
                    modifier = Modifier.padding(end = 4.dp),
                    onClick = ::openAdd,
                )
            } else {
                IconButton(enabled = !batchWorking, onClick = ::openAdd) {
                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.mcp_add_server))
                }
            }
            CapabilityCenterOverflowButton(actions = centerActions, enabled = !batchWorking)
        },
    ) {
        if (installedConnections != null) {
            if (onLocalMcp != null) item(key = "nexo_local_mcp") {
                SmallTitle(stringResource(R.string.mcp_configured_servers, servers.size),
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
                McpHostEntry(onLocalMcp)
            }
            installedMcpConnectionItems(
                state = installedConnections,
                showServerHeading = onLocalMcp == null,
                workshopServers = workshopServers,
                directoryByCatalogId = directoryByCatalogId,
                onAdd = ::openAdd,
                onOpenServer = onOpenServer,
            )
        }
        if (!workshop && selectedTab == 1) item(key = "portable") {
            SmallTitle("批量迁移", modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = NexoUiMetrics.groupGap),
            ) {
                DetailListRow(
                    title = "导入 MCP 连接",
                    subtitle = "读取 ${McpPortableCodec.SCHEMA} JSON；令牌和本机凭据不会随文件导入",
                    icon = Icons.Rounded.Upload,
                    value = if (batchWorking) "处理中" else "选择 JSON",
                    enabled = !batchWorking,
                    onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                )
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                DetailListRow(
                    title = "导出 MCP 连接",
                    subtitle = "仅导出名称、地址、协议、认证类型和工具偏好，不导出 Bearer Token",
                    icon = Icons.Rounded.Download,
                    value = when (serversLoad) {
                        McpServersLoadState.Loading -> stringResource(R.string.mcp_servers_loading)
                        McpServersLoadState.Failed -> stringResource(R.string.mcp_servers_load_failed)
                        is McpServersLoadState.Loaded -> if (servers.isEmpty()) "暂无连接" else "${servers.size} 个连接"
                    },
                    enabled = serversLoad is McpServersLoadState.Loaded && servers.isNotEmpty() && !batchWorking,
                    onClick = { exportLauncher.launch("nexo-mcp-connections.json") },
                )
            }
        }
    }

    localSetup?.let { entry ->
        StdioSetupDialog(
            entry = entry,
            onDismiss = { localSetup = null },
            onSaved = { id ->
                localSetup = null
                showPresets = false
                onOpenServer(id)
            },
        )
    }

    WindowDialog(
        show = showAdd,
        title = stringResource(R.string.mcp_add_server),
        onDismissRequest = { if (!working) { showAdd = false; token = ""; error = null } },
    ) {
        // 只有表单滚动，按钮固定在底部：输入法弹出或错误较长时确认操作仍然可达。
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NexoIconTile(Icons.Rounded.Hub, tone = NexoIconTone.TOOL)
                    Text(
                        text = if (transportType == McpTransportType.HTTP) "远程或本机 HTTP / SSE 连接" else "启动本地 STDIO 子进程",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                NexoEqualButtonRow(
                    actions = listOf(
                        NexoDialogActionSpec("HTTP", { transportType = McpTransportType.HTTP }, enabled = !working, primary = transportType == McpTransportType.HTTP),
                        NexoDialogActionSpec("STDIO", { transportType = McpTransportType.STDIO }, enabled = !working, primary = transportType == McpTransportType.STDIO),
                    ),
                    buttonHeight = 40.dp,
                )
                TextField(name, { name = it }, label = stringResource(R.string.mcp_server_name), singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                if (transportType == McpTransportType.HTTP) {
                    TextField(url, { url = it }, label = stringResource(R.string.mcp_server_url), singleLine = true, enabled = !working,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                    TextField(token, { token = it }, label = stringResource(R.string.mcp_bearer_optional), singleLine = true, enabled = !working,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                    TextField(launchCommand, { launchCommand = it }, label = "启动命令（可选）", supportingText = "本机服务启动命令",
                        singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                } else {
                    TextField(stdioCommand, { stdioCommand = it }, label = "启动命令", supportingText = "stdio 命令或可执行文件",
                        singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                    TextField(stdioArguments, { stdioArguments = it }, label = "参数（每行一个）", enabled = !working, modifier = Modifier.fillMaxWidth())
                }
                if (transportType == McpTransportType.STDIO || launchCommand.isNotBlank()) {
                    McpExecutionBindingPicker(executionTarget, linuxBackend, !working,
                        onTarget = { executionTarget = it }, onBackend = { linuxBackend = it })
                }
                TextField(workingDirectory, { workingDirectory = it }, label = "工作目录（可选）", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                error?.let { Text(it, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error) }
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = if (working) {
                    stringResource(R.string.mcp_connecting)
                } else {
                    stringResource(R.string.mcp_add_server)
                },
                confirmEnabled = !working,
                cancelEnabled = !working,
                onCancel = { showAdd = false; token = ""; error = null },
                onConfirm = {
                    val normalizedName = name.trim()
                    val normalizedUrl = url.trim()
                    error = when {
                        normalizedName.isBlank() -> resources.getString(R.string.mcp_name_required)
                        transportType == McpTransportType.HTTP -> runCatching { validateMcpEndpoint(normalizedUrl) }
                            .exceptionOrNull()?.message
                        stdioCommand.isBlank() -> "请填写 MCP stdio 启动命令"
                        else -> null
                    }
                    if (error == null) scope.launch {
                        working = true
                        val result = withContext(Dispatchers.IO) {
                            runCatchingPreservingCancellation {
                                val draft = McpServerSetting(
                                    id = UUID.randomUUID().toString(),
                                    name = normalizedName,
                                    url = normalizedUrl,
                                    transportType = transportType,
                                    protocolMode = McpProtocolMode.AUTO,
                                    authorizationType = if (token.isBlank()) {
                                        McpAuthorizationType.NONE
                                    } else {
                                        McpAuthorizationType.BEARER
                                    },
                                    stdioCommand = stdioCommand.trim(),
                                    stdioArguments = stdioArguments.lineSequence()
                                        .map(String::trim)
                                        .filter(String::isNotBlank)
                                        .toList(),
                                    launchCommand = launchCommand.trim(),
                                    workingDirectory = workingDirectory.trim(),
                                    executionTarget = executionTarget,
                                    linuxBackend = linuxBackend,
                                )
                                val discovered = McpServerManager.discover(draft, token)
                                McpServerRepository.add(discovered, token)
                            }
                        }
                        working = false
                        result.onSuccess {
                            showAdd = false
                            name = ""
                            url = ""
                            token = ""
                            stdioCommand = ""
                            stdioArguments = ""
                            launchCommand = ""
                            workingDirectory = ""
                            executionTarget = "android"
                            linuxBackend = McpExecutionProcess.activeLinuxBackendWireName(context)
                            error = null
                            Toast.makeText(
                                context,
                                resources.getString(R.string.mcp_server_added, it.tools.size),
                                Toast.LENGTH_SHORT,
                            ).show()
                            if (workshop) {
                                showPresets = false
                                onOpenServer(it.id)
                            }
                        }.onFailure {
                            error = it.message ?: resources.getString(R.string.mcp_connection_failed)
                        }
                    }
                },
            )
        }
    }
}

private fun readBoundedMcpConfig(context: Context, uri: Uri): String {
    val input = context.contentResolver.openInputStream(uri) ?: error("无法读取所选文件")
    input.use { stream ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (output.size() + count > McpPortableCodec.MAX_BYTES) {
                error("MCP 配置文件超过 256 KiB 上限")
            }
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }
}

@Composable
internal fun McpServerDetailScreen(
    serverId: String,
    onBack: () -> Unit,
    onOpenCatalog: () -> Unit,
    workshop: Boolean = false,
    startAuthorization: Boolean = false,
    onAuthorizationPresented: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var refreshServersKey by remember { mutableIntStateOf(0) }
    val serversLoad = rememberMcpServersLoadState(refreshServersKey)
    val servers = (serversLoad as? McpServersLoadState.Loaded)?.servers.orEmpty()
    val server = servers.firstOrNull { it.id == serverId }
    val presetCatalogId = McpPresetServerIds.catalogId(serverId)
    val savedPreset = workshop && presetCatalogId != null
    var working by remember { mutableStateOf(false) }
    var pendingRiskyTool by remember { mutableStateOf<McpToolDefinition?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }
    var personalTokenTarget by remember(serverId) { mutableStateOf<McpServerSetting?>(null) }
    var showExecution by remember { mutableStateOf(false) }
    var showOAuth by rememberSaveable(serverId) { mutableStateOf(false) }
    var autoLaunchOAuth by rememberSaveable(serverId) { mutableStateOf(false) }
    val officialCredentialPage = server?.let(McpConnectorAuthorization::officialCredentialPage)
    val knownBrowserPreset by produceState(false, workshop, server?.url, context.applicationContext) {
        val saved = server
        value = if (workshop && saved != null) withContext(Dispatchers.IO) {
            runCatchingPreservingCancellation {
                ConnectorCatalog.read(context.applicationContext).any { row ->
                    val preset = row.toRemotePreset()
                    preset != null && preset.auth == McpPresetAuth.BROWSER_OAUTH && preset.matchesEndpoint(saved)
                }
            }.getOrDefault(false)
        } else false
    }
    LaunchedEffect(startAuthorization, server?.id) {
        if (startAuthorization && server != null) {
            autoLaunchOAuth = true
            showOAuth = true
            onAuthorizationPresented()
        }
    }
    var selectedExecutionTarget by remember { mutableStateOf("android") }
    var selectedLinuxBackend by remember { mutableStateOf("proot") }
    var tokenRevision by remember(serverId) { mutableStateOf<String?>(null) }
    var tokenRevisionReady by remember(serverId) { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var credentialName by remember(serverId) { mutableStateOf("") }
    var protectedInput by remember(serverId) { mutableStateOf("") }
    var tokenError by remember(serverId) { mutableStateOf<String?>(null) }
    var credentialStatus by remember(serverId) { mutableStateOf<McpCredentialStatus?>(null) }
    var debugTool by remember(serverId) { mutableStateOf<McpToolDefinition?>(null) }
    var debugArgs by remember(serverId) { mutableStateOf("{}") }
    var debugResult by remember(serverId) { mutableStateOf<String?>(null) }
    var debugFailed by remember(serverId) { mutableStateOf(false) }
    var debugWorking by remember { mutableStateOf(false) }
    var selectedTab by rememberSaveable(serverId) { mutableStateOf(0) }
    val directoryTime = if (selectedTab == 0 && server != null) rememberMcpExpiryTime(listOf(server)) else 0L
    val connectionListState = rememberLazyListState()
    val toolsListState = rememberLazyListState()

    fun changeSetting(id: String, parameters: org.json.JSONObject) {
        if (working) return
        working = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    io.github.mangi.nexo.agent.control.NexoSettingsControlPlane.get(context).applyJson(
                        id, parameters, io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER, "mcp_settings")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
            } catch (_: Exception) { Toast.makeText(context, "设置未保存，请重试", Toast.LENGTH_SHORT).show()
            } finally { working = false }
        }
    }

    LaunchedEffect(server, working) {
        if (working) return@LaunchedEffect
        credentialStatus = null
        if (server != null && server.authorizationType != McpAuthorizationType.NONE) {
            credentialStatus = withContext(Dispatchers.IO) { McpServerRepository.credentialStatus(serverId) }
        }
    }

    WindowDialog(
        show = showExecution && server != null,
        title = "MCP 运行位置",
        onDismissRequest = { if (!working) showExecution = false },
    ) {
        McpExecutionBindingPicker(selectedExecutionTarget, selectedLinuxBackend, !working,
            onTarget = { selectedExecutionTarget = it }, onBackend = { selectedLinuxBackend = it })
        MiuixDialogActions(confirmText = "保存", confirmEnabled = !working,
            onCancel = { showExecution = false },
            onConfirm = {
                server?.let {
                    changeSetting("settings.mcp_server", JSONObject().put("serverId", it.id).put("enabled", it.enabled)
                        .put("executionTarget", selectedExecutionTarget).put("linuxBackend", selectedLinuxBackend))
                }
                showExecution = false
            })
    }

    MiuixScaffoldPage(
        title = server?.name ?: stringResource(R.string.route_mcp_server_detail),
        onBack = onBack,
        compactTitle = workshop,
        listState = if (selectedTab == 0) connectionListState else toolsListState,
        aboveContent = {
            if (server != null) Column {
                NexoSettingsTabs(
                    tabs = listOf(stringResource(R.string.settings_tab_connections), stringResource(R.string.settings_tab_tools)),
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it },
                )
                if (working || debugWorking) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        InfiniteProgressIndicator(size = 18.dp)
                        Text(if (debugWorking) "工具运行中…" else "正在更新连接…", style = MiuixTheme.textStyles.footnote1)
                    }
                }
                server.lastError?.takeIf(String::isNotBlank)?.let { message ->
                    Text(message, color = MiuixTheme.colorScheme.error, style = MiuixTheme.textStyles.footnote1,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp))
                }
            }
        },
        actions = {
            IconButton(
                enabled = server != null && !working,
                onClick = {
                    scope.launch {
                        working = true
                        try {
                            val result = withContext(Dispatchers.IO) {
                                runCatchingPreservingCancellation { McpServerManager.refresh(serverId) }
                            }
                            Toast.makeText(
                                context,
                                result.fold(
                                    onSuccess = { resources.getString(R.string.mcp_refreshed, it.tools.size) },
                                    onFailure = { it.message ?: resources.getString(R.string.mcp_refresh_failed) },
                                ),
                                Toast.LENGTH_SHORT,
                            ).show()
                        } finally { working = false }
                    }
                },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.mcp_refresh_tools),
                )
            }
        },
    ) {
        if (server == null) {
            item(key = "missing") {
                when (serversLoad) {
                    McpServersLoadState.Loading -> Text(
                        stringResource(R.string.mcp_servers_loading),
                        modifier = Modifier.padding(16.dp),
                    )
                    McpServersLoadState.Failed -> Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.mcp_servers_load_failed))
                        TextButton(
                            text = stringResource(R.string.action_retry),
                            onClick = { refreshServersKey++ },
                        )
                    }
                    is McpServersLoadState.Loaded -> ListEmptyState(title = stringResource(R.string.mcp_server_missing))
                }
            }
            return@MiuixScaffoldPage
        }
        if (selectedTab == 0 && savedPreset && server.lastHealthyAt == null) item(key = "preset-setup") {
            val needsToken = server.authorizationType != McpAuthorizationType.NONE &&
                credentialStatus != McpCredentialStatus.AVAILABLE
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                DetailListRow(
                    title = "预设已添加",
                    subtitle = "尚未验证连接。检测后可在「工具」里启用所需工具。",
                    icon = Icons.Rounded.Hub,
                    tone = NexoIconTone.TOOL,
                    value = if (needsToken) "先配置凭据" else null,
                )
            }
        }
        if (selectedTab == 0) item(key = "server") {
            SmallTitle(stringResource(R.string.mcp_server_settings))
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.mcp_enable_server),
                    summary = if (server.transportType == McpTransportType.STDIO) {
                        "STDIO · ${server.stdioCommand}"
                    } else {
                        "HTTP · ${server.url}"
                    },
                    checked = server.enabled,
                    onCheckedChange = { enabled ->
                        changeSetting("settings.mcp_server", org.json.JSONObject().put("serverId", serverId).put("enabled", enabled))
                    },
                )
                if (server.transportType == McpTransportType.STDIO || server.launchCommand.isNotBlank()) {
                    ArrowPreference(title = "运行位置",
                        summary = mcpExecutionLabel(server.executionTarget, server.linuxBackend),
                        onClick = {
                            if (!working) {
                                selectedExecutionTarget = server.executionTarget
                                selectedLinuxBackend = server.linuxBackend
                                showExecution = true
                            }
                        })
                }
                if (server.authorizationType != McpAuthorizationType.OAUTH &&
                    !(officialCredentialPage != null && server.authorizationType == McpAuthorizationType.HEADERS) &&
                    (server.transportType != McpTransportType.STDIO || server.authorizationType == McpAuthorizationType.STDIO_ENV)) ArrowPreference(
                    title = when (server.authorizationType) {
                        McpAuthorizationType.STDIO_ENV -> "环境变量"
                        McpAuthorizationType.HEADERS -> "专用请求头"
                        McpAuthorizationType.URL_KEY -> "URL Key"
                        else -> stringResource(R.string.mcp_update_token)
                    },
                    summary = stringResource(
                        when {
                            server.authorizationType == McpAuthorizationType.NONE -> R.string.mcp_no_authentication
                            credentialStatus == McpCredentialStatus.UNAVAILABLE -> R.string.mcp_credentials_unavailable
                            credentialStatus == McpCredentialStatus.MISSING -> R.string.mcp_credentials_missing
                            credentialStatus == McpCredentialStatus.AVAILABLE -> R.string.mcp_token_configured
                            else -> R.string.mcp_credentials_checking
                        }
                    ),
                    onClick = {
                        if (!working) scope.launch {
                            tokenError = null
                            tokenRevisionReady = false
                            if (server.authorizationType == McpAuthorizationType.STDIO_ENV) {
                                val names = withContext(Dispatchers.IO) {
                                    runCatching { StdioPresets.read(context)[presetCatalogId ?: server.id]?.environmentNames }.getOrNull()
                                }
                                protectedInput = names.orEmpty().joinToString("\n") { "$it=" }
                            }
                            val matched = McpWorkshopPresets.byId[presetCatalogId ?: server.id]
                                ?.takeIf { it.matchesEndpoint(server) }
                            credentialName = matched?.credentialNames?.singleOrNull().orEmpty()
                            if (server.authorizationType == McpAuthorizationType.HEADERS) {
                                protectedInput = matched?.credentialNames.orEmpty().joinToString("\n") { name ->
                                    when {
                                        presetCatalogId == "tencent_websearch" && name.equals("source", true) -> "$name: tx_cloud_user"
                                        presetCatalogId in setOf("juhe", "wps365") && name.equals("Authorization", true) -> "$name: Bearer "
                                        else -> "$name: "
                                    }
                                }
                            }
                            showToken = true
                        }
                    },
                )
                if (mcpShouldShowBrowserAuthorization(server, officialCredentialPage)) {
                    if (mcpOAuthNeedsReauthorization(server.authorizationType, credentialStatus)) {
                        McpOAuthReauthWarningBanner(
                            enabled = !working,
                            onReauthorize = {
                                autoLaunchOAuth = officialCredentialPage != null
                                showOAuth = true
                            },
                        )
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    }
                    ArrowPreference(
                        title = mcpOAuthActionTitle(officialCredentialPage, server.authorizationType, credentialStatus),
                        summary = mcpOAuthActionSummary(officialCredentialPage, server.authorizationType, credentialStatus),
                        onClick = {
                            if (!working) {
                                autoLaunchOAuth = officialCredentialPage != null
                                showOAuth = true
                            }
                        },
                    )
                }
                if (server.transportType == McpTransportType.STDIO || server.launchCommand.isNotBlank()) {
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    McpWarmStdioSessionRow(
                        server = server,
                        localProcessRunning = McpProcessManager.isRunning(serverId),
                        working = working,
                        onRestartSession = {
                            if (!working) scope.launch {
                                working = true
                                try {
                                    withContext(Dispatchers.IO) { McpServerManager.stopLocal(serverId) }
                                    val checked = withContext(Dispatchers.IO) { McpServerManager.refresh(serverId) }
                                    refreshServersKey++
                                    Toast.makeText(context, "会话已重启，发现 ${checked.tools.size} 个工具", Toast.LENGTH_SHORT).show()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    Toast.makeText(context, failure.message ?: "会话重启失败", Toast.LENGTH_SHORT).show()
                                } finally { working = false }
                            }
                        },
                    )
                }
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                ArrowPreference(
                    title = stringResource(R.string.mcp_browse_resources),
                    summary = stringResource(R.string.mcp_catalog_not_loaded),
                    onClick = onOpenCatalog,
                )
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                DetailListRow(
                    title = if (workshop) "检测连接" else "连接诊断",
                    subtitle = buildString {
                        append(if (server.transportType == McpTransportType.STDIO) "STDIO" else "HTTP")
                        append(" · ").append(server.lastProtocolVersion ?: "尚未握手")
                        server.lastError?.takeIf(String::isNotBlank)?.let { append(" · ").append(it.take(120)) }
                    },
                    value = when {
                        !workshop && !server.enabled -> "已停用"
                        server.lastError != null -> "需处理"
                        server.toolsExpired(directoryTime) -> "目录待刷新"
                        server.lastHealthyAt != null -> if (workshop) "上次检测正常" else "正常"
                        else -> "未检测"
                    },
                    icon = Icons.Rounded.Hub,
                    onClick = {
                        if (!working) scope.launch {
                            working = true
                            try {
                                val checked = withContext(Dispatchers.IO) { McpServerManager.refresh(serverId) }
                                if (workshop) Toast.makeText(context,
                                    resources.getString(R.string.mcp_refreshed, checked.tools.size), Toast.LENGTH_SHORT).show()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                Toast.makeText(context, failure.message ?: resources.getString(R.string.mcp_refresh_failed), Toast.LENGTH_SHORT).show()
                            } finally { working = false }
                        }
                    },
                )
            }
        }
        if (selectedTab == 1) {
            mcpDetailTools(
                tools = server.tools,
                enabledNames = server.enabledToolNames,
                serverEnabled = server.enabled,
                working = working,
                nameOf = McpToolDefinition::name,
                readOnlyHint = McpToolDefinition::readOnlyHint,
                heading = { SmallTitle(stringResource(R.string.mcp_tools_count, it)) },
                empty = { Card(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    ListEmptyState(
                        title = stringResource(R.string.mcp_no_tools),
                        summary = stringResource(R.string.mcp_refresh_tools_hint),
                        icon = Icons.Rounded.Refresh,
                    )
                } },
            ) { row ->
                val tool = row.tool
                Card(Modifier.padding(horizontal = 16.dp, vertical = 3.dp)) {
                    Column {
                        ArrowPreference(
                            title = stringResource(R.string.mcp_debug_tool),
                            summary = tool.name,
                            enabled = row.canDebug,
                            onClick = { debugTool = tool; debugArgs = "{}"; debugResult = null; debugFailed = false },
                        )
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                        SwitchPreference(
                            title = tool.title.ifBlank { tool.name },
                            summary = if (row.ambiguous) "服务返回同名工具，请修正服务后刷新" else toolSummary(tool),
                            checked = row.checked,
                            onCheckedChange = { enabled ->
                                when (row.toggle(enabled)) {
                                    McpToolToggle.RejectDuplicate -> Toast.makeText(context, "服务返回同名工具，请修正服务后刷新", Toast.LENGTH_LONG).show()
                                    McpToolToggle.ConfirmEnable -> pendingRiskyTool = tool
                                    McpToolToggle.Apply -> changeSetting("settings.mcp_tool", org.json.JSONObject().put("serverId", serverId)
                                        .put("toolName", tool.name).put("enabled", enabled))
                                }
                            },
                        )
                    }
                }
            }
        }
        if (selectedTab == 0) item(key = "delete") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 12.dp),
            ) {
                BasicComponent(
                    title = stringResource(R.string.mcp_delete_server),
                    titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                    summary = stringResource(R.string.mcp_delete_server_summary),
                    onClick = { showDelete = true },
                )
            }
        }
    }

    pendingRiskyTool?.let { tool ->
        WindowDialog(
            show = true,
            title = stringResource(R.string.mcp_enable_risky_tool),
            summary = stringResource(R.string.mcp_enable_risky_tool_summary, tool.name, server?.name.orEmpty()),
            onDismissRequest = { pendingRiskyTool = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.mcp_enable_tool),
                destructive = true,
                onCancel = { pendingRiskyTool = null },
                onConfirm = {
                    changeSetting("settings.mcp_tool", org.json.JSONObject().put("serverId", serverId)
                        .put("toolName", tool.name).put("enabled", true))
                    pendingRiskyTool = null
                },
            )
        }
    }

    debugTool?.let { tool ->
        McpToolDebugDialog(
            tool = tool,
            serverEnabled = server?.enabled == true,
            debugArgs = debugArgs,
            debugWorking = debugWorking,
            debugResult = debugResult,
            debugFailed = debugFailed,
            onArgsChange = { debugArgs = it.take(64_000) },
            onDismiss = { debugTool = null },
            onConfirm = {
                val parsed = runCatching { JSONObject(debugArgs) }.getOrElse {
                    debugResult = resources.getString(R.string.mcp_debug_invalid_json)
                    debugFailed = true
                    return@McpToolDebugDialog
                }
                scope.launch {
                    debugWorking = true
                    try {
                        val result = runCatchingPreservingCancellation {
                            withContext(Dispatchers.IO) { McpServerManager.callTool(serverId, tool.name, parsed) }
                        }
                        debugFailed = result.isFailure
                        debugResult = result.fold(
                            onSuccess = { it.toString(2).take(8_000) },
                            onFailure = { it.message ?: resources.getString(R.string.mcp_debug_failed) },
                        )
                    } finally { debugWorking = false }
                }
            },
        )
    }

    if (showOAuth && server != null) McpOAuthSetupDialog(
        server = server,
        automatic = knownBrowserPreset || autoLaunchOAuth,
        launchOnOpen = autoLaunchOAuth,
        onAutomaticLaunch = { autoLaunchOAuth = false },
        onEnterPersonalToken = {
            showOAuth = false
            autoLaunchOAuth = false
            tokenError = null
            tokenRevisionReady = false
            personalTokenTarget = server
            showToken = true
        },
        onDismiss = {
            showOAuth = false
            autoLaunchOAuth = false
            refreshServersKey++
        },
    )
    LaunchedEffect(showToken, serverId) {
        if (showToken) {
            tokenRevisionReady = false
            try {
                tokenRevision = withContext(Dispatchers.IO) { McpServerRepository.credentialRevision(serverId) }
                tokenRevisionReady = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                tokenError = "无法读取凭据状态，请重新打开"
            }
        }
    }
    val personalTokenEdit = personalTokenTarget
    val credentialMode = if (personalTokenEdit != null) McpAuthorizationType.BEARER else server?.authorizationType
    fun closeCredentials() {
        showToken = false; token = ""; credentialName = ""; protectedInput = ""; tokenError = null
        personalTokenTarget = null
    }
    WindowDialog(
        show = showToken,
        title = if (personalTokenEdit != null) "腾讯会议 MCP Token" else when (credentialMode) {
            McpAuthorizationType.STDIO_ENV -> "配置环境变量"
            McpAuthorizationType.HEADERS -> "配置专用请求头"
            McpAuthorizationType.URL_KEY -> "配置 URL Key"
            else -> stringResource(R.string.mcp_update_token)
        },
        summary = when {
            personalTokenEdit?.authorizationType == McpAuthorizationType.HEADERS -> "填写官网 MCP Token；留空保存可移除本地令牌。"
            personalTokenEdit != null -> "仅填写官网 MCP Token，不要粘贴安装指令。"
            McpAuthorizationType.isBoundCredential(credentialMode.orEmpty()) -> "凭据只保存到本机，不随配置导出。"
            else -> stringResource(R.string.mcp_update_token_summary)
        },
        onDismissRequest = { if (!working) closeCredentials() },
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()
                .weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                if (credentialMode == McpAuthorizationType.URL_KEY) TextField(
                    value = credentialName, onValueChange = { credentialName = it.take(100) }, label = "参数名称",
                    enabled = !working, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                if (credentialMode in setOf(McpAuthorizationType.HEADERS, McpAuthorizationType.STDIO_ENV)) TextField(
                    value = protectedInput, onValueChange = { protectedInput = it.take(16_384) },
                    label = if (credentialMode == McpAuthorizationType.STDIO_ENV) "每行一个：变量名=值" else "每行一个：请求头名称: 值", enabled = !working, minLines = 3, maxLines = 8,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                ) else TextField(
                    value = token, onValueChange = { token = it.take(8192) },
                    label = when {
                        personalTokenEdit != null -> "MCP Token"
                        credentialMode == McpAuthorizationType.URL_KEY -> "API Key"
                        else -> stringResource(R.string.mcp_bearer_token)
                    },
                    singleLine = true, enabled = !working, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
                )
                tokenError?.let { Text(it, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error) }
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 16.dp), confirmText = stringResource(if (working) R.string.page_saving_d70d42 else R.string.action_save),
                cancelEnabled = !working, confirmEnabled = !working && tokenRevisionReady &&
                    (personalTokenEdit == null || personalTokenEdit.authorizationType == McpAuthorizationType.HEADERS || token.isNotBlank()),
                onCancel = { if (!working) closeCredentials() }, onConfirm = {
                    (personalTokenEdit ?: server)?.let { current ->
                        val protectedMode = personalTokenEdit == null && McpAuthorizationType.isBoundCredential(current.authorizationType)
                        val entered = token
                        val protectedValue = try {
                            when (current.authorizationType) {
                                McpAuthorizationType.STDIO_ENV -> if (protectedInput.isBlank()) null else {
                                    val values = linkedMapOf<String, String>()
                                    protectedInput.lineSequence().filter(String::isNotBlank).forEach { line ->
                                        val equals = line.indexOf('=')
                                        require(equals > 0)
                                        val name = line.substring(0, equals).trim()
                                        require(name !in values)
                                        values[name] = line.substring(equals + 1)
                                    }
                                    McpCredential.StdioEnvironment(values.filterValues(String::isNotEmpty))
                                }
                                McpAuthorizationType.HEADERS -> if (protectedInput.isBlank()) null else {
                                    val headers = linkedMapOf<String, String>()
                                    protectedInput.lineSequence().filter(String::isNotBlank).forEach { line ->
                                        val colon = line.indexOf(':')
                                        require(colon > 0)
                                        val name = line.substring(0, colon).trim()
                                        require(headers.keys.none { it.equals(name, ignoreCase = true) })
                                        headers[name] = line.substring(colon + 1).trim()
                                    }
                                    McpCredential.Headers(headers)
                                }
                                else -> null
                            }
                        } catch (_: IllegalArgumentException) {
                            tokenError = "格式无效或有重复，请检查后重试"
                            return@MiuixDialogActions
                        }
                        scope.launch {
                            working = true; tokenError = null
                            try {
                                withContext(Dispatchers.IO) {
                                    if (personalTokenEdit != null) McpConnectorAuthorization.savePersonalToken(current, entered, tokenRevision)
                                    else if (current.authorizationType == McpAuthorizationType.URL_KEY) {
                                        McpServerRepository.saveUrlKeyInput(current, credentialName, entered, tokenRevision)
                                    }
                                    else if (protectedMode) McpServerRepository.updateWithCredential(current, current, protectedValue, tokenRevision)
                                    else McpServerRepository.update(current, current.copy(authorizationType =
                                        if (entered.isBlank()) McpAuthorizationType.NONE else McpAuthorizationType.BEARER),
                                        bearerToken = entered, expectedCredentialRevision = tokenRevision)
                                }
                                closeCredentials()
                                if (personalTokenEdit != null) refreshServersKey++
                            } catch (failure: CancellationException) { throw failure }
                            catch (_: Exception) { tokenError = "凭据未保存，请检查输入或重新打开后重试" }
                            finally { working = false }
                        }
                    }
                },
            )
        }
    }


    WindowDialog(
        show = showDelete,
        title = stringResource(R.string.mcp_delete_server),
        summary = stringResource(R.string.mcp_delete_confirm, server?.name.orEmpty()),
        onDismissRequest = { showDelete = false },
    ) {
        MiuixDialogActions(
            confirmText = stringResource(R.string.ui_delete_3755f5),
            destructive = true,
            onCancel = { showDelete = false },
            onConfirm = {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { McpServerLifecycleService().delete(serverId) }
                        onBack()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        showDelete = false
                        Toast.makeText(context, failure.message ?: "MCP 服务删除失败", Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }
}

@Composable
private fun toolSummary(tool: McpToolDefinition): String = when {
    tool.readOnlyHint == true -> tool.description.ifBlank { stringResource(R.string.mcp_read_only_tool) }
    else -> tool.description.ifBlank { stringResource(R.string.mcp_may_modify_data) }
}

private suspend inline fun <T> runCatchingPreservingCancellation(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    Result.failure(failure)
}
