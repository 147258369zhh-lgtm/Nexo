package io.github.mangi.nexo.ui.screens.terminal

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxPackageProfileInstaller
import io.github.mangi.nexo.agent.terminal.LinuxPackageProfiles
import io.github.mangi.nexo.agent.terminal.MdnsAdvertiserState
import io.github.mangi.nexo.agent.terminal.NexoRemoteDevService
import io.github.mangi.nexo.agent.terminal.PackageProfileInstallResult
import io.github.mangi.nexo.agent.terminal.RemoteDevPortStatus
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.smoothShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Structured ColorOS-style Turnkey Remote Dev card mounted in [LinuxEnvironmentScreen]:
 * Header (title + mDNS pill + icon refresh), SSH Terminal, WebDAV Mount, and Local Dev Ports.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RemoteDevQuickCard(
    context: Context,
    ubuntuReady: Boolean,
    externalBusy: Boolean,
    modifier: Modifier = Modifier,
) {
    val appContext = context.applicationContext
    val service = remember(appContext) { NexoRemoteDevService.get(appContext) }
    val snapshot by service.state.collectAsState()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var localBusy by remember { mutableStateOf(false) }
    var installingSsh by remember { mutableStateOf(false) }
    var feedbackNotice by remember { mutableStateOf<String?>(null) }
    var showKeysDialog by remember { mutableStateOf(false) }
    var authorizedKeys by remember { mutableStateOf<List<String>>(emptyList()) }
    var keyDraft by remember { mutableStateOf("") }
    var keyError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(service, ubuntuReady) {
        withContext(Dispatchers.IO) { service.refresh() }
    }
    LaunchedEffect(feedbackNotice) {
        if (feedbackNotice != null) {
            delay(2_000L)
            feedbackNotice = null
        }
    }

    val copiedLabel = stringResource(R.string.remote_dev_copied)
    val openFailedLabel = stringResource(R.string.remote_dev_open_failed)

    fun copyText(label: String, content: String) {
        if (content.isBlank()) return
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, content)))
            feedbackNotice = "$label · $copiedLabel"
        }
    }

    fun openLocalPortInBrowser(port: Int) {
        val url = "http://127.0.0.1:$port"
        val launched = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        }.isSuccess
        if (!launched) {
            feedbackNotice = openFailedLabel
        }
    }

    fun runServiceAction(block: () -> Unit) {
        if (localBusy || externalBusy || installingSsh) return
        localBusy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } finally {
                localBusy = false
            }
        }
    }

    fun installSshPackage() {
        if (localBusy || externalBusy || installingSsh) return
        installingSsh = true
        feedbackNotice = "安装 SSH 中…"
        scope.launch {
            try {
                val installer = LinuxPackageProfileInstaller(
                    context = appContext,
                    distribution = LinuxDistribution.UBUNTU,
                    profile = LinuxPackageProfiles.SSH,
                )
                val result = installer.install()
                withContext(Dispatchers.IO) { service.refresh() }
                feedbackNotice = when (result) {
                    PackageProfileInstallResult.Installed,
                    PackageProfileInstallResult.AlreadyReady -> "SSH 服务已就绪"
                    PackageProfileInstallResult.EnvironmentNotReady -> "请先安装 Ubuntu"
                    is PackageProfileInstallResult.Failed -> result.reason?.take(32) ?: "SSH 安装失败"
                    is PackageProfileInstallResult.DependencyMissing -> "缺少前置组件"
                }
            } finally {
                installingSsh = false
            }
        }
    }

    fun openKeysDialog() {
        keyError = null
        keyDraft = ""
        showKeysDialog = true
        scope.launch {
            authorizedKeys = withContext(Dispatchers.IO) { service.listAuthorizedKeys() }
        }
    }

    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val colors = MiuixTheme.colorScheme
    val actionEnabled = ubuntuReady && !localBusy && !externalBusy && !installingSsh
    val ssh = snapshot.ssh
    val webDav = snapshot.webDav
    val mdns = snapshot.mdns

    val (mdnsLabel, mdnsTone) = when (mdns.state) {
        MdnsAdvertiserState.ACTIVE, MdnsAdvertiserState.REGISTERING ->
            stringResource(R.string.remote_dev_mdns_on) to NexoStatusTone.Positive
        MdnsAdvertiserState.ERROR, MdnsAdvertiserState.UNAVAILABLE ->
            stringResource(R.string.remote_dev_mdns_err) to NexoStatusTone.Warning
        MdnsAdvertiserState.STOPPED ->
            stringResource(R.string.remote_dev_mdns_off) to NexoStatusTone.Neutral
    }

    NexoSettingsCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = pageHorizontal, vertical = 6.dp),
        insideMargin = PaddingValues(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Header: semantic icon tile + title + mDNS pill + corner icon-only refresh button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(
                    icon = NexoIcons.Code,
                    tone = NexoIconTone.AUTOMATION,
                    size = 34.dp,
                    glyphSize = 18.dp,
                )
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.remote_dev_title),
                        style = MiuixTheme.textStyles.headline2,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    NexoStatusPill(text = mdnsLabel, tone = mdnsTone)
                }
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(smoothShape(10.dp))
                        .background(colors.surfaceContainer.copy(alpha = 0.72f))
                        .clickable(enabled = !localBusy) {
                            runServiceAction { service.refresh() }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = NexoIcons.Refresh,
                        contentDescription = stringResource(R.string.remote_dev_refresh),
                        tint = if (localBusy) colors.disabledOnSecondaryVariant else colors.onSurfaceVariantActions,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (!ubuntuReady) {
                NexoHairlineDivider()
                Text(
                    text = stringResource(R.string.remote_dev_need_ubuntu),
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                // Subsection 1: SSH Terminal Service
                NexoHairlineDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        NexoStatusPill(
                            text = when {
                                ssh.running -> stringResource(R.string.remote_dev_ssh_running, ssh.port)
                                ssh.sshPackageMissing -> stringResource(R.string.remote_dev_ssh_not_installed)
                                else -> "SSH ${stringResource(R.string.remote_dev_stopped)}"
                            },
                            tone = when {
                                ssh.running -> NexoStatusTone.Positive
                                ssh.sshPackageMissing -> NexoStatusTone.Warning
                                else -> NexoStatusTone.Neutral
                            },
                        )
                        Text(
                            text = snapshot.lanAddress.orEmpty().ifBlank { stringResource(R.string.remote_dev_ssh_section) },
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        NexoStatusPill(
                            text = if (ssh.authorizedKeysCount > 0) "已配 ${ssh.authorizedKeysCount} 把公钥" else "需添加公钥",
                            tone = if (ssh.authorizedKeysCount > 0) NexoStatusTone.Positive else NexoStatusTone.Warning,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (ssh.sshPackageMissing) {
                            NexoCompactAction(
                                text = if (installingSsh) "安装中" else "安装 SSH",
                                icon = NexoIcons.Download,
                                selected = true,
                                enabled = actionEnabled,
                                onClick = ::installSshPackage,
                            )
                        } else {
                            NexoCompactAction(
                                text = stringResource(if (ssh.running) R.string.remote_dev_ssh_stop else R.string.remote_dev_ssh_start),
                                icon = NexoIcons.Terminal,
                                selected = ssh.running,
                                enabled = actionEnabled,
                                onClick = { runServiceAction { if (ssh.running) service.stopSsh() else service.startSsh() } },
                            )
                        }
                        NexoCompactAction(
                            text = "公钥",
                            icon = NexoIcons.Key,
                            enabled = !localBusy,
                            onClick = ::openKeysDialog,
                        )
                        NexoCompactAction(
                            text = stringResource(R.string.remote_dev_copy),
                            icon = NexoIcons.ContentCopy,
                            enabled = ssh.sshCommand.isNotBlank(),
                            onClick = { copyText("SSH", ssh.sshCommand) },
                        )
                        NexoCompactAction(
                            text = stringResource(R.string.remote_dev_copy_vscode),
                            icon = NexoIcons.Code,
                            enabled = ssh.vscodeSnippet.isNotBlank(),
                            onClick = { copyText("VS Code", ssh.vscodeSnippet) },
                        )
                    }
                }

                // Subsection 2: WebDAV File Mount
                NexoHairlineDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.remote_dev_webdav_section),
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        NexoStatusPill(
                            text = if (webDav.running) {
                                stringResource(R.string.remote_dev_webdav_running, webDav.port)
                            } else {
                                stringResource(R.string.remote_dev_stopped)
                            },
                            tone = if (webDav.running) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        NexoCompactAction(
                            text = stringResource(if (webDav.running) R.string.remote_dev_webdav_stop else R.string.remote_dev_webdav_start),
                            icon = NexoIcons.FolderShared,
                            selected = webDav.running,
                            enabled = actionEnabled,
                            onClick = { runServiceAction { if (webDav.running) service.stopWebDav() else service.startWebDav() } },
                        )
                        NexoCompactAction(
                            text = stringResource(R.string.remote_dev_copy_webdav),
                            icon = NexoIcons.ContentCopy,
                            enabled = webDav.running && !webDav.ephemeralPassword.isNullOrBlank(),
                            onClick = { copyText("WebDAV", webDav.credentialsClipboardText()) },
                        )
                    }
                }

                // Subsection 3: Local Dev Service Ports
                NexoHairlineDivider()
                val visiblePorts = remember(snapshot.ports) { selectCompactPorts(snapshot.ports) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.remote_dev_ports_section),
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (visiblePorts.isNotEmpty()) {
                            NexoStatusPill(
                                text = "${visiblePorts.size}",
                                tone = NexoStatusTone.Positive,
                            )
                        }
                    }
                    if (visiblePorts.isEmpty()) {
                        Text(
                            text = stringResource(R.string.remote_dev_ports_empty_tip),
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            visiblePorts.forEach { portStatus ->
                                RemoteDevPortItemRow(
                                    portStatus = portStatus,
                                    onOpen = { openLocalPortInBrowser(portStatus.port) },
                                    onCopy = {
                                        val targetUrl = portStatus.url.ifBlank { "http://127.0.0.1:${portStatus.port}" }
                                        copyText(":${portStatus.port}", targetUrl)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Bottom single-line feedback / error slot
            val inlineNotice = feedbackNotice ?: ssh.lastError ?: webDav.lastError
            if (!inlineNotice.isNullOrBlank()) {
                Text(
                    text = inlineNotice,
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (feedbackNotice != null) colors.primary else colors.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    if (showKeysDialog) {
        SshAuthorizedKeysDialog(
            authorizedKeys = authorizedKeys,
            keyDraft = keyDraft,
            keyError = keyError,
            onKeyDraftChange = {
                keyDraft = it
                keyError = null
            },
            onDismiss = { showKeysDialog = false },
            onClearAll = {
                scope.launch {
                    withContext(Dispatchers.IO) { service.clearAuthorizedKeys() }
                    authorizedKeys = emptyList()
                    feedbackNotice = "已清空公钥"
                }
            },
            onAddKey = {
                val candidate = keyDraft.trim()
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { service.addAuthorizedKey(candidate) }
                    if (ok) {
                        authorizedKeys = withContext(Dispatchers.IO) { service.listAuthorizedKeys() }
                        keyDraft = ""
                        keyError = null
                        feedbackNotice = "已添加公钥"
                    } else {
                        keyError = "公钥格式无效"
                    }
                }
            },
        )
    }
}

@Composable
private fun NexoHairlineDivider(modifier: Modifier = Modifier) {
    val border = LocalNexoThemeTokens.current.border
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(border.dividerThickness.coerceAtLeast(0.5.dp))
            .background(border.dividerColor),
    )
}

@Composable
private fun RemoteDevPortItemRow(
    portStatus: RemoteDevPortStatus,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val reachLabel = if (portStatus.lanReachable) "局域网" else "本机"
    val serviceName = portStatus.label.ifBlank { "HTTP" }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(smoothShape(12.dp))
            .background(colors.surfaceContainer.copy(alpha = 0.65f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = ":${portStatus.port} · $serviceName · $reachLabel",
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = FontWeight.Medium,
            color = if (portStatus.alive) colors.onSurface else colors.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        PortMiniChip(
            text = stringResource(R.string.remote_dev_open),
            icon = NexoIcons.OpenInBrowser,
            emphasized = true,
            onClick = onOpen,
        )
        PortMiniChip(
            text = stringResource(R.string.remote_dev_copy),
            icon = NexoIcons.ContentCopy,
            emphasized = false,
            onClick = onCopy,
        )
    }
}

@Composable
private fun PortMiniChip(
    text: String,
    icon: ImageVector,
    emphasized: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val containerColor = if (emphasized) colors.primary.copy(alpha = 0.14f) else colors.surface.copy(alpha = 0.85f)
    val contentColor = if (emphasized) colors.primary else colors.onSurfaceVariantActions
    Row(
        modifier = Modifier
            .clip(smoothShape(10.dp))
            .background(containerColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote2,
            fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun SshAuthorizedKeysDialog(
    authorizedKeys: List<String>,
    keyDraft: String,
    keyError: String?,
    onKeyDraftChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onClearAll: () -> Unit,
    onAddKey: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    NexoWindowDialog(
        show = true,
        title = "SSH 公钥（${authorizedKeys.size}）",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NexoTextField(
                value = keyDraft,
                onValueChange = onKeyDraftChange,
                label = "SSH 公钥",
                supportingText = "粘贴 ssh-ed25519 或 ssh-rsa 公钥",
                useLabelAsPlaceholder = true,
                modifier = Modifier.fillMaxWidth(),
            )
            keyError?.let { err ->
                Text(
                    text = err,
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (authorizedKeys.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 140.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    authorizedKeys.forEachIndexed { idx, key ->
                        Text(
                            text = "${idx + 1}. ${compactKeyLabel(key)}",
                            style = MiuixTheme.textStyles.footnote1,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                NexoCompactAction(
                    text = "清空公钥",
                    icon = NexoIcons.DeleteOutline,
                    onClick = onClearAll,
                )
            }
            MiuixDialogActions(
                confirmText = "添加",
                cancelText = "关闭",
                confirmEnabled = keyDraft.isNotBlank(),
                onCancel = onDismiss,
                onConfirm = onAddKey,
            )
        }
    }
}

private fun compactKeyLabel(key: String): String {
    val parts = key.trim().split(Regex("\\s+"))
    val algo = parts.getOrNull(0).orEmpty()
    val payload = parts.getOrNull(1).orEmpty()
    val comment = parts.drop(2).joinToString(" ").trim()
    val tail = if (payload.length > 10) "...${payload.takeLast(8)}" else payload
    return if (comment.isNotBlank()) "$algo $comment ($tail)" else "$algo $tail"
}

private fun selectCompactPorts(ports: List<RemoteDevPortStatus>): List<RemoteDevPortStatus> {
    val active = ports.filter { it.alive }
    if (active.isNotEmpty()) return active.take(6)
    return ports.filter { it.managed }.take(2)
}
