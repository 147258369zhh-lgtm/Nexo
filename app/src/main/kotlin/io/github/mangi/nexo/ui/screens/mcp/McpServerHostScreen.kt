package io.github.mangi.nexo.ui.screens.mcp

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.security.KeyChain
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.mcp.server.LocalMcpTool
import io.github.mangi.nexo.agent.mcp.server.McpServerAccess
import io.github.mangi.nexo.agent.mcp.server.McpServerHost
import io.github.mangi.nexo.agent.mcp.server.McpServerSettings
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val cardMargin = Modifier.padding(horizontal = 16.dp).padding(bottom = NexoUiMetrics.groupGap)

@Composable
internal fun McpHostEntry(onOpen: () -> Unit) {
    val state by McpServerHost.state.collectAsStateWithLifecycle()
    NexoSettingsCard(cardMargin) {
        DetailListRow("本地 MCP", state.address ?: "让受信任的助手使用本机工具", Icons.Rounded.Dns,
            tone = NexoIconTone.TOOL, value = when {
                state.starting -> "启动中"
                state.address != null -> "运行中"
                else -> "已关闭"
            }, onClick = onOpen)
    }
}

@Composable
internal fun McpServerHostScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val host = McpServerHost
    val settings by host.settings.collectAsStateWithLifecycle()
    val state by host.state.collectAsStateWithLifecycle()
    val pending by host.confirmation.collectAsStateWithLifecycle()
    var history by rememberSaveable { mutableStateOf(false) }
    var rotate by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    val running = state.address != null || state.starting
    val lan = settings.tlsAlias != null
    fun notice(text: String) = Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
    fun copy(value: String, sensitive: Boolean) {
        val data = ClipData.newPlainText("Nexo MCP", value)
        if (sensitive) data.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(data)
    }
    fun action(failure: String, block: suspend () -> Unit) {
        scope.launch {
            try { block() } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notice(failure) }
        }
    }
    fun configure(change: (McpServerSettings) -> McpServerSettings) {
        action("设置未保存，请重试") { withContext(Dispatchers.IO) { host.configure(app, change) } }
    }
    LaunchedEffect(app) {
        withContext(Dispatchers.IO) { host.load(app) }
        ready = true
    }
    val back = { if (history) history = false else onBack() }
    EntryBackHandler(enabled = true, onBack = back)
    if (history) McpServerCallsScreen(back)
    else MiuixScaffoldPage(title = "本地 MCP", onBack = back) {
        item {
            NexoSettingsCard(cardMargin) {
                NexoSettingsSwitchPreference(checked = running, title = "本地 MCP 服务",
                    summary = state.error ?: when {
                        state.starting -> "正在连接"
                        state.address != null -> if (lan) "已在 Wi-Fi 上启用 HTTPS" else "仅限本机访问"
                        else -> "启动后可从通知栏停止服务"
                    }, enabled = ready && !state.starting, onCheckedChange = { host.setEnabled(app, it) })
                val address = state.address ?: if (!lan) "http://127.0.0.1:${McpServerHost.PORT}/mcp" else null
                if (address != null) DetailListRow("服务地址", address, Icons.Rounded.ContentCopy,
                    value = "复制", showChevron = false, onClick = { copy(address, false) })
                DetailListRow("访问令牌", "用于客户端的 Bearer 鉴权", Icons.Rounded.Key, value = "复制",
                    enabled = ready, showChevron = false, onClick = {
                        action("无法读取令牌，请尝试重置") { copy(withContext(Dispatchers.IO) { host.token(app) }, true) }
                    })
                DetailListRow("重置令牌", icon = Icons.Rounded.Refresh, enabled = ready, onClick = { rotate = true })
                NexoSettingsSwitchPreference(checked = lan, title = "允许局域网访问",
                    summary = if (running) "先停止服务再切换" else "需选择与当前 Wi-Fi 地址匹配的 HTTPS 服务器证书",
                    enabled = ready && !running && activity != null,
                    onCheckedChange = { checked ->
                        if (!checked) configure { it.copy(tlsAlias = null) }
                        else if (activity != null) action("无法打开系统证书选择器") {
                            KeyChain.choosePrivateKeyAlias(activity, { alias ->
                                if (alias != null) action("需连接 Wi-Fi 并选择地址匹配的有效证书") {
                                    withContext(Dispatchers.IO) {
                                        McpServerAccess.tls(app, alias, McpServerAccess.wifiAddress(app))
                                        host.configure(app) { it.copy(tlsAlias = alias) }
                                    }
                                }
                            }, arrayOf("RSA", "EC"), null, null, -1, null)
                        }
                    })
            }
        }
        item {
            NexoSettingsSmallTitle("允许使用的工具", modifier = Modifier.padding(start = 4.dp))
            NexoSettingsCard(cardMargin) {
                DetailListRow("基础工具", "时间与时区、日期间隔、文本统计", Icons.Rounded.Schedule, value = "只读")
                NexoSettingsSwitchPreference(settings.device, { enabled -> configure { it.copy(device = enabled) } },
                    "设备状态", summary = "仅系统版本、电量和充电状态", enabled = ready)
                NexoSettingsSwitchPreference(settings.notes, { enabled -> configure { it.copy(notes = enabled) } },
                    "新建笔记", summary = "须在本页逐次确认，45 秒后自动拒绝", enabled = ready)
            }
        }
        item {
            NexoSettingsCard(cardMargin) {
                DetailListRow("调用记录", "最近 24 小时", Icons.Rounded.History, onClick = { history = true })
            }
        }
    }
    NexoWindowDialog(show = rotate, title = "重置访问令牌？", onDismissRequest = { rotate = false }) {
        Text("旧令牌会立即失效，已连接的客户端需要重新配置。")
        MiuixDialogActions(modifier = Modifier.padding(top = 16.dp), confirmText = "重置",
            onCancel = { rotate = false }, onConfirm = {
                rotate = false
                action("令牌重置失败") {
                    withContext(Dispatchers.IO) { host.token(app, rotate = true) }
                    notice("已重置访问令牌")
                }
            })
    }
    pending?.let { request ->
        NexoWindowDialog(show = true, title = "允许外部助手新建笔记？",
            onDismissRequest = { host.answer(request.id, false) }) {
            Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                Text(request.title, style = MiuixTheme.textStyles.title3)
                Text(request.text, modifier = Modifier.padding(top = 8.dp))
            }
            MiuixDialogActions(modifier = Modifier.padding(top = 16.dp), confirmText = "仅允许本次",
                onCancel = { host.answer(request.id, false) }, onConfirm = { host.answer(request.id, true) })
        }
    }
}

@Composable
internal fun McpServerCallsScreen(onBack: () -> Unit) {
    val calls by McpServerHost.calls.collectAsStateWithLifecycle()
    val app = LocalContext.current.applicationContext
    val formatter = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    LaunchedEffect(app) {
        while (true) {
            withContext(Dispatchers.IO) { McpServerHost.refreshHistory(app) }
            delay(60_000)
        }
    }
    MiuixScaffoldPage(title = "调用记录", onBack = onBack) {
        item { NexoSettingsSmallTitle("最近 24 小时 · 最多 400 条", modifier = Modifier.padding(start = 4.dp)) }
        if (calls.isEmpty()) item {
            NexoSettingsCard(cardMargin) { DetailListRow("暂无调用记录", icon = Icons.Rounded.History) }
        }
        items(calls) { entry ->
            val name = LocalMcpTool.entries.firstOrNull { it.id == entry.tool }?.id ?:
                if (entry.tool == "auth") "访问验证" else "未开放的工具"
            NexoSettingsCard(cardMargin) {
                DetailListRow(name, formatter.format(Instant.ofEpochMilli(entry.time)), value = entry.outcome)
            }
        }
    }
}
