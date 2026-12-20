package io.github.mangi.nexo.ui.screens.capability

import io.github.mangi.nexo.agent.connector.connectorConfigStore
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Api
import androidx.compose.material.icons.rounded.Cable
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mail
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stream
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Webhook
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.connector.ConnectorBaseServiceStatus
import io.github.mangi.nexo.agent.connector.ConnectorHealth
import io.github.mangi.nexo.agent.connector.ConnectorServiceAuthState
import io.github.mangi.nexo.agent.connector.connectorDiagnostics
import io.github.mangi.nexo.agent.connector.connectorDraft
import io.github.mangi.nexo.agent.connector.ConnectorSettingsService
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.mangi.nexo.data.repository.CredentialVaultEntry
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.DialogChoicePreference
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

private const val CONNECTIONS = 0
private const val ADD_CONNECTION = 1
private const val DIAGNOSTICS = 2
private const val BASE_SERVICES = 3
private const val VAULT = 4

private val manualProtocols = listOf(
    "websocket", "graphql", "jsonrpc", "sse", "rest", "unix_socket", "intent", "broadcast",
    "mediastore", "sqlite", "shell", "stdio",
)

private val localBridgeProtocols = listOf(
    "unix_socket", "intent", "broadcast", "mediastore", "sqlite", "shell", "stdio",
)

private val ConnectorServiceAuthState.label: String
    get() = when (this) {
        ConnectorServiceAuthState.CONNECTED -> "已连接"
        ConnectorServiceAuthState.NEEDS_REAUTH -> "需重新授权"
        ConnectorServiceAuthState.DISCONNECTED -> "未连接"
    }

@Composable
internal fun ConnectorCenterScreen(
    onBack: () -> Unit,
    onOpenA2A: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenMcp: () -> Unit = {},
    onOpenRest: () -> Unit,
    workshopTabs: (@Composable () -> Unit)? = null,
    onChanged: () -> Unit = {},
    selectedServiceId: String? = null,
    onSelectedServiceHandled: () -> Unit = {},
    centerActions: List<Pair<String, () -> Unit>> = emptyList(),
) {
    var service by rememberSaveable { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(CONNECTIONS) }
    var reloadKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(selectedServiceId) {
        if (selectedServiceId != null) {
            service = selectedServiceId
            onSelectedServiceHandled()
        }
    }
    MailDirectory.find(service.orEmpty())?.let { preset ->
        MailSetupScreen(preset, onBack = { service = null })
        return
    }
    if (service == "pan115" || service == "pan123") {
        CloudDriveScreen(service == "pan115", onBack = { service = null })
        return
    }
    if (tab == VAULT) {
        EntryBackHandler { tab = CONNECTIONS; reloadKey++ }
        CredentialVaultScreen(
            onBack = { tab = CONNECTIONS; reloadKey++ },
            onChanged = { reloadKey++; onChanged() },
        )
        return
    }

    val activityContext = LocalContext.current
    val context = activityContext.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val scope = rememberCoroutineScope()
    val configStore = remember(context) { connectorConfigStore(context) }
    val configuration = remember(context, configStore) { ConnectorSettingsService(context, configStore) }
    val diagnostics = remember(context) { connectorDiagnostics(context) }
    val vaultRepo = remember(context) { CredentialVaultRepository(context) }
    val embedded = workshopTabs != null

    val connectionsList = rememberLazyListState()
    val connectionDetailList = rememberLazyListState()
    val addList = rememberLazyListState()
    val diagnosticsList = rememberLazyListState()

    var saved by remember { mutableStateOf<List<SavedConnectorConfig>?>(null) }
    var vaultEntries by remember { mutableStateOf<List<CredentialVaultEntry>>(emptyList()) }
    var loadFailed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var localBridgesExpanded by rememberSaveable { mutableStateOf(false) }

    val baseServiceStatuses by produceState<Map<String, ConnectorBaseServiceStatus>>(emptyMap(), context, reloadKey, service) {
        value = diagnostics.baseServices()
    }
    val connectedBaseCount = baseServiceStatuses.values.count { it.state == ConnectorServiceAuthState.CONNECTED }
    val reauthBaseCount = baseServiceStatuses.values.count { it.state == ConnectorServiceAuthState.NEEDS_REAUTH }
    val baseServicesSummary = when {
        reauthBaseCount > 0 -> "$reauthBaseCount 项需重新授权"
        connectedBaseCount > 0 -> "已连接 $connectedBaseCount 项"
        else -> "网盘与邮箱"
    }

    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<SavedConnectorConfig?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = saved?.firstOrNull { it.id == selectedId }
    var healthByConfig by remember { mutableStateOf<Map<SavedConnectorConfig, ConnectorHealth>>(emptyMap()) }
    var webSocketHealth by remember { mutableStateOf<ConnectorHealth?>(null) }
    var testEndpoint by remember { mutableStateOf("") }

    var editingConfig by remember { mutableStateOf<SavedConnectorConfig?>(null) }
    var configName by remember { mutableStateOf("") }
    var configProtocol by remember { mutableStateOf("websocket") }
    var configEndpoint by remember { mutableStateOf("") }
    var configSocketPath by remember { mutableStateOf("") }
    var configToken by remember { mutableStateOf("") }
    var configVaultEntryId by remember { mutableStateOf<String?>(null) }

    val webLoginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val savedId = result.data?.getStringExtra(ConnectorWebLoginActivity.RESULT_VAULT_ENTRY_ID)
            val savedLabel = result.data?.getStringExtra(ConnectorWebLoginActivity.RESULT_LABEL).orEmpty()
            if (!savedId.isNullOrBlank()) {
                configVaultEntryId = savedId
                message = "已获取并绑定网页凭证「${savedLabel.ifBlank { "网页会话" }}」"
                error = null
                reloadKey++
            }
        } else if (result.resultCode == ConnectorWebLoginActivity.RESULT_ERROR) {
            error = result.data?.getStringExtra(ConnectorWebLoginActivity.RESULT_ERROR_MESSAGE) ?: "网页登录未完成"
        }
    }

    fun showTab(next: Int) {
        tab = next
        message = null
        error = null
    }

    fun startAddProtocol(protocol: String) {
        editingConfig = null
        configName = ""
        configProtocol = protocol
        configEndpoint = ""
        configSocketPath = ""
        configToken = ""
        configVaultEntryId = null
        selectedId = null
        showTab(ADD_CONNECTION)
    }

    fun startEditConnector(connector: SavedConnectorConfig) {
        editingConfig = connector
        configName = connector.name
        configProtocol = connector.protocol
        configEndpoint = connector.endpoint
        configSocketPath = connector.socketPath
        configToken = ""
        configVaultEntryId = connector.vaultEntryId
        showTab(ADD_CONNECTION)
    }

    fun back() {
        when {
            tab == ADD_CONNECTION && editingConfig != null -> {
                editingConfig = null
                showTab(CONNECTIONS)
            }
            selectedId != null -> {
                selectedId = null
                message = null
                error = null
            }
            tab != CONNECTIONS -> showTab(CONNECTIONS)
            else -> onBack()
        }
    }
    EntryBackHandler(enabled = tab != CONNECTIONS || selectedId != null, onBack = ::back)

    LaunchedEffect(configStore, reloadKey) {
        loading = true
        loadFailed = false
        try {
            val (configs, entries) = configuration.loadWithCredentials(vaultRepo::listAll)
            saved = configs
            vaultEntries = entries
            if (selectedId != null && configs.none { it.id == selectedId }) selectedId = null
            val present = configs.toSet()
            healthByConfig = healthByConfig.filterKeys { it in present }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadFailed = true
        } finally {
            loading = false
        }
    }

    fun perform(failureMessage: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        message = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message?.take(120)?.takeIf(String::isNotBlank) ?: failureMessage
            } finally {
                busy = false
            }
        }
    }

    fun checkSaved(connector: SavedConnectorConfig) = perform("未能测试连接，请检查配置和凭据") {
        val health = diagnostics.probeSaved(connector, configStore)
        healthByConfig = healthByConfig + (connector to health)
    }

    fun toggleSavedEnabled(connector: SavedConnectorConfig, enabled: Boolean) = perform("无法更新连接状态") {
        val updated = configuration.save(connector.copy(enabled = enabled))
        saved = saved.orEmpty().map { if (it.id == updated.id) updated else it }
        message = if (enabled) "连接已启用" else "连接已停用"
        reloadKey++
        onChanged()
    }

    val savedByProtocol = remember(saved) { saved.orEmpty().groupBy { it.protocol } }

    MiuixScaffoldPage(
        title = when {
            tab == ADD_CONNECTION && editingConfig != null -> "编辑连接"
            selected != null && tab == CONNECTIONS -> selected.name
            tab == BASE_SERVICES -> "邮箱与网盘"
            tab == ADD_CONNECTION -> "添加连接"
            tab == DIAGNOSTICS -> "连接诊断"
            else -> if (embedded) "扩展中心" else "外部连接与协作"
        },
        compactTitle = embedded || tab != CONNECTIONS || selectedId != null,
        onBack = ::back,
        listState = when (tab) {
            ADD_CONNECTION -> addList
            DIAGNOSTICS -> diagnosticsList
            else -> if (selectedId == null) connectionsList else connectionDetailList
        },
        aboveContent = {
            if (embedded && tab == CONNECTIONS && selectedId == null) workshopTabs?.invoke()
        },
        actions = {
            if (tab == CONNECTIONS && selectedId == null) {
                IconButton(onClick = { showTab(DIAGNOSTICS) }) {
                    Icon(Icons.Rounded.MonitorHeart, contentDescription = "连接诊断")
                }
                IconButton(enabled = !busy, onClick = { startAddProtocol("websocket") }) {
                    Icon(Icons.Rounded.Add, contentDescription = "添加连接")
                }
                if (!embedded) {
                    IconButton(enabled = !loading && !busy, onClick = { reloadKey++ }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新连接配置")
                    }
                }
                CapabilityCenterOverflowButton(actions = centerActions, enabled = !busy)
            }
        },
    ) {
        if (busy || error != null || message != null) item("connection_feedback") {
            val feedback = error ?: message ?: "正在处理连接…"
            Text(
                text = feedback,
                modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 10.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = if (error != null) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }

        when (tab) {
            CONNECTIONS -> if (selectedId != null) {
                item("connection_detail") {
                    val connector = selected
                    NexoSettingsGroup {
                        if (connector == null) {
                            DetailListRow(if (loading) "正在读取连接配置" else "连接配置暂不可用", icon = Icons.Rounded.Link, onClick = { reloadKey++ })
                        } else {
                            val health = healthByConfig[connector]
                            val check = connectorCheckLabel(connector.protocol)
                            val boundVault = connector.vaultEntryId?.let { vid -> vaultEntries.firstOrNull { it.id == vid } }
                            DetailListRow(protocolLabel(connector.protocol), connector.endpoint.ifBlank { connector.socketPath }.takeIf(String::isNotBlank),
                                protocolIcon(connector.protocol), value = connectionState(connector, health, check), tone = protocolTone(connector.protocol))
                            CapabilityDivider()
                            NexoSettingsSwitchPreference(
                                title = "启用连接",
                                summary = if (connector.enabled) "允许 Agent 与工具调用此连接" else "已停用，不会被工具调用",
                                checked = connector.enabled,
                                enabled = !busy,
                                onCheckedChange = { toggleSavedEnabled(connector, it) },
                            )
                            if (boundVault != null) {
                                CapabilityDivider()
                                DetailListRow("绑定凭证：${boundVault.label}", "${boundVault.host} · ${vaultKindLabel(boundVault.kind)}",
                                    Icons.Rounded.Lock, tone = NexoIconTone.MODEL, onClick = { showTab(VAULT) })
                            }
                            CapabilityDivider()
                            DetailListRow("编辑连接与凭据", "修改名称、地址、Token 或绑定凭证保险箱",
                                Icons.Rounded.Edit, tone = NexoIconTone.DATA, enabled = !busy && !loadFailed, onClick = { startEditConnector(connector) })
                            if (check != null) {
                                CapabilityDivider()
                                DetailListRow(check, icon = Icons.Rounded.Refresh, enabled = !busy && connector.enabled, onClick = { checkSaved(connector) })
                            }
                            CapabilityDivider()
                            DetailListRow("删除连接", icon = Icons.Rounded.DeleteOutline, tone = NexoIconTone.RISK,
                                enabled = !busy && !loadFailed, onClick = { deleting = connector })
                        }
                    }
                }
            } else {
                item("credential_vault_entry") {
                    SmallTitle("统一凭证")
                    NexoSettingsGroup {
                        DetailListRow(
                            title = "统一凭证保险箱",
                            subtitle = "网页登录会话、账号密码与 API 令牌，按域名加密复用",
                            icon = Icons.Rounded.Lock,
                            tone = NexoIconTone.MODEL,
                            value = if (vaultEntries.isNotEmpty()) "${vaultEntries.size} 项" else "管理",
                            onClick = { showTab(VAULT) },
                        )
                    }
                }
                item("mail_and_cloud_drives") {
                    SmallTitle("邮箱与网盘")
                    NexoSettingsGroup {
                        DetailListRow(
                            title = "邮箱与网盘",
                            subtitle = baseServicesSummary,
                            icon = Icons.Rounded.Mail,
                            tone = if (reauthBaseCount > 0) NexoIconTone.RISK else NexoIconTone.DATA,
                            value = when {
                                reauthBaseCount > 0 -> "需重新授权"
                                connectedBaseCount > 0 -> "已连接 $connectedBaseCount"
                                else -> "未连接"
                            },
                            onClick = { showTab(BASE_SERVICES) },
                        )
                    }
                }
                item("connection_protocols") {
                    SmallTitle("连接协议")
                    NexoSettingsGroup {
                        DetailListRow(
                            title = "REST API / OpenAPI",
                            subtitle = "导入 OpenAPI 规范、粘贴文档或单接口配置",
                            icon = Icons.Rounded.Api,
                            tone = NexoIconTone.DATA,
                            onClick = onOpenRest,
                        )
                        CapabilityDivider()
                        DetailListRow(
                            title = "A2A Agent",
                            subtitle = "多智能体协作与远端代理节点",
                            icon = Icons.Rounded.Groups,
                            tone = NexoIconTone.AUTOMATION,
                            onClick = onOpenA2A,
                        )
                        val networkRows = listOf(
                            Triple("websocket", "WebSocket", "双向实时长连接通道"),
                            Triple("graphql", "GraphQL", "结构化图查询与变更端点"),
                            Triple("jsonrpc", "JSON-RPC 2.0", "标准远程过程调用接口"),
                            Triple("sse", "SSE 事件流", "服务端单向实时事件订阅"),
                            Triple("rest", "通用 HTTP / REST", "自定义端点、请求头与网页会话"),
                        )
                        networkRows.forEach { (proto, title, sub) ->
                            val count = savedByProtocol[proto].orEmpty().size
                            CapabilityDivider()
                            DetailListRow(
                                title = title,
                                subtitle = sub,
                                icon = protocolIcon(proto),
                                tone = protocolTone(proto),
                                value = if (count > 0) "$count 个" else "添加",
                                onClick = { startAddProtocol(proto) },
                            )
                        }
                    }
                }
                item("saved_intro") {
                    SmallTitle("已保存连接 (${saved.orEmpty().size})")
                    if (loading || loadFailed || saved.orEmpty().isEmpty()) {
                        NexoSettingsGroup {
                            when {
                                loading -> DetailListRow("正在读取连接配置", icon = Icons.Rounded.Link)
                                loadFailed -> DetailListRow(
                                    "连接配置读取失败",
                                    "点按重试",
                                    Icons.Rounded.WarningAmber,
                                    onClick = { reloadKey++ },
                                )
                                else -> DetailListRow(
                                    title = "暂无自定义连接",
                                    subtitle = "点按上方任一协议即可快速创建",
                                    icon = Icons.Rounded.Add,
                                    onClick = { startAddProtocol("websocket") },
                                )
                            }
                        }
                    }
                }
                val current = saved.takeUnless { loading || loadFailed }.orEmpty()
                items(current, key = { "saved:${it.id}" }) { connector ->
                    val health = healthByConfig[connector]
                    val check = connectorCheckLabel(connector.protocol)
                    val state = connectionState(connector, health, check)
                    val vaultHint = connector.vaultEntryId?.let { vid ->
                        vaultEntries.firstOrNull { it.id == vid }?.label?.let { " · 凭证:$it" }
                    }.orEmpty()
                    NexoSettingsGroup {
                        DetailListRow(
                            title = connector.name,
                            subtitle = "${protocolLabel(connector.protocol)} · $state$vaultHint",
                            icon = protocolIcon(connector.protocol),
                            tone = if (health?.available == false && connector.enabled) NexoIconTone.RISK else protocolTone(connector.protocol),
                            value = if (connector.enabled) "已启用" else "已停用",
                            onClick = {
                                connectionDetailList.requestScrollToItem(0)
                                selectedId = connector.id
                            },
                        )
                    }
                }
                item("local_bridges_section") {
                    SmallTitle("本机高级桥接")
                    NexoSettingsGroup {
                        CapabilityDisclosure(
                            title = "Unix Socket 与 Android 本机桥接",
                            summary = "Unix Socket、Intent、Broadcast、MediaStore、SQLite、Shell/STDIO",
                            expanded = localBridgesExpanded,
                            onClick = { localBridgesExpanded = !localBridgesExpanded },
                        )
                        if (localBridgesExpanded) {
                            localBridgeProtocols.forEach { proto ->
                                CapabilityDivider()
                                DetailListRow(
                                    title = protocolLabel(proto),
                                    subtitle = localBridgeDescription(proto),
                                    icon = protocolIcon(proto),
                                    tone = protocolTone(proto),
                                    value = "添加",
                                    onClick = { startAddProtocol(proto) },
                                )
                            }
                        }
                    }
                }
            }

            BASE_SERVICES -> {
                item { SmallTitle("网盘") }
                item {
                    val status115 = baseServiceStatuses["pan115"] ?: ConnectorBaseServiceStatus(ConnectorServiceAuthState.DISCONNECTED)
                    val status123 = baseServiceStatuses["pan123"] ?: ConnectorBaseServiceStatus(ConnectorServiceAuthState.DISCONNECTED)
                    NexoSettingsGroup {
                        DetailListRow("115 云盘", if (status115.state == ConnectorServiceAuthState.NEEDS_REAUTH) "授权已过期，请重新扫码授权" else null,
                            Icons.Rounded.Cloud, value = status115.state.label, tone = authToneFor(status115.state), onClick = { service = "pan115" })
                        CapabilityDivider()
                        DetailListRow("123 云盘", if (status123.state == ConnectorServiceAuthState.NEEDS_REAUTH) "授权已过期，请重新连接" else null,
                            Icons.Rounded.Cloud, value = status123.state.label, tone = authToneFor(status123.state), onClick = { service = "pan123" })
                    }
                }
                item { SmallTitle("邮箱") }
                items(MailDirectory.providers, key = { it.id }) { preset ->
                    val status = baseServiceStatuses[preset.id] ?: ConnectorBaseServiceStatus(ConnectorServiceAuthState.DISCONNECTED)
                    NexoSettingsGroup {
                        DetailListRow(preset.name, if (status.readFailed) "凭据异常" else status.detail, Icons.Rounded.Mail, value = status.state.label,
                            tone = authToneFor(status.state), onClick = { service = preset.id })
                    }
                }
            }

            ADD_CONNECTION -> {
                item("manual_connection") {
                    val editing = editingConfig
                    SmallTitle(if (editing != null) "编辑连接配置" else "新建协议连接")
                    NexoSettingsGroup {
                        Column(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TextField(
                                value = configName,
                                onValueChange = { configName = it.take(80); error = null },
                                label = "连接名称",
                                singleLine = true,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            DialogChoicePreference(
                                title = "连接协议",
                                value = protocolLabel(configProtocol),
                                options = manualProtocols.map(::protocolLabel),
                                selectedIndex = manualProtocols.indexOf(configProtocol).coerceAtLeast(0),
                                enabled = !busy,
                                onSelectedIndexChange = {
                                    val next = manualProtocols[it]
                                    if (next != configProtocol) {
                                        configProtocol = next
                                        if (editing == null) {
                                            configEndpoint = ""
                                            configSocketPath = ""
                                            configToken = ""
                                            configVaultEntryId = null
                                        }
                                        error = null
                                    }
                                },
                            )
                            val network = configProtocol in SavedConnectorConfig.NETWORK_PROTOCOLS
                            if (network) {
                                TextField(
                                    value = configEndpoint,
                                    onValueChange = { configEndpoint = it.take(4_096); error = null },
                                    label = "连接地址",
                                    supportingText = when (configProtocol) {
                                        "websocket" -> "wss:// 或本机 ws://"
                                        else -> "https:// 或本机 http://"
                                    },
                                    singleLine = true,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                TextField(
                                    value = configToken,
                                    onValueChange = { configToken = it.take(8_192) },
                                    label = "Bearer Token",
                                    supportingText = if (editing != null) "留空则保留原 Token" else "可选，加密保存在本机",
                                    singleLine = true,
                                    enabled = !busy,
                                    visualTransformation = PasswordVisualTransformation(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                val vaultOptions = listOf("不绑定（自动按域名匹配）") + vaultEntries.map {
                                    "${it.label} (${it.host})"
                                }
                                val selectedVaultIdx = if (configVaultEntryId == null) 0 else {
                                    val idx = vaultEntries.indexOfFirst { it.id == configVaultEntryId }
                                    if (idx >= 0) idx + 1 else 0
                                }
                                DialogChoicePreference(
                                    title = "凭证保险箱",
                                    value = vaultOptions[selectedVaultIdx],
                                    options = vaultOptions,
                                    selectedIndex = selectedVaultIdx,
                                    enabled = !busy,
                                    onSelectedIndexChange = { idx ->
                                        configVaultEntryId = if (idx == 0) null else vaultEntries[idx - 1].id
                                    },
                                )
                                TextButton(
                                    text = "网页登录获取凭证",
                                    enabled = !busy && configEndpoint.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        val loginUrl = configEndpoint.trim()
                                            .replaceFirst("wss://", "https://", ignoreCase = true)
                                            .replaceFirst("ws://", "http://", ignoreCase = true)
                                        webLoginLauncher.launch(
                                            ConnectorWebLoginActivity.createIntent(
                                                context = activityContext,
                                                initialUrl = loginUrl,
                                                label = configName.ifBlank { protocolLabel(configProtocol) },
                                                targetHost = CredentialVaultRepository.normalizeHost(loginUrl),
                                                vaultEntryId = configVaultEntryId.orEmpty(),
                                            ),
                                        )
                                    },
                                )
                            }
                            if (configProtocol == "unix_socket") {
                                TextField(
                                    value = configSocketPath,
                                    onValueChange = { configSocketPath = it.take(4_096); error = null },
                                    label = "Socket 路径",
                                    supportingText = "以 / 开头使用文件系统命名空间，否则为抽象命名空间",
                                    singleLine = true,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            NexoEqualButtonRow(
                                actions = listOf(
                                    NexoDialogActionSpec(
                                        text = if (editing != null) "保存修改" else "保存连接",
                                        primary = true,
                                        enabled = !busy && !loading && !loadFailed && saved != null &&
                                            configName.isNotBlank() &&
                                            (!network || configEndpoint.isNotBlank()) &&
                                            (configProtocol != "unix_socket" || configSocketPath.isNotBlank()),
                                        onClick = {
                                            val (config, token) = connectorDraft(
                                                editing, configName, configProtocol, configEndpoint,
                                                configSocketPath, configVaultEntryId, configToken,
                                            )
                                            perform("无法保存连接，请核对地址和协议后重试") {
                                                val persisted = configuration.save(config, token)
                                                saved = if (editing != null) {
                                                    saved.orEmpty().map { if (it.id == persisted.id) persisted else it }
                                                } else {
                                                    saved.orEmpty() + persisted
                                                }
                                                editingConfig = null
                                                configName = ""
                                                configEndpoint = ""
                                                configSocketPath = ""
                                                configToken = ""
                                                configVaultEntryId = null
                                                showTab(CONNECTIONS)
                                                message = if (editing != null) "连接修改已保存" else "连接已保存，尚未测试"
                                                reloadKey++
                                                onChanged()
                                            }
                                        },
                                    ),
                                    NexoDialogActionSpec(
                                        text = "取消",
                                        enabled = !busy,
                                        onClick = { back() },
                                    ),
                                ),
                            )
                            if (loadFailed) TextButton(text = "重试读取已保存连接", onClick = { reloadKey++ })
                        }
                    }
                }
            }

            DIAGNOSTICS -> {
                item("diagnostics_scope") { AbilitySectionNote("仅代表本次检查，不计入调用记录。") }
                item("android_test") {
                    SmallTitle("Android 本机")
                    NexoSettingsGroup {
                        DetailListRow("本机能力无统一测试", "取决于目标应用与系统权限", Icons.Rounded.Android, tone = NexoIconTone.TOOL)
                    }
                }
                item("websocket_test") {
                    SmallTitle("临时 WebSocket 测试")
                    NexoSettingsGroup {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            TextField(
                                value = testEndpoint,
                                onValueChange = { testEndpoint = it.take(4_096); webSocketHealth = null; error = null },
                                label = "连接地址",
                                supportingText = "WebSocket 地址（ws:// 或 wss://）",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            TextButton(
                                text = "测试连接",
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !busy && testEndpoint.isNotBlank(),
                                onClick = {
                                    val endpoint = testEndpoint.trim()
                                    webSocketHealth = null
                                    perform("无法测试，请检查 WebSocket 地址和网络") {
                                        val result = diagnostics.probeWebSocket(endpoint)
                                        if (testEndpoint.trim() == endpoint) webSocketHealth = result
                                    }
                                },
                            )
                        }
                        webSocketHealth?.let { ConnectorProbeResult(it, "WebSocket") }
                    }
                }
            }
        }
    }

    deleting?.let { connector ->
        WindowDialog(
            show = true,
            title = "删除连接？",
            summary = "将删除「${connector.name}」的配置及其保存的凭据。",
            onDismissRequest = { deleting = null },
        ) {
            MiuixDialogActions(
                cancelText = stringResource(R.string.action_cancel),
                confirmText = "删除",
                destructive = true,
                confirmEnabled = !busy,
                onCancel = { deleting = null },
                onConfirm = {
                    deleting = null
                    perform("无法删除连接，请刷新后重试") {
                        configuration.remove(connector)
                        saved = saved.orEmpty().filterNot { it.id == connector.id }
                        healthByConfig = healthByConfig - connector
                        selectedId = null
                        message = "连接已删除"
                        reloadKey++
                        onChanged()
                    }
                },
            )
        }
    }
}

private fun connectionState(connector: SavedConnectorConfig, health: ConnectorHealth?, check: String?) = when {
    !connector.enabled -> "已停用"
    check == null -> "无单独检查"
    health == null -> "本次未检查"
    health.available -> "${check}通过"
    else -> "${check}未通过"
}

@Composable
private fun ConnectorProbeResult(health: ConnectorHealth, label: String) {
    DetailListRow(
        title = "$label${if (health.available) "测试通过" else "测试未通过"}",
        subtitle = if (health.available) "已建立测试连接；未运行工具" else "请核对地址、网络及服务是否允许连接",
        icon = if (health.available) Icons.Rounded.Webhook else Icons.Rounded.WarningAmber,
        tone = if (health.available) NexoIconTone.DATA else NexoIconTone.RISK,
    )
}

private fun connectorCheckLabel(protocol: String): String? = when (protocol) {
    "rest" -> "地址校验"
    "sqlite" -> "数据库文件检查"
    "websocket", "jsonrpc", "graphql", "sse", "unix_socket" -> "连接测试"
    else -> null
}

private fun authToneFor(state: ConnectorServiceAuthState): NexoIconTone = when (state) {
    ConnectorServiceAuthState.CONNECTED -> NexoIconTone.DATA
    ConnectorServiceAuthState.NEEDS_REAUTH -> NexoIconTone.RISK
    ConnectorServiceAuthState.DISCONNECTED -> NexoIconTone.SYSTEM
}

private fun protocolIcon(protocol: String): ImageVector = when (protocol) {
    "websocket" -> Icons.Rounded.Cable
    "graphql" -> Icons.Rounded.Hub
    "jsonrpc" -> Icons.Rounded.Code
    "sse" -> Icons.Rounded.Stream
    "rest" -> Icons.Rounded.Public
    "unix_socket", "shell", "stdio" -> Icons.Rounded.Terminal
    "intent", "broadcast", "mediastore", "sqlite" -> Icons.Rounded.Android
    else -> Icons.Rounded.Language
}

private fun protocolTone(protocol: String): NexoIconTone = when (protocol) {
    "websocket" -> NexoIconTone.MODEL
    "graphql" -> NexoIconTone.TOOL
    "jsonrpc" -> NexoIconTone.SYSTEM
    "sse" -> NexoIconTone.MEMORY
    "rest" -> NexoIconTone.DATA
    "unix_socket", "shell", "stdio" -> NexoIconTone.AUTOMATION
    else -> NexoIconTone.TOOL
}

private fun localBridgeDescription(protocol: String): String = when (protocol) {
    "unix_socket" -> "通过文件系统或抽象 LocalSocket 通信"
    "intent" -> "查询应用包或打开 Android Intent / ContentProvider"
    "broadcast" -> "按显式 Action 与目标包发送广播"
    "mediastore" -> "只读查询相册、视频与音频元数据"
    "sqlite" -> "对本机核心数据库执行只读 SELECT"
    "shell", "stdio" -> "在工作区执行受限 Shell 命令"
    else -> "本机能力桥接"
}

private fun protocolLabel(protocol: String): String = when (protocol) {
    "websocket" -> "WebSocket"
    "jsonrpc" -> "JSON-RPC 2.0"
    "graphql" -> "GraphQL"
    "sse" -> "SSE 事件流"
    "rest" -> "通用 HTTP / REST"
    "unix_socket" -> "Unix Socket"
    "intent" -> "Android Intent"
    "broadcast" -> "Android Broadcast"
    "mediastore" -> "MediaStore"
    "sqlite" -> "SQLite"
    "shell" -> "Shell"
    "stdio" -> "STDIO"
    else -> protocol
}
