package io.github.mangi.nexo.ui.screens.network

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleConnectionState
import io.github.mangi.nexo.agent.network.TailscaleForwardStatus
import io.github.mangi.nexo.agent.network.TailscalePeer
import io.github.mangi.nexo.agent.network.TailscaleRuntimeSnapshot
import io.github.mangi.nexo.agent.network.TailscaleSettings
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun TailscaleSettingsScreen(
    onBack: () -> Unit,
    title: String = "Tailscale 组网",
    compactTitle: Boolean = false,
    listState: LazyListState = rememberLazyListState(),
) {
    EntryBackHandler(onBack = onBack)
    val context = LocalContext.current
    val manager = remember(context) { NexoGlobalTailscaleManager.get(context.applicationContext) }
    val snapshot by manager.snapshot.collectAsState()
    val settings by manager.settings.collectAsState()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    var busy by remember { mutableStateOf(false) }
    var pendingBrowserLogin by remember { mutableStateOf(false) }
    var showConfigDialog by remember { mutableStateOf(false) }
    var hostnameDraft by remember { mutableStateOf(settings.hostname) }
    var controlUrlDraft by remember { mutableStateOf(settings.controlUrl) }
    var authKeyDraft by remember { mutableStateOf("") }
    var configError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(manager) { withContext(Dispatchers.IO) { manager.refreshStatus() } }
    LaunchedEffect(pendingBrowserLogin, snapshot.loginUrl, snapshot.state) {
        if (!pendingBrowserLogin) return@LaunchedEffect
        if (snapshot.loginUrl.isNotBlank()) {
            pendingBrowserLogin = false
            openTailscaleLoginUrl(context, snapshot.loginUrl)
        } else if (snapshot.state == TailscaleConnectionState.CONNECTED) {
            pendingBrowserLogin = false
        } else if (snapshot.state == TailscaleConnectionState.ERROR) {
            pendingBrowserLogin = false
            Toast.makeText(
                context,
                snapshot.lastError?.takeIf(String::isNotBlank) ?: "Tailscale 启动失败，请重试",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
    LaunchedEffect(pendingBrowserLogin) {
        if (!pendingBrowserLogin) return@LaunchedEffect
        delay(15_000L)
        if (pendingBrowserLogin && snapshot.loginUrl.isBlank()) {
            pendingBrowserLogin = false
            val reason = snapshot.lastError?.takeIf(String::isNotBlank)
                ?: "获取浏览器授权链接超时，请检查网络后重试"
            Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
        }
    }

    fun copyValue(label: String, text: String) {
        if (text.isBlank()) return
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text)))
            Toast.makeText(context, "已复制 $label", Toast.LENGTH_SHORT).show()
        }
    }

    fun runAction(block: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.IO) { block() } } finally { busy = false }
        }
    }

    NexoSettingsTheme {
        MiuixScaffoldPage(
            title = title,
            onBack = onBack,
            compactTitle = compactTitle,
            listState = listState,
            actions = {
                NexoIconButton(onClick = { runAction { manager.refreshStatus() } }, enabled = !busy) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新状态")
                }
            },
        ) {
            item(key = "hero-status") {
                TailscaleHeroStatusCard(
                    snapshot = snapshot, settings = settings, busy = busy,
                    onCopy = ::copyValue, onOpenLogin = { openTailscaleLoginUrl(context, it) },
                )
            }

            item(key = "connection-title") { NexoSettingsSectionTitle("连接与认证") }
            item(key = "connection-group") {
                NexoSettingsGroup {
                    NexoSettingsSwitchPreference(
                        checked = settings.enabled,
                        onCheckedChange = { checked -> runAction { manager.setEnabled(checked) } },
                        title = "启用 Tailscale 组网",
                        startAction = { NexoIconTile(Icons.Rounded.Hub, tone = NexoIconTone.MODEL) },
                        enabled = !busy,
                    )
                    if (snapshot.state != TailscaleConnectionState.CONNECTED &&
                        snapshot.state != TailscaleConnectionState.SYSTEM_FALLBACK
                    ) {
                        NexoSettingsArrowPreference(
                            title = if (pendingBrowserLogin && snapshot.loginUrl.isBlank()) "正在获取浏览器授权链接…" else "浏览器一键登录 Tailscale",
                            startAction = { NexoIconTile(Icons.Rounded.OpenInBrowser, tone = NexoIconTone.SYSTEM) },
                            enabled = !busy,
                            onClick = {
                                if (snapshot.loginUrl.isNotBlank()) {
                                    openTailscaleLoginUrl(context, snapshot.loginUrl)
                                } else {
                                    pendingBrowserLogin = true
                                    runAction { manager.ensureBrowserLogin() }
                                }
                            },
                        )
                    }
                    NexoSettingsArrowPreference(
                        title = "设备名、AuthKey 与控制服务器",
                        startAction = { NexoIconTile(Icons.Rounded.Key, tone = NexoIconTone.AUTOMATION) },
                        onClick = {
                            hostnameDraft = settings.hostname
                            controlUrlDraft = settings.controlUrl
                            authKeyDraft = ""
                            configError = null
                            showConfigDialog = true
                        },
                    )
                    if (snapshot.state == TailscaleConnectionState.CONNECTED) {
                        NexoSettingsArrowPreference(
                            title = "退出当前 Tailscale 账号",
                            startAction = { NexoIconTile(Icons.AutoMirrored.Rounded.Logout, tone = NexoIconTone.RISK) },
                            onClick = { runAction { manager.logout() } },
                            enabled = !busy,
                        )
                    }
                }
            }

            item(key = "scope-title") { NexoSettingsSectionTitle("全软件生效范围") }
            item(key = "scope-group") {
                NexoSettingsGroup {
                    NexoSettingsSwitchPreference(
                        checked = settings.routeModels,
                        onCheckedChange = { v -> manager.updateSettings { it.copy(routeModels = v) } },
                        title = "模型与本地服务",
                        startAction = { NexoIconTile(Icons.Rounded.SmartToy, tone = NexoIconTone.MODEL) },
                    )
                    NexoSettingsSwitchPreference(
                        checked = settings.routeBrowser,
                        onCheckedChange = { v -> manager.updateSettings { it.copy(routeBrowser = v) } },
                        title = "内置浏览器",
                        startAction = { NexoIconTile(Icons.Rounded.Language, tone = NexoIconTone.TOOL) },
                    )
                    NexoSettingsSwitchPreference(
                        checked = settings.routeConnectors,
                        onCheckedChange = { v -> manager.updateSettings { it.copy(routeConnectors = v) } },
                        title = "MCP 与连接器",
                        startAction = { NexoIconTile(Icons.Rounded.Link, tone = NexoIconTone.AUTOMATION) },
                    )
                    NexoSettingsSwitchPreference(
                        checked = settings.routeRemoteDev,
                        onCheckedChange = { v -> manager.updateSettings { it.copy(routeRemoteDev = v) } },
                        title = "A2A 与远程开发",
                        startAction = { NexoIconTile(Icons.Rounded.Terminal, tone = NexoIconTone.SYSTEM) },
                    )
                    NexoSettingsSwitchPreference(
                        checked = settings.routeAllTraffic,
                        onCheckedChange = { v -> manager.updateSettings { it.copy(routeAllTraffic = v) } },
                        title = "全局流量经 Tailscale 转发",
                        startAction = { NexoIconTile(Icons.Rounded.Public, tone = NexoIconTone.DATA) },
                    )
                }
            }

            item(key = "forwards-title") { NexoSettingsSectionTitle("入站端口转发") }
            item(key = "forwards-card") { TailscaleForwardsCard(snapshot = snapshot) }

            item(key = "peers-title") {
                NexoSettingsSectionTitle("同网设备（${snapshot.peers.count { it.online }} 在线 / ${snapshot.peers.size}）")
            }
            item(key = "peers-card") {
                TailscalePeersCard(peers = snapshot.peers, onCopyIp = { copyValue("设备 IP", it) })
            }
        }
    }

    TailscaleAdvancedConfigDialog(
        show = showConfigDialog,
        hostname = hostnameDraft, onHostnameChange = { hostnameDraft = it; configError = null },
        controlUrl = controlUrlDraft, onControlUrlChange = { controlUrlDraft = it; configError = null },
        authKey = authKeyDraft, onAuthKeyChange = { authKeyDraft = it; configError = null },
        hasSavedAuthKey = settings.hasAuthKey,
        errorMessage = configError,
        onClearAuthKey = {
            manager.clearAuthKey()
            Toast.makeText(context, "已清除加密保存的 AuthKey", Toast.LENGTH_SHORT).show()
        },
        onDismiss = { showConfigDialog = false },
        onSave = {
            val trimmedUrl = controlUrlDraft.trim()
            if (trimmedUrl.isNotEmpty() && !trimmedUrl.startsWith("https://", true) && !trimmedUrl.startsWith("http://", true)) {
                configError = "控制服务器地址必须以 https:// 或 http:// 开头"
                return@TailscaleAdvancedConfigDialog
            }
            val trimmedKey = authKeyDraft.trim()
            if (trimmedKey.isNotEmpty() && trimmedKey.any(Char::isWhitespace)) {
                configError = "AuthKey 不能包含空白字符"
                return@TailscaleAdvancedConfigDialog
            }
            runCatching {
                if (trimmedKey.isNotEmpty()) manager.saveAuthKey(trimmedKey)
                manager.updateSettings { it.copy(hostname = hostnameDraft, controlUrl = trimmedUrl) }
            }.onSuccess {
                showConfigDialog = false
                Toast.makeText(context, "Tailscale 配置已保存", Toast.LENGTH_SHORT).show()
            }.onFailure { err -> configError = err.message ?: "保存配置失败" }
        },
    )
}

@Composable
private fun TailscaleHeroStatusCard(
    snapshot: TailscaleRuntimeSnapshot,
    settings: TailscaleSettings,
    busy: Boolean,
    onCopy: (String, String) -> Unit,
    onOpenLogin: (String) -> Unit,
) {
    val (pillText, pillTone) = statusLabelAndTone(snapshot.state)
    NexoSettingsCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                NexoIconTile(
                    icon = Icons.Rounded.Router,
                    tone = when (pillTone) {
                        NexoStatusTone.Positive -> NexoIconTone.SYSTEM
                        NexoStatusTone.Warning -> NexoIconTone.AUTOMATION
                        NexoStatusTone.Danger -> NexoIconTone.RISK
                        NexoStatusTone.Neutral -> NexoIconTone.MODEL
                    },
                    size = 42.dp,
                    glyphSize = 22.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = settings.hostname,
                        style = MiuixTheme.textStyles.headline1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val lastError = snapshot.lastError
                    if (snapshot.state != TailscaleConnectionState.CONNECTED && !lastError.isNullOrBlank()) {
                        Text(
                            text = lastError,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else if (snapshot.state == TailscaleConnectionState.CONNECTED && snapshot.socksPort > 0) {
                        Text(
                            text = "SOCKS5:${snapshot.socksPort} · HTTP:${snapshot.httpPort}",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                NexoStatusPill(text = pillText, tone = pillTone)
            }

            if (!snapshot.tailnetIp.isNullOrBlank() || !snapshot.magicDnsName.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    snapshot.tailnetIp?.let { CopyableInfoRow("Tailnet IP", it) { onCopy("Tailnet IP", it) } }
                    snapshot.magicDnsName?.let { CopyableInfoRow("MagicDNS", it) { onCopy("MagicDNS", it) } }
                }
            }

            if (snapshot.state == TailscaleConnectionState.NEEDS_LOGIN && snapshot.loginUrl.isNotBlank()) {
                NexoCompactAction(
                    text = "浏览器一键登录",
                    icon = Icons.Rounded.OpenInBrowser,
                    selected = true,
                    enabled = !busy,
                    onClick = { onOpenLogin(snapshot.loginUrl) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun CopyableInfoRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        Text(
            text = value,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(Icons.Rounded.ContentCopy, contentDescription = "复制", tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
    }
}

@Composable
private fun TailscaleForwardsCard(snapshot: TailscaleRuntimeSnapshot) {
    val merged: List<TailscaleForwardStatus> = remember(snapshot.forwards, snapshot.updatedAtMs) {
        val byName = snapshot.forwards.associateBy { it.name }.toMutableMap()
        NexoNetworkProxyProvider.registeredInboundForwards().forEach { spec ->
            byName.putIfAbsent(spec.name, TailscaleForwardStatus(spec.name, spec.listenPort, spec.localPort, active = false))
        }
        byName.values.sortedBy { it.name }
    }
    NexoSettingsGroup {
        if (merged.isEmpty()) {
            Text(
                text = "暂无已注册的入站端口转发（启用 A2A 或远程开发后将自动注册）",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            merged.forEach { fwd ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NexoIconTile(Icons.Rounded.Tune, tone = NexoIconTone.TOOL)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(fwd.name, style = MiuixTheme.textStyles.main, fontWeight = FontWeight.Medium)
                        Text(
                            text = "Tailnet :${fwd.listenPort} → 127.0.0.1:${fwd.localPort}",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    NexoStatusPill(
                        text = if (fwd.active) "转发中" else "待就绪",
                        tone = if (fwd.active) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                    )
                }
            }
        }
    }
}

@Composable
private fun TailscalePeersCard(peers: List<TailscalePeer>, onCopyIp: (String) -> Unit) {
    NexoSettingsGroup {
        if (peers.isEmpty()) {
            Text(
                text = "组网完成后将在此显示同一 Tailnet 中的在线设备",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            peers.forEach { peer ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = peer.ip.isNotBlank()) { onCopyIp(peer.ip) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NexoIconTile(Icons.Rounded.Devices, tone = if (peer.online) NexoIconTone.SYSTEM else NexoIconTone.MODEL)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = peer.name.ifBlank { peer.ip },
                            style = MiuixTheme.textStyles.main,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (peer.ip.isNotBlank()) {
                            Text(peer.ip, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        }
                    }
                    NexoStatusPill(
                        text = if (peer.online) "在线" else "离线",
                        tone = if (peer.online) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                    )
                }
            }
        }
    }
}

@Composable
private fun TailscaleAdvancedConfigDialog(
    show: Boolean,
    hostname: String,
    onHostnameChange: (String) -> Unit,
    controlUrl: String,
    onControlUrlChange: (String) -> Unit,
    authKey: String,
    onAuthKeyChange: (String) -> Unit,
    hasSavedAuthKey: Boolean,
    errorMessage: String?,
    onClearAuthKey: () -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    NexoWindowDialog(
        show = show,
        title = "高级连接配置",
        summary = "支持 Headscale 自定义控制服务器与 Keystore 加密 AuthKey",
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NexoTextField(
                value = hostname, onValueChange = onHostnameChange,
                label = "节点设备名", supportingText = "仅限小写字母、数字和连字符，例如 nexo-android",
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            NexoTextField(
                value = controlUrl, onValueChange = onControlUrlChange,
                label = "自定义控制服务器（可选）", supportingText = "留空使用官方 Tailscale；自建 Headscale 填写 https://headscale.example.com",
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            NexoTextField(
                value = authKey, onValueChange = onAuthKeyChange,
                label = if (hasSavedAuthKey) "更新 AuthKey（留空保持现有）" else "AuthKey（可选，免浏览器登录）",
                supportingText = "使用 Android Keystore AES-GCM 加密存储，仅通过环境变量传入守护进程",
                singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
            )
            if (!errorMessage.isNullOrBlank()) {
                Text(errorMessage, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error)
            }
            if (hasSavedAuthKey) {
                NexoCompactAction(
                    text = "清除已保存的 AuthKey", icon = Icons.Rounded.Dns,
                    onClick = onClearAuthKey, modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(2.dp))
            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(text = "取消", onClick = onDismiss),
                    NexoDialogActionSpec(text = "保存", onClick = onSave, primary = true),
                ),
            )
        }
    }
}

private fun statusLabelAndTone(state: TailscaleConnectionState): Pair<String, NexoStatusTone> = when (state) {
    TailscaleConnectionState.CONNECTED -> "已组网" to NexoStatusTone.Positive
    TailscaleConnectionState.SYSTEM_FALLBACK -> "系统接管" to NexoStatusTone.Positive
    TailscaleConnectionState.NEEDS_LOGIN -> "待登录" to NexoStatusTone.Warning
    TailscaleConnectionState.STARTING -> "连接中" to NexoStatusTone.Warning
    TailscaleConnectionState.ERROR -> "异常" to NexoStatusTone.Danger
    TailscaleConnectionState.STOPPED -> "未启动" to NexoStatusTone.Neutral
}

private fun openTailscaleLoginUrl(context: Context, rawUrl: String) {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("https://", true) && !trimmed.startsWith("http://", true)) {
        Toast.makeText(context, "登录链接格式无效", Toast.LENGTH_SHORT).show()
        return
    }
    val view = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).addCategory(Intent.CATEGORY_BROWSABLE)
    if (generateSequence(context) { (it as? ContextWrapper)?.baseContext }.none { it is Activity }) {
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val browser = runCatching {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
        probe.resolveActivity(pm)?.packageName?.takeIf { pkg ->
            pm.resolveService(
                Intent("android.support.customtabs.action.CustomTabsService").setPackage(pkg),
                PackageManager.ResolveInfoFlags.of(0L),
            ) != null
        }
    }.getOrNull()
    if (browser != null) {
        val customTab = Intent(view).setPackage(browser).putExtras(
            Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) },
        )
        if (runCatching { context.startActivity(customTab) }.isSuccess) return
    }
    runCatching { context.startActivity(view) }.onFailure {
        Toast.makeText(context, "未找到可用的浏览器应用", Toast.LENGTH_SHORT).show()
    }
}
