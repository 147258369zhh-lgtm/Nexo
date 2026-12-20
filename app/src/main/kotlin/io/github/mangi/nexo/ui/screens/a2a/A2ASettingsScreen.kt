package io.github.mangi.nexo.ui.screens.a2a

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager
import io.github.mangi.nexo.agent.network.RemoteEndpointDiscovery
import io.github.mangi.nexo.agent.network.RemoteEndpointEvidence
import io.github.zhh_lgtm.nexo.ui.capabilities.ComputerPeer
import io.github.zhh_lgtm.nexo.ui.capabilities.ComputerPeersPanel
import java.net.URI
import io.github.mangi.nexo.fork.a2a.A2AAccessPolicyStore
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import io.github.mangi.nexo.fork.a2a.A2AInboundApprovalRepository
import io.github.mangi.nexo.fork.a2a.A2AInboundConfigStore
import io.github.mangi.nexo.fork.a2a.A2AInboundService
import io.github.mangi.nexo.fork.a2a.A2AInboundSnapshot
import io.github.mangi.nexo.fork.a2a.A2APairingCode
import io.github.mangi.nexo.fork.a2a.A2AToolAccess
import io.github.mangi.nexo.fork.a2a.A2AToolTier
import io.github.mangi.nexo.fork.a2a.A2ATransportMode
import io.github.mangi.nexo.fork.a2a.approvalPeerId
import io.github.mangi.nexo.fork.a2a.credentialGrants
import io.github.mangi.nexo.fork.a2a.isManualPeerEndpointAllowed
import io.github.mangi.nexo.fork.a2a.peerConnections
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoUniformDialogButton
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField

/** A2A peer registry. Remote agents remain behind explicit host allowlisting and quarantine. */
@Composable
internal fun A2ASettingsScreen(
    onBack: () -> Unit,
    onOpenTailscale: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connections = remember(context.applicationContext) { peerConnections(context.applicationContext) }
    val repository = connections.repository
    val inboundStore = remember(context.applicationContext) { A2AInboundConfigStore(context.applicationContext) }
    val accessStore = remember(context.applicationContext) { A2AAccessPolicyStore(context.applicationContext) }
    val approvalRepository = remember(context.applicationContext) { A2AInboundApprovalRepository(context.applicationContext) }
    val pendingApprovals by remember(approvalRepository) { approvalRepository.observe() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var inbound by remember { mutableStateOf(A2AInboundSnapshot(false, A2AInboundConfigStore.DEFAULT_PORT, null, null, "", null)) }
    var peerTiers by remember { mutableStateOf(emptyMap<String, String>()) }
    var tailscaleActive by remember { mutableStateOf(false) }
    var tailscaleIp by remember { mutableStateOf<String?>(null) }
    var tailscaleMagicDns by remember { mutableStateOf<String?>(null) }
    val grants = inbound.credentialGrants(peerTiers)
    val currentCredentialTiers = grants.currentCredentialTiers
    val inactiveAuthorizationCount = grants.inactiveAuthorizationCount
    var showCreatePeerTokenDialog by remember { mutableStateOf(false) }
    var newPeerTokenLabel by remember { mutableStateOf("") }
    var inboundLoaded by remember { mutableStateOf(false) }
    var inboundSaving by remember { mutableStateOf(false) }
    val agents by remember(repository) { repository.observeAgents() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val tasks by remember(repository) { repository.observeTasks() }.collectAsStateWithLifecycle(initialValue = emptyList())
    var showAddDialog by remember { mutableStateOf(false) }
    var editingAgent by remember { mutableStateOf<A2AAgentEntity?>(null) }
    var displayName by remember { mutableStateOf("") }
    var cardUrl by remember { mutableStateOf("") }
    var endpointOverride by remember { mutableStateOf("") }
    var bearerToken by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var pairingNotice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showInboundToken by remember { mutableStateOf(false) }
    var inboundPermissionError by remember { mutableStateOf<String?>(null) }
    var editingAccessPeer by remember { mutableStateOf<String?>(null) }
    var selectedAccessTools by remember { mutableStateOf(emptySet<String>()) }
    var externalEndpoint by remember { mutableStateOf(inbound.advertisedEndpointUrl.orEmpty()) }
    var transportMode by remember { mutableStateOf(inbound.transportMode) }
    var endpointError by remember { mutableStateOf<String?>(null) }
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    val agentsListState = rememberLazyListState()
    val serviceListState = rememberLazyListState()
    val authorizationListState = rememberLazyListState()
    val tasksListState = rememberLazyListState()
    val listState = when (selectedTab) {
        1 -> serviceListState
        2 -> authorizationListState
        3 -> tasksListState
        else -> agentsListState
    }
    var ignoringBatteryOptimizations by remember { mutableStateOf(false) }
    LaunchedEffect(inboundStore) {
        try {
            inboundStore.observe().collect { inbound = it; inboundLoaded = true }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            inboundPermissionError = failure.message ?: "无法读取 A2A 配置"
        }
    }
    LaunchedEffect(accessStore) {
        accessStore.observePeers().collect { peerTiers = it }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var discoveredPeers by remember { mutableStateOf(emptyList<ComputerPeer>()) }
    var discoveryStatus by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context, lifecycleOwner, selectedTab) {
        if (selectedTab != 0) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val lanAllowed = LocalNetworkPermission.accessState(context) != LocalNetworkPermission.AccessState.DENIED
            discoveryStatus = if (lanAllowed) null else "局域网权限未开启"
            val discovery = RemoteEndpointDiscovery(context, NexoGlobalTailscaleManager.get(context))
            val discoveryScope = this
            val session = discovery.discoverPeers(discoveryScope, enableLan = lanAllowed) { update ->
                discoveryScope.launch {
                    discoveredPeers = update.peers.map { peer ->
                        val address = peer.port?.let { port ->
                            URI(peer.scheme, null, peer.host, port, null, null, null).toASCIIString()
                        } ?: peer.host
                        ComputerPeer(peer.name, address, if (peer.evidence == RemoteEndpointEvidence.LAN_SERVICE) "mDNS" else "Tailscale")
                    }
                    discoveryStatus = when {
                        !lanAllowed -> "局域网权限未开启"
                        update.errors.isNotEmpty() -> "部分发现服务不可用"
                        else -> null
                    }
                }
            }
            try { kotlinx.coroutines.awaitCancellation() } finally {
                session.close()
                discoveredPeers = emptyList()
            }
        }
    }
    LaunchedEffect(inboundStore, accessStore, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val refreshed = withContext(Dispatchers.IO) { inboundStore.snapshot() to accessStore.peerTiers() }
                inbound = refreshed.first
                peerTiers = refreshed.second
                tailscaleActive = NexoNetworkProxyProvider.isTailscaleActive()
                tailscaleIp = NexoNetworkProxyProvider.currentTailnetIp()
                tailscaleMagicDns = NexoNetworkProxyProvider.currentMagicDnsName()
                delay(5_000)
            }
        }
    }
    LaunchedEffect(inbound.advertisedEndpointUrl, inbound.transportMode) {
        externalEndpoint = inbound.advertisedEndpointUrl.orEmpty()
        transportMode = inbound.transportMode
    }
    fun changeInbound(endpoint: Boolean = false, operation: suspend () -> Unit) {
        if (!inboundLoaded || inboundSaving) return
        inboundSaving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { operation() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (endpoint) endpointError = failure.message ?: "对外地址无效"
                else inboundPermissionError = failure.message ?: "无法保存 A2A 配置"
            } finally {
                inboundSaving = false
            }
        }
    }
    editingAccessPeer?.let { peerId ->
        A2AInboundToolAccessDialog(
            selectedAccessTools = selectedAccessTools,
            onSelectedAccessToolsChange = { selectedAccessTools = it },
            onDismiss = { editingAccessPeer = null },
            onConfirm = { tools ->
                changeInbound { accessStore.setCustomTools(peerId, tools) }
                editingAccessPeer = null
            },
        )
    }
    A2ACreatePeerTokenDialog(
        show = showCreatePeerTokenDialog,
        label = newPeerTokenLabel,
        onLabelChange = { newPeerTokenLabel = it },
        busy = inboundSaving,
        onDismiss = { showCreatePeerTokenDialog = false },
        onConfirm = {
            val label = newPeerTokenLabel.trim()
            if (label.isEmpty()) return@A2ACreatePeerTokenDialog
            changeInbound {
                val (record, secret) = accessStore.createPeerToken(inboundStore, label)
                withContext(Dispatchers.Main) {
                    copyText(context, "对端 Token (${record.label})", secret, sensitive = true)
                    newPeerTokenLabel = ""
                    showCreatePeerTokenDialog = false
                }
            }
        },
    )
    val enableInbound: () -> Unit = {
        changeInbound { A2AInboundService.enable(context.applicationContext, inboundStore) }
    }
    LaunchedEffect(inbound.token) {
        if (inbound.token.isNotBlank()) {
            runCatching {
                withContext(Dispatchers.IO) { accessStore.observePeer(A2AAccessPolicyStore.tokenPeerId(inbound.token)) }
            }.onFailure { failure ->
                inboundPermissionError = failure.message ?: "无法初始化 A2A 权限"
            }
        }
    }
    val localNetworkPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            inboundPermissionError = null
            enableInbound()
        } else {
            inboundPermissionError = "需要“本地网络”权限，其他设备才能访问 Nexo。"
        }
    }
    val batteryOptimizationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        scope.launch {
            ignoringBatteryOptimizations = withContext(Dispatchers.IO) {
                context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
            }
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    ignoringBatteryOptimizations = withContext(Dispatchers.IO) {
                        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    fun importPairingFromClipboard() {
        editingAgent = null
        endpointOverride = ""
        bearerToken = ""
        val raw = readClipboardText(context)
        if (raw.isNullOrBlank()) {
            pairingNotice = null
            error = "剪贴板中没有可导入的 A2A 连接信息"
            showAddDialog = true
            return
        }
        runCatching { A2APairingCode.decode(raw) }
            .onSuccess { pairing ->
                displayName = pairing.displayName
                cardUrl = pairing.agentCardUrl
                bearerToken = pairing.bearerToken.orEmpty()
                error = null
                pairingNotice = "已从剪贴板填入连接信息，请核对后添加。"
                showAddDialog = true
            }
            .onFailure { failure ->
                pairingNotice = null
                error = failure.message ?: "A2A 连接信息格式不正确"
                showAddDialog = true
            }
    }
    val realListening = inbound.enabled &&
        inbound.lastProbeHealthy == true &&
        (inbound.lastProbeAt ?: 0L) > 0L &&
        System.currentTimeMillis() - requireNotNull(inbound.lastProbeAt) < 45_000L

    MiuixScaffoldPage(
        title = "A2A Agent",
        onBack = onBack,
        listState = listState,
        aboveContent = {
            Column {
                NexoSettingsTabs(
                    tabs = listOf(
                        stringResource(R.string.settings_tab_connections),
                        stringResource(R.string.settings_tab_local_service),
                        stringResource(R.string.settings_tab_authorization),
                        stringResource(R.string.settings_tab_tasks),
                    ),
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it },
                )
                listOfNotNull(
                    error.takeUnless { showAddDialog },
                    inboundPermissionError,
                    inbound.lastError?.let { "服务端错误：$it" },
                    endpointError,
                ).distinct().forEach { message ->
                    Text(
                        text = message,
                        color = StatusError,
                        style = MiuixTheme.textStyles.footnote1,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                if (pendingApprovals.isNotEmpty()) {
                    TextButton(
                        text = "等待本机授权 · ${pendingApprovals.size}",
                        onClick = { selectedTab = 2 },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                val taskIssueCount = tasks.count { it.errorCode != null || it.cancelUnconfirmed }
                if (taskIssueCount > 0) {
                    TextButton(
                        text = "任务需处理 · $taskIssueCount",
                        onClick = { selectedTab = 3 },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        },
        actions = {
            IconButton(
                enabled = !busy,
                onClick = ::importPairingFromClipboard,
            ) {
                Icon(NexoIcons.ContentPaste, contentDescription = stringResource(R.string.a2a_import_pairing_from_clipboard))
            }
            IconButton(
                enabled = !busy,
                onClick = {
                    editingAgent = null
                    displayName = ""
                    cardUrl = ""
                    endpointOverride = ""
                    bearerToken = ""
                    error = null
                    pairingNotice = null
                    showAddDialog = true
                },
            ) {
                Icon(NexoIcons.Add, contentDescription = stringResource(R.string.a2a_add_agent))
            }
        },
        overlay = {
            A2AAddPeerDialog(
                show = showAddDialog,
                editingAgent = editingAgent,
                displayName = displayName,
                onDisplayNameChange = { displayName = it },
                cardUrl = cardUrl,
                onCardUrlChange = { cardUrl = it },
                endpointOverride = endpointOverride,
                onEndpointOverrideChange = { endpointOverride = it },
                bearerToken = bearerToken,
                onBearerTokenChange = { bearerToken = it },
                pairingNotice = pairingNotice,
                error = error,
                busy = busy,
                onImportClipboard = ::importPairingFromClipboard,
                onDismiss = { showAddDialog = false },
                onConfirm = {
                    if (busy) return@A2AAddPeerDialog
                    if (!isManualPeerEndpointAllowed(cardUrl)) {
                        error = "请输入 HTTPS 地址，或使用局域网 / Tailscale 主机的 HTTP 地址"
                        return@A2AAddPeerDialog
                    }
                    busy = true
                    error = null
                    scope.launch {
                        runCatching {
                            connections.save(editingAgent, displayName, cardUrl, endpointOverride, bearerToken)
                        }.onSuccess {
                            showAddDialog = false
                            editingAgent = null
                            displayName = ""
                            cardUrl = ""
                            endpointOverride = ""
                            bearerToken = ""
                        }.onFailure {
                            error = it.message ?: "A2A 连接保存失败"
                        }
                        busy = false
                    }
                },
            )
        },
    ) {
        if (selectedTab == 0) item(key = "computer_peers") {
            ComputerPeersPanel(discoveredPeers, discoveryStatus) { peer ->
                editingAgent = null
                displayName = peer.name
                cardUrl = peer.address
                endpointOverride = ""
                bearerToken = ""
                error = null
                pairingNotice = "请核对 Agent Card 地址并填写所需认证信息。"
                showAddDialog = true
            }
        }
        if (selectedTab == 0) item(key = "a2a_intro") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
            ) {
                Text(
                    text = "使用 A2A 1.0 JSON-RPC 双向连接外部 Agent，支持流式任务事件。Nexo 可主动调用已添加的 Agent，也可作为受 Token 保护、独立进程运行的局域网 / Tailscale 服务端接受请求。远端产物默认隔离，需明确批准。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        if (selectedTab == 0 || selectedTab == 1) item(key = "global_tailscale_row") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
            ) {
                NexoSettingsArrowPreference(
                    title = "全局 Tailscale 组网",
                    summary = if (tailscaleActive) {
                        listOfNotNull(tailscaleMagicDns, tailscaleIp)
                            .joinToString(" · ")
                            .ifBlank { "已连接" }
                    } else {
                        "未连接 · 统一在全局 Tailscale 中配置"
                    },
                    trailingValue = if (tailscaleActive) "已连接" else "未启用",
                    onClick = onOpenTailscale,
                )
            }
        }
        if (selectedTab == 1) item(key = "inbound_title") { SmallTitle("本机作为 A2A 服务端") }
        if (selectedTab == 1) item(key = "inbound_service") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "允许其他设备调用这台手机",
                                style = MiuixTheme.textStyles.body1,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = when {
                                    !inbound.enabled -> "关闭 · 不监听任何端口"
                                    realListening -> "真实探测正常 · ${inbound.lastListenAddress ?: inbound.endpointUrl ?: "${inbound.bindAddress}:${inbound.port}"}"
                                    inbound.lastProbeHealthy == false -> "健康探测失败 · 自动恢复中"
                                    else -> "服务已启动 · 等待真实探测"
                                },
                                style = MiuixTheme.textStyles.footnote2,
                                color = when {
                                    realListening -> StatusSuccess
                                    inbound.enabled && inbound.lastProbeHealthy == false -> StatusError
                                    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                                },
                            )
                        }
                        Switch(
                            checked = inbound.enabled,
                            enabled = inboundLoaded && !inboundSaving,
                            onCheckedChange = { enabled ->
                                inboundPermissionError = null
                                if (enabled) {
                                    when (LocalNetworkPermission.accessState(context)) {
                                        LocalNetworkPermission.AccessState.NOT_REQUIRED,
                                        LocalNetworkPermission.AccessState.GRANTED,
                                        -> enableInbound()
                                        LocalNetworkPermission.AccessState.DENIED ->
                                            localNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                                    }
                                } else {
                                    changeInbound {
                                        A2AInboundService.disable(context.applicationContext, inboundStore)
                                    }
                                }
                            },
                        )
                    }
                    inbound.lastListenAddress?.let {
                        Text(
                            text = "服务地址：$it · 自动重启 ${inbound.restartCount} 次",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    NexoEqualButtonRow(
                        actions = listOf(
                            NexoDialogActionSpec(
                                text = "局域网直连",
                                primary = transportMode == A2ATransportMode.DIRECT,
                                onClick = {
                                    changeInbound {
                                        A2AInboundService.setTransport(context.applicationContext, inboundStore, A2ATransportMode.DIRECT) { inbound.enabled }
                                    }
                                },
                            ),
                            NexoDialogActionSpec(
                                text = "Tailscale",
                                primary = transportMode == A2ATransportMode.TAILSCALE,
                                onClick = {
                                    changeInbound {
                                        A2AInboundService.setTransport(context.applicationContext, inboundStore, A2ATransportMode.TAILSCALE) { inbound.enabled }
                                    }
                                },
                            ),
                        ),
                        buttonHeight = 38.dp,
                    )
                    Text(
                        text = if (transportMode == A2ATransportMode.TAILSCALE) {
                            "回环监听 (127.0.0.1:${inbound.port})，由全局 Tailscale 转发"
                        } else {
                            "局域网监听 (0.0.0.0:${inbound.port})，仅接受内网与 Tailscale 来源"
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    TextField(
                        value = externalEndpoint,
                        onValueChange = { externalEndpoint = it.trim().take(500); endpointError = null },
                        label = "对外地址（可选）",
                        supportingText = "留空自动使用本机局域网 / Tailscale 地址（公网需 HTTPS）",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            text = "保存对外地址",
                            onClick = {
                                val endpoint = externalEndpoint.ifBlank { null }
                                changeInbound(endpoint = true) {
                                    A2AInboundService.setEndpoint(context.applicationContext, inboundStore, endpoint) { inbound.enabled }
                                }
                            },
                        )
                    }
                    Text(
                        text = "未设置对外地址时，Agent Card 会按请求 Host 或本机局域网 / Tailscale 地址动态生成。入站请求默认只读，实际能力受对端工具白名单与本机审批约束，高危工具永久关闭。",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (inbound.enabled) {
                        inbound.agentCardUrl?.let { url ->
                            CopyableEndpoint(label = "Agent Card", value = url)
                        }
                        inbound.endpointUrl?.let { url ->
                            CopyableEndpoint(label = "JSON-RPC", value = url)
                        }
                        Text(
                            text = "Bearer Token",
                            style = MiuixTheme.textStyles.footnote1,
                        )
                        Text(
                            text = if (showInboundToken) inbound.token else "••••••••••••••••••••••••",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        NexoEqualButtonRow(
                            actions = listOf(
                                NexoDialogActionSpec(
                                    text = "复制",
                                    primary = true,
                                    onClick = { copyText(context, "Nexo A2A Token", inbound.token, sensitive = true) },
                                ),
                                NexoDialogActionSpec(
                                    text = if (showInboundToken) "隐藏" else "显示",
                                    onClick = { showInboundToken = !showInboundToken },
                                ),
                                NexoDialogActionSpec(
                                    text = "轮换",
                                    onClick = { changeInbound { inboundStore.rotateToken() } },
                                ),
                            ),
                            buttonHeight = 40.dp,
                        )
                        inbound.agentCardUrl?.let { advertisedCardUrl ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    NexoIcons.Link,
                                    contentDescription = null,
                                    tint = MiuixTheme.colorScheme.primary,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "一键配对连接",
                                        style = MiuixTheme.textStyles.body2,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "包含当前 Bearer Token，只发送给你信任的设备。",
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                TextButton(
                                    text = "复制",
                                    onClick = {
                                        copyText(
                                            context = context,
                                            label = "Nexo A2A 配对信息",
                                            value = A2APairingCode.encode(
                                                displayName = "Nexo 手机",
                                                agentCardUrl = advertisedCardUrl,
                                                bearerToken = inbound.token,
                                            ),
                                            sensitive = true,
                                        )
                                    },
                                )
                            }
                        }
                    } else {
                        Text(
                            text = "开启后会生成仅存放于 Android Keystore 的 Bearer Token。",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        if (selectedTab == 1) item(key = "battery_optimization") {
            SmallTitle("后台稳定性")
            A2ABatteryOptimizationCard(
                ignoringBatteryOptimizations = ignoringBatteryOptimizations,
                onRequestIgnoreOptimization = {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${context.packageName}"),
                    )
                    runCatching { batteryOptimizationLauncher.launch(intent) }
                        .onFailure { openAppDetails(context) }
                },
                onOpenBatterySettings = { openAppBatterySettings(context) },
            )
        }
        if (selectedTab == 2) {
            item(key = "approval_title") { SmallTitle("等待本机授权") }
            if (pendingApprovals.isEmpty()) {
                item(key = "approval_empty") {
                    Text(
                        text = "暂无待授权请求",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            } else {
                items(pendingApprovals, key = { "approval_${it.taskId}" }) { task ->
                    val peerLabel = remember(task.accessJson) {
                        task.approvalPeerId() ?: "A2A peer"
                    }
                    val pageHorizontal = io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens.current.spacing.pageHorizontal
                    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "$peerLabel · 任务 ${task.taskId.take(12)}",
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text("请求摘要：${task.prompt.take(100)}", style = MiuixTheme.textStyles.footnote2)
                            TextButton(
                                text = "允许本轮已授权工具继续",
                                onClick = { scope.launch { approvalRepository.decide(task.taskId, true) } },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            TextButton(
                                text = "拒绝",
                                onClick = { scope.launch { approvalRepository.decide(task.taskId, false) } },
                                modifier = Modifier.align(Alignment.End),
                            )
                        }
                    }
                }
            }
        }
        if (selectedTab == 2) item(key = "inbound_tool_access") {
            SmallTitle("对端工具权限")
            Card(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "当前入站凭证默认只读。持有同一 Token 的对端共享此处权限；可按具体工具编辑，调用时仍受本机权限与审批约束。高危能力不能通过此处开启。",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (inactiveAuthorizationCount > 0) {
                        Text(
                            text = "已保留 $inactiveAuthorizationCount 条旧节点名或其他凭证的授权记录；它们不适用于当前凭证，也不会自动继承。请在下方为当前凭证重新选择所需权限。",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    if (currentCredentialTiers.isEmpty()) {
                        Text("正在读取本机入站凭证，读取完成后可设置权限。")
                    } else {
                        currentCredentialTiers.forEach { (peerId, tier) ->
                            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                NexoSingleLineText(
                                    text = "当前入站凭证 · $peerId",
                                    style = MiuixTheme.textStyles.body2,
                                )
                                Text(
                                    text = when (tier) {
                                        A2AToolTier.CUSTOM -> "自定义工具授权"
                                        A2AToolTier.RESTRICTED -> "受限工具已授权"
                                        else -> "只读工具"
                                    },
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = if (tier == A2AToolTier.RESTRICTED) StatusWarning else StatusSuccess,
                                )
                            }
                            NexoEqualButtonRow(
                                actions = listOf(
                                    NexoDialogActionSpec(
                                        text = "只读",
                                        enabled = tier != A2AToolTier.READ_ONLY,
                                        onClick = { changeInbound { accessStore.setTier(peerId, A2AToolTier.READ_ONLY) } },
                                    ),
                                    NexoDialogActionSpec(
                                        text = "授权受限",
                                        enabled = tier != A2AToolTier.RESTRICTED,
                                        onClick = { changeInbound { accessStore.setTier(peerId, A2AToolTier.RESTRICTED) } },
                                    ),
                                ),
                                buttonHeight = 40.dp,
                            )
                            NexoUniformDialogButton(
                                action = NexoDialogActionSpec(
                                    text = "编辑具体工具权限",
                                    enabled = !inboundSaving,
                                    onClick = {
                                        selectedAccessTools = accessStore.editableTools(peerId)
                                        editingAccessPeer = peerId
                                    },
                                ),
                                modifier = Modifier.fillMaxWidth(),
                                height = 40.dp,
                            )
                            Text(
                                text = "当前授权：${accessStore.accessFor(peerId).allowedTools.sorted().joinToString("、").ifBlank { "无" }}",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            Text(
                                text = "永久关闭：${A2AToolAccess.HIGH_RISK_TOOLS.joinToString("、")}",
                                style = MiuixTheme.textStyles.footnote2,
                                color = StatusError,
                            )
                        }
                    }
                    NexoUniformDialogButton(
                        action = NexoDialogActionSpec(
                            text = "新增独立对端 Token",
                            enabled = inboundLoaded && !inboundSaving,
                            onClick = {
                                newPeerTokenLabel = ""
                                showCreatePeerTokenDialog = true
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        height = 40.dp,
                    )
                    inbound.peerTokens.forEach { record ->
                        val peerTier = peerTiers[record.peerId] ?: A2AToolTier.READ_ONLY
                        val toolsSummary = accessStore.accessFor(record.peerId).allowedTools.sorted()
                            .joinToString("、").ifBlank { "无" }
                        A2APeerTokenSection(
                            record = record,
                            tier = peerTier,
                            allowedToolsSummary = toolsSummary,
                            hasPairingEndpoint = inbound.agentCardUrl != null,
                            busy = inboundSaving,
                            onSetTier = { newTier -> changeInbound { accessStore.setTier(record.peerId, newTier) } },
                            onEditTools = {
                                selectedAccessTools = accessStore.editableTools(record.peerId)
                                editingAccessPeer = record.peerId
                            },
                            onCopyToken = {
                                changeInbound {
                                    val secret = inboundStore.loadPeerTokenSecret(record.tokenId)
                                        ?: error("无法读取该对端 Token")
                                    withContext(Dispatchers.Main) {
                                        copyText(context, "对端 Token (${record.label})", secret, sensitive = true)
                                    }
                                }
                            },
                            onCopyPairing = {
                                val card = inbound.agentCardUrl ?: return@A2APeerTokenSection
                                changeInbound {
                                    val secret = inboundStore.loadPeerTokenSecret(record.tokenId)
                                        ?: error("无法读取该对端 Token")
                                    withContext(Dispatchers.Main) {
                                        copyText(
                                            context = context,
                                            label = "配对信息 (${record.label})",
                                            value = A2APairingCode.encode(
                                                displayName = "Nexo 手机",
                                                agentCardUrl = card,
                                                bearerToken = secret,
                                            ),
                                            sensitive = true,
                                        )
                                    }
                                }
                            },
                            onRotate = {
                                changeInbound {
                                    val (rotated, secret) = accessStore.rotatePeerToken(inboundStore, record.tokenId)
                                    withContext(Dispatchers.Main) {
                                        copyText(context, "新对端 Token (${rotated.label})", secret, sensitive = true)
                                    }
                                }
                            },
                            onRevoke = { changeInbound { inboundStore.revokePeerToken(record.tokenId) } },
                        )
                    }
                }
            }
        }
        if (selectedTab == 0) item(key = "agent_title") { SmallTitle("已连接 Agent") }
        if (selectedTab == 0 && agents.isEmpty()) {
            item(key = "agent_empty") {
                Card(modifier = Modifier.padding(horizontal = 16.dp)) {
                    ListEmptyState(
                        title = "尚未添加 A2A Agent",
                        summary = "先取得对方的 Agent Card 地址，再通过右上角添加。",
                        icon = NexoIcons.CloudQueue,
                        action = {
                            TextButton(text = "添加 Agent", onClick = {
                                editingAgent = null
                                displayName = ""
                                cardUrl = ""
                                endpointOverride = ""
                                bearerToken = ""
                                error = null
                                pairingNotice = null
                                showAddDialog = true
                            })
                        },
                    )
                }
            }
        } else if (selectedTab == 0) {
            items(agents, key = { it.id }) { agent ->
                A2AAgentCard(
                    agent = agent,
                    onEnabledChange = { enabled ->
                        scope.launch {
                            runCatching { repository.setAgentEnabled(agent.id, enabled) }
                                .onFailure { failure ->
                                    NexoNotice.show(
                                        context,
                                        failure.message ?: "无法更新 A2A Agent 状态",
                                        NexoNotice.LONG,
                                    )
                                }
                        }
                    },
                    onRefresh = {
                        scope.launch {
                            runCatching {
                                connections.refresh(agent)
                            }.onFailure { failure -> error = failure.message ?: "Agent Card 刷新失败" }
                        }
                    },
                    onDelete = { scope.launch { repository.removeAgent(agent.id) } },
                    onEdit = {
                        editingAgent = agent
                        displayName = agent.displayName
                        cardUrl = agent.cardUrl
                        endpointOverride = agent.endpointUrl
                        bearerToken = ""
                        error = null
                        pairingNotice = null
                        showAddDialog = true
                    },
                )
            }
        }
        if (selectedTab == 3) item(key = "tasks_title") { SmallTitle("远端任务与产物") }
        if (selectedTab == 3 && tasks.isEmpty()) {
            item(key = "tasks_empty") {
                Text(
                    text = "还没有 A2A 任务。可从定时任务或后续会议室参与者发起。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        } else if (selectedTab == 3) {
            items(tasks.take(20), key = { it.localId }) { task ->
                A2ATaskCard(task = task, repository = repository)
            }
        }
    }
}
