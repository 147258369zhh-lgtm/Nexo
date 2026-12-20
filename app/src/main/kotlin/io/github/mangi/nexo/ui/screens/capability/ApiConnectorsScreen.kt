package io.github.mangi.nexo.ui.screens.capability

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Api
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.browser.AuthorizationCoordinator
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.capability.ApiConnectorAction
import io.github.mangi.nexo.agent.capability.ApiConnectorAuthType
import io.github.mangi.nexo.agent.capability.ApiConnectorDefinition
import io.github.mangi.nexo.agent.capability.ApiConnectorService
import io.github.mangi.nexo.agent.capability.ApiHttpMethod
import io.github.mangi.nexo.agent.capability.ApiOAuth2Client
import io.github.mangi.nexo.agent.capability.ApiOAuth2Configuration
import io.github.mangi.nexo.agent.capability.ApiOAuthCallbackResult
import io.github.mangi.nexo.data.repository.CredentialVaultEntry
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.DialogChoicePreference
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
internal fun ApiConnectorsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = remember(context.applicationContext) { ApiConnectorService(context) }
    val vaultRepo = remember(context.applicationContext) { CredentialVaultRepository(context.applicationContext) }
    var connectors by remember { mutableStateOf<List<ApiConnectorDefinition>>(emptyList()) }
    var vaultEntries by remember { mutableStateOf<List<CredentialVaultEntry>>(emptyList()) }
    var credentialAvailability by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var refreshGeneration by remember { mutableIntStateOf(0) }
    var showAdd by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ApiConnectorDefinition?>(null) }
    var deleteTarget by remember { mutableStateOf<ApiConnectorDefinition?>(null) }
    var pendingDangerousAction by remember { mutableStateOf<Pair<ApiConnectorDefinition, String>?>(null) }
    var credentialTarget by remember { mutableStateOf<ApiConnectorDefinition?>(null) }
    var editTarget by remember { mutableStateOf<ApiConnectorDefinition?>(null) }
    var testTarget by remember { mutableStateOf<Pair<ApiConnectorDefinition, ApiConnectorAction>?>(null) }
    var disconnectTarget by remember { mutableStateOf<ApiConnectorDefinition?>(null) }
    var notice by remember { mutableStateOf<ApiNotice?>(null) }

    fun reload() {
        scope.launch {
            loading = true
            loadError = null
            runCatching {
                withContext(Dispatchers.IO) {
                    val loaded = service.connectors()
                    val avail = loaded.associate { it.id to service.credentialAvailable(it) }
                    val vaults = runCatching { vaultRepo.listAll() }.getOrDefault(emptyList())
                    Triple(loaded, avail, vaults)
                }
            }.onSuccess { (loaded, credentials, vaults) ->
                connectors = loaded
                credentialAvailability = credentials
                vaultEntries = vaults
                selected = selected?.let { current -> loaded.firstOrNull { it.id == current.id } }
            }.onFailure {
                loadError = safeApiMessage(it)
            }
            loading = false
        }
    }

    fun toggleConnector(connector: ApiConnectorDefinition, enabled: Boolean) {
        if (enabled && connector.actions.none { it.enabled } && connector.activeActions.isEmpty()) {
            notice = ApiNotice("先启用具体操作", "连接本身可以立即启用，但在操作页至少启用一项后 Agent 才能调用。", false)
        }
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { service.setEnabled(connector.id, enabled) } }
                .onSuccess {
                    connectors = it
                    selected = selected?.let { cur -> it.firstOrNull { item -> item.id == cur.id } }
                }
                .onFailure { notice = ApiNotice("连接更新失败", safeApiMessage(it), true) }
        }
    }

    fun toggleAction(connector: ApiConnectorDefinition, actionName: String, enabled: Boolean) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { service.setActionEnabled(connector.id, actionName, enabled) } }
                .onSuccess {
                    connectors = it
                    selected = it.firstOrNull { item -> item.id == connector.id }
                }
                .onFailure { notice = ApiNotice("操作更新失败", safeApiMessage(it), true) }
        }
    }

    fun authorize(connector: ApiConnectorDefinition) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { service.beginAuthorization(connector.id) } }
                .onSuccess { request ->
                    runCatching { openOAuthPage(context, request.authorizationUrl) }
                        .onFailure { notice = ApiNotice("无法打开授权页面", safeApiMessage(it) + "。可在连接详情中重新授权。", true) }
                }
                .onFailure { notice = ApiNotice("无法发起授权", safeApiMessage(it), true) }
        }
    }

    LaunchedEffect(refreshGeneration) { reload() }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { ApiOAuth2Client(context).consumeLastResult() }?.let { result ->
            notice = ApiNotice(if (result is ApiOAuthCallbackResult.Success) "授权完成" else "授权未完成", result.message, result !is ApiOAuthCallbackResult.Success)
            refreshGeneration += 1
        }
        ApiOAuth2Client.callbackEvents.filterNotNull().collect { result ->
            notice = ApiNotice(if (result is ApiOAuthCallbackResult.Success) "授权完成" else "授权未完成", result.message, result !is ApiOAuthCallbackResult.Success)
            refreshGeneration += 1
        }
    }

    MiuixScaffoldPage(
        title = "REST API 连接",
        onBack = onBack,
        actions = {
            IconButton(enabled = !loading, onClick = { showAdd = true }) {
                Icon(Icons.Rounded.Add, contentDescription = "添加 API 连接")
            }
        },
    ) {
        item(key = "api_header") {
            SmallTitle("连接 ${connectors.size}")
            Card(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PreferenceIcon(Icons.Rounded.Api)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("OpenAPI 外部能力", style = MiuixTheme.textStyles.body2)
                        Text(
                            "支持 OpenAPI JSON/YAML、单接口手动创建及网页会话凭证；所有操作默认关闭，逐项启用后生效。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        if (apiConnectorEmptyStateVisible(connectors.isEmpty(), loading, loadError)) {
            item(key = "api_empty") {
                SmallTitle("开始连接")
                Card(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PreferenceIcon(Icons.Rounded.Link)
                        Text("还没有 REST API 连接", style = MiuixTheme.textStyles.body1)
                        Text(
                            "支持 URL 导入、粘贴 JSON/YAML 规范或手动单接口创建，凭据与网页会话均加密隔离存储。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        TextButton(text = "添加连接", onClick = { showAdd = true })
                    }
                }
            }
        }
        loadError?.let { message ->
            item(key = "api_load_error") {
                Card(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("连接读取失败", style = MiuixTheme.textStyles.body1, color = MiuixTheme.colorScheme.error)
                        Text(message, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        TextButton(text = "重试", enabled = !loading, onClick = { reload() })
                    }
                }
            }
        }
        connectors.forEach { connector ->
            item(key = "api_${connector.id}") {
                SmallTitle(connector.name)
                ApiConnectorCard(
                    connector = connector,
                    credentialAvailable = credentialAvailability[connector.id] == true,
                    onOpen = { selected = connector },
                    onToggle = { toggleConnector(connector, it) },
                )
            }
        }
        if (loading) {
            item(key = "api_loading") {
                Row(Modifier.fillMaxWidth().padding(vertical = 32.dp), horizontalArrangement = Arrangement.Center) {
                    InfiniteProgressIndicator(size = 22.dp)
                }
            }
        }
        item(key = "api_security") {
            SmallTitle("安全边界")
            Card(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                ArrowPreference(
                    title = "默认公网 HTTPS · 不跟随重定向",
                    summary = "自托管内网服务需显式开启私网开关；Cookie 仅由凭证保险箱按同域注入",
                    startAction = { Icon(Icons.Rounded.Security, contentDescription = null) },
                    onClick = null,
                )
            }
        }
    }

    if (showAdd) {
        AddApiConnectorDialog(vaultEntries, onReloadVault = { refreshGeneration += 1 }, onDismiss = { showAdd = false }) { msg ->
            showAdd = false; notice = ApiNotice("API 连接已添加", msg, false); refreshGeneration += 1
        }
    }

    selected?.let { connector ->
        ApiConnectorDetailDialog(
            connector = connector,
            credentialAvailable = credentialAvailability[connector.id] == true,
            onDismiss = { selected = null },
            onActionToggle = { name, enabled ->
                if (enabled && connector.actions.firstOrNull { it.name == name }?.destructive == true) pendingDangerousAction = connector to name
                else toggleAction(connector, name, enabled)
            },
            onTestAction = { testTarget = connector to it },
            onEditConfig = { editTarget = connector },
            onEditCredential = { credentialTarget = connector },
            onAuthorize = { authorize(connector) },
            onDisconnect = { disconnectTarget = connector },
            onDelete = { deleteTarget = connector },
        )
    }

    testTarget?.let { (connector, action) -> TestApiActionDialog(connector, action, service) { testTarget = null } }

    editTarget?.let { connector ->
        EditApiConnectorDialog(connector, vaultEntries, service, onDismiss = { editTarget = null }) { msg ->
            editTarget = null; refreshGeneration += 1; notice = ApiNotice("配置已更新", msg, false)
        }
    }

    credentialTarget?.let { connector ->
        ApiCredentialDialog(connector, onDismiss = { credentialTarget = null }) {
            credentialTarget = null; refreshGeneration += 1; notice = ApiNotice("访问令牌已更新", "新凭据将在下一轮对话中生效。", false)
        }
    }

    disconnectTarget?.let { connector ->
        val summary = when {
            connector.authType == ApiConnectorAuthType.OAUTH2 -> "${connector.name} 的本地 OAuth 令牌和 Client Secret 将被删除；再次使用前需要重新配置并授权。"
            ApiConnectorAuthType.isVaultBacked(connector.authType) -> "将解除 ${connector.name} 与凭证保险箱的绑定；保险箱中原凭证不会被删除。"
            else -> "${connector.name} 的本地访问令牌将被删除；连接和已审核的操作配置会保留。"
        }
        WindowDialog(show = true, title = "清除本地凭据？", summary = summary, onDismissRequest = { disconnectTarget = null }) {
            MiuixDialogActions(confirmText = "清除凭据", destructive = true, onCancel = { disconnectTarget = null }, onConfirm = {
                disconnectTarget = null
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { service.disconnect(connector.id) } }
                        .onSuccess { notice = ApiNotice("凭据已清除", "Agent 将无法再使用此连接，直到重新配置凭据。", false); refreshGeneration += 1 }
                        .onFailure { notice = ApiNotice("清除失败", safeApiMessage(it), true) }
                }
            })
        }
    }

    pendingDangerousAction?.let { (connector, actionName) ->
        WindowDialog(
            show = true, title = "启用可能修改数据的操作？",
            summary = "$actionName 使用 ${connector.actions.firstOrNull { it.name == actionName }?.method.orEmpty()} 请求。启用后，Agent 每次调用仍受全局“REST API 连接”权限组约束。",
            onDismissRequest = { pendingDangerousAction = null },
        ) {
            MiuixDialogActions(confirmText = "启用操作", destructive = true, onCancel = { pendingDangerousAction = null }, onConfirm = {
                pendingDangerousAction = null; toggleAction(connector, actionName, true)
            })
        }
    }

    deleteTarget?.let { connector ->
        WindowDialog(show = true, title = "删除 API 连接？", summary = "${connector.name} 的操作配置和加密访问令牌将被删除，此操作不可撤销。", onDismissRequest = { deleteTarget = null }) {
            MiuixDialogActions(confirmText = "删除连接", destructive = true, onCancel = { deleteTarget = null }, onConfirm = {
                deleteTarget = null
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { service.delete(connector.id) } }
                        .onSuccess { selected = null; notice = ApiNotice("连接已删除", "${connector.name} 已从能力中心移除。", false); refreshGeneration += 1 }
                        .onFailure { notice = ApiNotice("删除失败", safeApiMessage(it), true) }
                }
            })
        }
    }

    notice?.let { current ->
        WindowDialog(show = true, title = current.title, summary = current.message, onDismissRequest = { notice = null }) {
            TextButton(text = "知道了", onClick = { notice = null }, modifier = Modifier.fillMaxWidth())
        }
    }
}

internal fun apiConnectorEmptyStateVisible(connectorsEmpty: Boolean, loading: Boolean, loadError: String?): Boolean =
    connectorsEmpty && !loading && loadError == null

@Composable
private fun ApiConnectorCard(
    connector: ApiConnectorDefinition,
    credentialAvailable: Boolean,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 2.dp).clickable(onClick = onOpen)) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PreferenceIcon(Icons.Rounded.Api)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(connector.name, style = MiuixTheme.textStyles.headline1, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(connector.baseUrl, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text("${connector.activeActions.size}/${connector.actions.size}", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            SwitchPreference(
                title = "启用连接",
                summary = when {
                    !connector.enabled -> "已停用；启用后继续检查凭据与操作"
                    connector.actions.none { it.enabled } -> "待配置操作"
                    !credentialAvailable && connector.authType == ApiConnectorAuthType.OAUTH2 -> "等待 OAuth 授权"
                    !credentialAvailable && ApiConnectorAuthType.isVaultBacked(connector.authType) -> "等待绑定网页凭证"
                    !credentialAvailable -> "缺少访问令牌"
                    else -> "${connector.activeActions.size} 个操作已启用" + if (connector.allowPrivateEndpoints) " · 允许内网" else ""
                },
                checked = connector.enabled,
                onCheckedChange = onToggle,
            )
        }
    }
}

@Composable
private fun ApiConnectorDetailDialog(
    connector: ApiConnectorDefinition,
    credentialAvailable: Boolean,
    onDismiss: () -> Unit,
    onActionToggle: (String, Boolean) -> Unit,
    onTestAction: (ApiConnectorAction) -> Unit,
    onEditConfig: () -> Unit,
    onEditCredential: () -> Unit,
    onAuthorize: () -> Unit,
    onDisconnect: () -> Unit,
    onDelete: () -> Unit,
) {
    WindowDialog(
        show = true,
        title = connector.name,
        summary = connector.description.ifBlank { connector.baseUrl },
        onDismissRequest = onDismiss,
    ) {
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 590.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (credentialAvailable) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = if (credentialAvailable) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        when {
                            connector.authType == ApiConnectorAuthType.NONE -> "无需认证"
                            connector.authType == ApiConnectorAuthType.OAUTH2 && credentialAvailable -> "OAuth 已授权"
                            connector.authType == ApiConnectorAuthType.OAUTH2 -> "等待 OAuth 授权"
                            ApiConnectorAuthType.isVaultBacked(connector.authType) && credentialAvailable -> "已绑定网页凭证"
                            ApiConnectorAuthType.isVaultBacked(connector.authType) -> "网页凭证待绑定"
                            credentialAvailable -> "凭据已配置"
                            else -> "凭据待配置"
                        },
                        style = MiuixTheme.textStyles.body2,
                    )
                    Text(connector.baseUrl, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (connector.authType == ApiConnectorAuthType.OAUTH2) {
                    TextButton(text = "重新授权", onClick = onAuthorize)
                } else if (connector.authType == ApiConnectorAuthType.BEARER || connector.authType == ApiConnectorAuthType.HEADER) {
                    TextButton(text = "更新令牌", onClick = onEditCredential)
                }
            }
            Text("操作权限与测试", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(connector.actions, key = { it.name }) { action ->
                    Column(Modifier.fillMaxWidth()) {
                        SwitchPreference(
                            title = action.name,
                            summary = buildString {
                                append(action.method).append(" ").append(action.path)
                                if (action.description.isNotBlank()) append("\n").append(action.description)
                                if (action.destructive) append("\n可能修改外部数据")
                            },
                            checked = action.enabled,
                            onCheckedChange = { onActionToggle(action.name, it) },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(text = "测试调用", onClick = { onTestAction(action) })
                        }
                    }
                }
            }
            NexoEqualButtonRow(
                actions = buildList {
                    add(NexoDialogActionSpec(text = "完成", onClick = onDismiss, primary = true))
                    add(NexoDialogActionSpec(text = "重新导入/编辑配置", onClick = onEditConfig))
                    if (connector.authType != ApiConnectorAuthType.NONE && credentialAvailable) {
                        add(NexoDialogActionSpec(text = "清除凭据", onClick = onDisconnect))
                    }
                    add(NexoDialogActionSpec(text = "删除连接", onClick = onDelete, destructive = true))
                },
            )
        }
    }
}

@Composable
private fun TestApiActionDialog(
    connector: ApiConnectorDefinition,
    action: ApiConnectorAction,
    service: ApiConnectorService,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var argsJson by remember(action.name) { mutableStateOf("{}") }
    var running by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    WindowDialog(
        show = true,
        title = "测试调用：${action.name}",
        summary = "${action.method} ${connector.baseUrl}${action.path}",
        onDismissRequest = { if (!running) onDismiss() },
    ) {
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(
                value = argsJson,
                onValueChange = { argsJson = it.take(16_384) },
                label = "请求参数 JSON",
                supportingText = "留空或 {} 表示无参数",
                enabled = !running,
                modifier = Modifier.fillMaxWidth(),
            )
            if (running) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    InfiniteProgressIndicator(size = 18.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在发起测试请求…", style = MiuixTheme.textStyles.footnote1)
                }
            }
            output?.let { text ->
                Text(
                    text = text.take(1_800),
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface,
                )
            }
            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(
                        text = if (running) "调用中…" else "执行测试",
                        primary = true,
                        enabled = !running,
                        onClick = {
                            scope.launch {
                                running = true
                                output = null
                                isError = false
                                try {
                                    val res = withContext(Dispatchers.IO) { service.testAction(connector.id, action.name, argsJson) }
                                    val parsed = runCatching { JSONObject(res.content) }.getOrNull()
                                    isError = parsed?.optBoolean("ok") == false
                                    output = parsed?.toString(2) ?: res.content
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Throwable) {
                                    isError = true
                                    output = safeApiMessage(failure)
                                } finally {
                                    running = false
                                }
                            }
                        },
                    ),
                    NexoDialogActionSpec(text = "关闭", enabled = !running, onClick = onDismiss),
                ),
            )
        }
    }
}

@Composable
private fun EditApiConnectorDialog(
    connector: ApiConnectorDefinition,
    vaultEntries: List<CredentialVaultEntry>,
    service: ApiConnectorService,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(connector.id) { mutableStateOf(connector.name) }
    var authType by remember(connector.id) { mutableStateOf(connector.authType) }
    var headerName by remember(connector.id) { mutableStateOf(connector.authHeaderName) }
    var credential by remember(connector.id) { mutableStateOf("") }
    var vaultEntryId by remember(connector.id) { mutableStateOf(connector.vaultEntryId) }
    var allowPrivate by remember(connector.id) { mutableStateOf(connector.allowPrivateEndpoints) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val webLoginLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringExtra(ConnectorWebLoginActivity.RESULT_VAULT_ENTRY_ID)?.takeIf(String::isNotBlank)?.let {
                vaultEntryId = it
                authType = ApiConnectorAuthType.WEB_SESSION
            }
        }
    }

    WindowDialog(
        show = true,
        title = "重新导入 / 编辑配置",
        summary = connector.baseUrl,
        onDismissRequest = { if (!working) onDismiss() },
    ) {
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(value = name, onValueChange = { name = it.take(80) }, label = "显示名称", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
            SwitchPreference(
                title = "允许内网/私网端点",
                summary = "仅自托管局域网服务开启；默认保持公网 HTTPS",
                checked = allowPrivate,
                enabled = !working,
                onCheckedChange = { allowPrivate = it },
            )
            Text("认证方式", style = MiuixTheme.textStyles.footnote1)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                buildList {
                    add(ApiConnectorAuthType.NONE to "无认证")
                    add(ApiConnectorAuthType.BEARER to "Bearer")
                    add(ApiConnectorAuthType.HEADER to "请求头密钥")
                    add(ApiConnectorAuthType.WEB_SESSION to "网页会话")
                    if (connector.oauth != null) add(ApiConnectorAuthType.OAUTH2 to "OAuth 2.0")
                }.forEach { (type, label) ->
                    NexoChoiceChip(text = label, selected = authType == type, enabled = !working, onClick = { authType = type })
                }
            }
            if (authType == ApiConnectorAuthType.HEADER) {
                TextField(value = headerName, onValueChange = { headerName = it.take(64) }, label = "认证请求头", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
            }
            if (authType == ApiConnectorAuthType.BEARER || authType == ApiConnectorAuthType.HEADER) {
                TextField(
                    value = credential, onValueChange = { credential = it.take(16_384) }, label = "新访问令牌（留空保留原值）",
                    singleLine = true, enabled = !working, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                )
            }
            if (ApiConnectorAuthType.isVaultBacked(authType)) {
                VaultBindingSelector(
                    vaultEntries = vaultEntries,
                    selectedId = vaultEntryId,
                    enabled = !working,
                    onSelect = { vaultEntryId = it },
                    onWebLogin = {
                        webLoginLauncher.launch(
                            ConnectorWebLoginActivity.createIntent(
                                context, connector.baseUrl, name,
                                CredentialVaultRepository.normalizeHost(connector.baseUrl),
                                vaultEntryId.orEmpty(),
                            ),
                        )
                    },
                )
            }
            error?.let { Text(it, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error) }
            NexoEqualButtonRow(
                actions = buildList {
                    add(NexoDialogActionSpec(
                        text = "保存配置",
                        primary = true,
                        enabled = !working && name.isNotBlank(),
                        onClick = {
                            scope.launch {
                                working = true; error = null
                                try {
                                    withContext(Dispatchers.IO) {
                                        service.updateConnectorConfig(connector.id, name, authType, headerName, credential, vaultEntryId, allowPrivate)
                                    }
                                    onSaved("已保存「$name」配置")
                                } catch (c: CancellationException) { throw c }
                                catch (e: Throwable) { error = safeApiMessage(e) }
                                finally { working = false }
                            }
                        },
                    ))
                    if (!connector.sourceUrl.isNullOrBlank()) {
                        add(NexoDialogActionSpec(
                            text = "重新导入规范",
                            enabled = !working,
                            onClick = {
                                scope.launch {
                                    working = true; error = null
                                    try {
                                        val res = service.reimportOpenApi(connector.id)
                                        onSaved("已重新同步 ${res.connector.actions.size} 个操作（保留原有启用状态）")
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Throwable) { error = safeApiMessage(e) }
                                    finally { working = false }
                                }
                            },
                        ))
                    }
                    add(NexoDialogActionSpec("取消", onClick = onDismiss, enabled = !working))
                },
            )
        }
    }
}

@Composable
private fun AddApiConnectorDialog(
    vaultEntries: List<CredentialVaultEntry>,
    onReloadVault: () -> Unit,
    onDismiss: () -> Unit,
    onImported: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = remember(context.applicationContext) { ApiConnectorService(context) }
    var importMode by rememberSaveable { mutableIntStateOf(0) } // 0=URL, 1=Paste JSON/YAML, 2=Manual
    var name by remember { mutableStateOf("") }
    var specUrl by remember { mutableStateOf("") }
    var specContent by remember { mutableStateOf("") }
    var manualBaseUrl by remember { mutableStateOf("") }
    var manualMethod by remember { mutableStateOf(ApiHttpMethod.GET) }
    var manualPath by remember { mutableStateOf("/") }
    var manualQuery by remember { mutableStateOf("") }
    var manualBody by remember { mutableStateOf("") }
    var authType by remember { mutableStateOf(ApiConnectorAuthType.NONE) }
    var headerName by remember { mutableStateOf("X-API-Key") }
    var credential by remember { mutableStateOf("") }
    var vaultEntryId by remember { mutableStateOf<String?>(null) }
    var allowPrivate by remember { mutableStateOf(false) }
    var authorizationEndpoint by remember { mutableStateOf("") }
    var tokenEndpoint by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var scopes by remember { mutableStateOf("") }
    var usesClientSecret by remember { mutableStateOf(false) }
    var clientSecret by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    val scroll0 = rememberScrollState()
    val scroll1 = rememberScrollState()

    val webLoginLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringExtra(ConnectorWebLoginActivity.RESULT_VAULT_ENTRY_ID)?.takeIf(String::isNotBlank)?.let {
                vaultEntryId = it
                authType = ApiConnectorAuthType.WEB_SESSION
                onReloadVault()
            }
        }
    }

    WindowDialog(
        show = true,
        title = "添加 REST API 连接",
        summary = "支持 OpenAPI URL、本地 JSON/YAML 粘贴或手动单接口创建；所有操作默认关闭。",
        onDismissRequest = { if (!working) onDismiss() },
    ) {
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            NexoSettingsTabs(
                tabs = listOf(stringResource(R.string.settings_tab_connections), stringResource(R.string.settings_tab_authorization)),
                selectedTab = selectedTab,
                onTabSelected = { selectedTab = it },
            )
            Column(
                modifier = Modifier.weight(1f, fill = false).verticalScroll(if (selectedTab == 0) scroll0 else scroll1),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (selectedTab == 0) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0 to "URL 导入", 1 to "粘贴 JSON·YAML", 2 to "手动单接口").forEach { (mode, label) ->
                            NexoChoiceChip(text = label, selected = importMode == mode, enabled = !working, onClick = { importMode = mode })
                        }
                    }
                    TextField(value = name, onValueChange = { name = it.take(80) }, label = "显示名称", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                    when (importMode) {
                        0 -> TextField(
                            value = specUrl, onValueChange = { specUrl = it.take(2_048) }, label = "文档地址",
                            supportingText = "OpenAPI 3.x JSON/YAML 地址", singleLine = true, enabled = !working,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth(),
                        )
                        1 -> TextField(
                            value = specContent, onValueChange = { specContent = it.take(262_144) }, label = "OpenAPI JSON / YAML",
                            supportingText = "需包含 openapi: 3.x、servers 与 paths", enabled = !working, modifier = Modifier.fillMaxWidth(),
                        )
                        else -> {
                            TextField(
                                value = manualBaseUrl, onValueChange = { manualBaseUrl = it.take(2_048) }, label = "基础地址",
                                supportingText = "例如 https://api.example.com", singleLine = true, enabled = !working,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(ApiHttpMethod.GET, ApiHttpMethod.POST, ApiHttpMethod.PUT, ApiHttpMethod.PATCH, ApiHttpMethod.DELETE).forEach { m ->
                                    NexoChoiceChip(text = m, selected = manualMethod == m, enabled = !working, onClick = { manualMethod = m })
                                }
                            }
                            TextField(value = manualPath, onValueChange = { manualPath = it.take(512) }, label = "接口路径", supportingText = "例如 /v1/items/{id}", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                            TextField(value = manualQuery, onValueChange = { manualQuery = it.take(512) }, label = "Query 参数", supportingText = "可选，逗号分隔", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                            if (manualMethod != ApiHttpMethod.GET) {
                                TextField(value = manualBody, onValueChange = { manualBody = it.take(512) }, label = "Body 字段", supportingText = "可选，逗号分隔", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                    SwitchPreference(
                        title = "允许内网/私网端点",
                        summary = "仅自托管局域网服务开启；默认保持公网 HTTPS 安全策略",
                        checked = allowPrivate,
                        enabled = !working,
                        onCheckedChange = { allowPrivate = it },
                    )
                } else {
                    Text("认证方式", style = MiuixTheme.textStyles.footnote1)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            ApiConnectorAuthType.NONE to "无认证",
                            ApiConnectorAuthType.BEARER to "Bearer",
                            ApiConnectorAuthType.HEADER to "请求头密钥",
                            ApiConnectorAuthType.WEB_SESSION to "网页会话",
                            ApiConnectorAuthType.OAUTH2 to "OAuth 2.0",
                        ).forEach { (type, label) ->
                            NexoChoiceChip(text = label, selected = authType == type, enabled = !working, onClick = { authType = type })
                        }
                    }
                    if (authType == ApiConnectorAuthType.HEADER) {
                        TextField(value = headerName, onValueChange = { headerName = it.take(64) }, label = "认证请求头", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                    }
                    if (ApiConnectorAuthType.isVaultBacked(authType)) {
                        val candidateUrl = manualBaseUrl.ifBlank { specUrl }.trim()
                        VaultBindingSelector(
                            vaultEntries = vaultEntries,
                            selectedId = vaultEntryId,
                            enabled = !working,
                            webLoginEnabled = !working && candidateUrl.isNotBlank(),
                            onSelect = { vaultEntryId = it },
                            onWebLogin = {
                                webLoginLauncher.launch(
                                    ConnectorWebLoginActivity.createIntent(
                                        context, candidateUrl, name,
                                        CredentialVaultRepository.normalizeHost(candidateUrl),
                                        vaultEntryId.orEmpty(),
                                    ),
                                )
                            },
                        )
                    }
                    if (authType == ApiConnectorAuthType.OAUTH2) {
                        TextField(value = authorizationEndpoint, onValueChange = { authorizationEndpoint = it.take(2_048) }, label = "授权端点", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                        TextField(value = tokenEndpoint, onValueChange = { tokenEndpoint = it.take(2_048) }, label = "令牌端点", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                        TextField(value = clientId, onValueChange = { clientId = it.take(512) }, label = "Client ID", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                        TextField(value = scopes, onValueChange = { scopes = it.take(2_048) }, label = "Scopes（空格分隔）", singleLine = true, enabled = !working, modifier = Modifier.fillMaxWidth())
                        SwitchPreference(title = "使用 Client Secret", checked = usesClientSecret, onCheckedChange = { usesClientSecret = it })
                        if (usesClientSecret) {
                            TextField(value = clientSecret, onValueChange = { clientSecret = it.take(16_384) }, label = "Client Secret", singleLine = true, enabled = !working, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                        }
                    }
                    if (authType == ApiConnectorAuthType.BEARER || authType == ApiConnectorAuthType.HEADER) {
                        TextField(value = credential, onValueChange = { credential = it.take(16_384) }, label = "访问令牌", singleLine = true, enabled = !working, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            error?.let { Text(it, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error) }
            if (working) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    InfiniteProgressIndicator(size = 18.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在处理 API 连接…", style = MiuixTheme.textStyles.footnote1)
                }
            }
            val sourceReady = when (importMode) {
                0 -> specUrl.isNotBlank()
                1 -> specContent.isNotBlank()
                else -> manualBaseUrl.isNotBlank() && manualPath.isNotBlank()
            }
            val authReady = when {
                authType == ApiConnectorAuthType.NONE -> true
                ApiConnectorAuthType.isVaultBacked(authType) -> !vaultEntryId.isNullOrBlank()
                authType == ApiConnectorAuthType.OAUTH2 -> authorizationEndpoint.isNotBlank() && tokenEndpoint.isNotBlank() && clientId.isNotBlank() && (!usesClientSecret || clientSecret.isNotBlank())
                else -> credential.isNotBlank()
            }
            MiuixDialogActions(
                modifier = Modifier.padding(top = 4.dp),
                confirmText = if (working) "导入中" else "导入连接",
                confirmEnabled = !working && sourceReady && authReady,
                cancelEnabled = !working,
                onCancel = onDismiss,
                onConfirm = {
                    scope.launch {
                        working = true; error = null
                        try {
                            val oauthCfg = if (authType == ApiConnectorAuthType.OAUTH2) {
                                ApiOAuth2Configuration(
                                    authorizationEndpoint, tokenEndpoint, clientId,
                                    scopes.split(Regex("\\s+")).map(String::trim).filter(String::isNotBlank),
                                    usesClientSecret,
                                )
                            } else null
                            val (connector, skipped) = when (importMode) {
                                0 -> service.importOpenApi(name, specUrl, authType, headerName, credential, oauthCfg, clientSecret, vaultEntryId, allowPrivate)
                                    .let { it.connector to it.skippedOperations }
                                1 -> service.importOpenApiContent(name, specContent, authType, headerName, credential, oauthCfg, clientSecret, vaultEntryId, allowPrivate)
                                    .let { it.connector to it.skippedOperations }
                                else -> service.createManualConnector(
                                    name, manualBaseUrl, manualMethod, manualPath,
                                    queryParameters = manualQuery.split(',').map(String::trim).filter(String::isNotBlank),
                                    bodyParameters = manualBody.split(',').map(String::trim).filter(String::isNotBlank),
                                    authType = authType, authHeaderName = headerName, credential = credential,
                                    oauth = oauthCfg, oauthClientSecret = clientSecret,
                                    vaultEntryId = vaultEntryId, allowPrivate = allowPrivate,
                                ) to 0
                            }
                            val msg = buildString {
                                append(connector.actions.size).append(" 个操作已导入，默认全部关闭")
                                if (skipped > 0) append("；跳过 ").append(skipped).append(" 个不兼容操作")
                                if (connector.authType == ApiConnectorAuthType.OAUTH2) {
                                    val opened = runCatching {
                                        val req = withContext(Dispatchers.IO) { service.beginAuthorization(connector.id) }
                                        openOAuthPage(context, req.authorizationUrl)
                                    }.isSuccess
                                    append(if (opened) "；已打开授权页面" else "；未能打开授权页面，请在详情中重新授权")
                                }
                            }
                            onImported(msg)
                        } catch (c: CancellationException) { throw c }
                        catch (f: Throwable) { error = safeApiMessage(f) }
                        finally { working = false }
                    }
                },
            )
        }
    }
}

@Composable
private fun VaultBindingSelector(
    vaultEntries: List<CredentialVaultEntry>,
    selectedId: String?,
    enabled: Boolean,
    webLoginEnabled: Boolean = enabled,
    onSelect: (String?) -> Unit,
    onWebLogin: () -> Unit,
) {
    val options = listOf("未选择凭证") + vaultEntries.map { "${it.label} (${it.host})" }
    val selectedIdx = if (selectedId == null) 0 else {
        val idx = vaultEntries.indexOfFirst { it.id == selectedId }
        if (idx >= 0) idx + 1 else 0
    }
    DialogChoicePreference(
        title = "绑定凭证",
        value = options[selectedIdx],
        options = options,
        selectedIndex = selectedIdx,
        enabled = enabled,
        onSelectedIndexChange = { idx -> onSelect(if (idx == 0) null else vaultEntries[idx - 1].id) },
    )
    TextButton(text = "网页登录获取凭证", enabled = webLoginEnabled, modifier = Modifier.fillMaxWidth(), onClick = onWebLogin)
}

@Composable
private fun ApiCredentialDialog(
    connector: ApiConnectorDefinition,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = remember(context.applicationContext) { ApiConnectorService(context) }
    var credential by remember(connector.id) { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    WindowDialog(show = true, title = "更新访问令牌", summary = "令牌使用 Android Keystore 加密，只会在实际 API 调用时读取。", onDismissRequest = { if (!working) onDismiss() }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(
                value = credential, onValueChange = { credential = it.take(16_384) }, label = "新的访问令牌",
                singleLine = true, enabled = !working, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error) }
            MiuixDialogActions(
                confirmText = if (working) "保存中" else "保存", confirmEnabled = !working && credential.isNotBlank(),
                cancelEnabled = !working, onCancel = onDismiss,
                onConfirm = {
                    scope.launch {
                        working = true; error = null
                        try {
                            withContext(Dispatchers.IO) { service.updateCredential(connector, credential) }
                            credential = ""; onSaved()
                        } catch (c: CancellationException) { throw c }
                        catch (f: Throwable) { error = safeApiMessage(f) }
                        finally { working = false }
                    }
                },
            )
        }
    }
}

private data class ApiNotice(val title: String, val message: String, val isError: Boolean)

private fun openOAuthPage(context: Context, authorizationUrl: String) {
    try { AuthorizationCoordinator.openOAuth(context, authorizationUrl) }
    catch (failure: ActivityNotFoundException) { throw IllegalStateException("设备上没有可打开 HTTPS 授权页面的浏览器", failure) }
}

private fun safeApiMessage(failure: Throwable): String =
    failure.message?.lineSequence()?.firstOrNull()?.trim()?.take(300).orEmpty().ifBlank { "未知错误，请稍后重试" }
