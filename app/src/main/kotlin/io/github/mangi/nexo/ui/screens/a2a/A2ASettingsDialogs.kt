package io.github.mangi.nexo.ui.screens.a2a

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2AArtifactEntity
import io.github.mangi.nexo.fork.a2a.A2AArtifactQuarantineState
import io.github.mangi.nexo.fork.a2a.A2APeerTokenRecord
import io.github.mangi.nexo.fork.a2a.A2ATaskEntity
import io.github.mangi.nexo.fork.a2a.A2AToolAccess
import io.github.mangi.nexo.fork.a2a.A2AToolTier
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
internal fun A2AInboundToolAccessDialog(
    selectedAccessTools: Set<String>,
    onSelectedAccessToolsChange: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    val configurableTools = remember { A2AToolAccess.CONFIGURABLE_TOOLS.toList() }
    WindowDialog(show = true, title = "编辑入站工具权限", onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("仅此凭证生效。任务恢复不会扩大最初授权；撤销将在下一次调用前生效。")
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                items(
                    items = configurableTools,
                    key = { "a2a_tool:$it" },
                ) { tool ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(tool, style = MiuixTheme.textStyles.body2)
                            Text(
                                text = when (NexoToolEffectClassifier.classify(tool)) {
                                    EffectClass.READ -> "读取"
                                    EffectClass.GUI_ACTION -> "设备操作"
                                    EffectClass.REVERSIBLE_WRITE -> "可恢复写入"
                                    EffectClass.IDEMPOTENT_WRITE -> "设置状态"
                                    EffectClass.EXTERNAL_SIDE_EFFECT -> "外部调用（可能计费）"
                                    else -> "受本机策略约束"
                                },
                                style = MiuixTheme.textStyles.footnote2,
                            )
                        }
                        Switch(
                            checked = tool in selectedAccessTools,
                            onCheckedChange = { checked ->
                                onSelectedAccessToolsChange(
                                    if (checked) selectedAccessTools + tool else selectedAccessTools - tool,
                                )
                            },
                        )
                    }
                }
            }
            MiuixDialogActions(
                confirmText = "保存",
                onCancel = onDismiss,
                onConfirm = { onConfirm(selectedAccessTools.toSet()) },
            )
        }
    }
}

@Composable
internal fun A2AAddPeerDialog(
    show: Boolean,
    editingAgent: A2AAgentEntity?,
    displayName: String,
    onDisplayNameChange: (String) -> Unit,
    cardUrl: String,
    onCardUrlChange: (String) -> Unit,
    endpointOverride: String,
    onEndpointOverrideChange: (String) -> Unit,
    bearerToken: String,
    onBearerTokenChange: (String) -> Unit,
    pairingNotice: String?,
    error: String?,
    busy: Boolean,
    onImportClipboard: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WindowDialog(
        show = show,
        title = if (editingAgent != null) "编辑 A2A 连接" else "添加 A2A Agent",
        onDismissRequest = { if (!busy) onDismiss() },
    ) {
        Column(Modifier.fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "import_clipboard") {
                    TextButton(
                        text = "从剪贴板导入配对信息",
                        enabled = !busy && editingAgent == null,
                        onClick = onImportClipboard,
                    )
                }
                if (pairingNotice != null) {
                    item(key = "pairing_notice") {
                        Text(
                            text = pairingNotice,
                            color = StatusSuccess,
                            style = MiuixTheme.textStyles.footnote1,
                        )
                    }
                }
                item(key = "display_name") {
                    TextField(
                        value = displayName,
                        onValueChange = onDisplayNameChange,
                        label = "显示名称",
                        supportingText = "留空则使用 Agent Card 名称",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item(key = "card_url") {
                    if (editingAgent == null) {
                        TextField(
                            value = cardUrl,
                            onValueChange = { onCardUrlChange(it.trim()) },
                            label = "Agent Card 地址",
                            supportingText = "支持 HTTPS，或局域网 / Tailscale 的 HTTP 地址",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(
                            text = "配对卡片：$cardUrl\n编辑会保留原 Agent 和任务记录；任务地址只能使用此卡片的主机。",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                item(key = "endpoint_override") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextField(
                            value = endpointOverride,
                            onValueChange = { onEndpointOverrideChange(it.trim()) },
                            label = "任务地址（可选）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "电脑卡片仍公布旧的 Tailscale 或公网地址时，可填写已确认可达的任务地址，如 http://192.168.1.20:9900/。刷新卡片会保留此地址。",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                item(key = "bearer_token") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextField(
                            value = bearerToken,
                            onValueChange = onBearerTokenChange,
                            label = if (editingAgent != null) "新 Bearer Token" else "Bearer Token（可选）",
                            supportingText = if (editingAgent != null) "留空则保留现有凭据" else "加密保存在 Android Keystore",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "公网地址必须使用 HTTPS。私网 HTTP 仅允许已明确填写的局域网或 Tailscale 主机。",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                if (error != null) {
                    item(key = "form_error") {
                        Text(error, color = StatusError, style = MiuixTheme.textStyles.footnote1)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            MiuixDialogActions(
                confirmText = if (busy) "保存中…" else if (editingAgent != null) "保存" else "添加",
                cancelText = "取消",
                onCancel = { if (!busy) onDismiss() },
                onConfirm = onConfirm,
            )
        }
    }
}

@Composable
internal fun A2AAgentCard(
    agent: A2AAgentEntity,
    onEnabledChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
) {
    Card(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, bottom = 8.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = agent.displayName,
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${agent.endpointUrl}\nA2A ${agent.protocolVersion} · ${agent.trustState}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (agent.enabled) StatusSuccess else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                Switch(
                    checked = agent.enabled,
                    onCheckedChange = onEnabledChange,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onRefresh) {
                    Icon(NexoIcons.Refresh, contentDescription = stringResource(R.string.a2a_refresh_agent_card))
                }
                TextButton(text = "编辑", onClick = onEdit)
                IconButton(onClick = onDelete) {
                    Icon(
                        NexoIcons.DeleteOutline,
                        contentDescription = stringResource(R.string.a2a_delete_agent),
                        tint = StatusError,
                    )
                }
            }
        }
    }
}

@Composable
internal fun A2ATaskCard(task: A2ATaskEntity, repository: A2AAgentRepository) {
    val artifacts by remember(repository, task.localId) {
        repository.observeArtifacts(task.localId)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    Card(
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = task.remoteTaskId ?: task.localId,
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = task.state +
                    (task.errorMessage?.let { " · $it" } ?: "") +
                    if (task.cancelUnconfirmed) " · 取消未确认" else "",
                style = MiuixTheme.textStyles.footnote2,
                color = when {
                    task.errorCode != null || task.cancelUnconfirmed -> StatusError
                    task.state.contains("COMPLETED") -> StatusSuccess
                    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (artifacts.isNotEmpty()) {
                artifacts.forEach { artifact ->
                    A2AArtifactRow(task.localId, artifact, repository)
                }
            }
        }
    }
}

@Composable
private fun A2AArtifactRow(
    taskId: String,
    artifact: A2AArtifactEntity,
    repository: A2AAgentRepository,
) {
    val scope = rememberCoroutineScope()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = artifact.name ?: artifact.artifactId,
                style = MiuixTheme.textStyles.footnote1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${artifact.mediaTypeSummary ?: "未知类型"} · ${artifact.quarantineState}",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        TextButton(
            text = "拒绝",
            onClick = {
                scope.launch {
                    repository.setArtifactQuarantineState(
                        taskId,
                        artifact.artifactId,
                        A2AArtifactQuarantineState.REJECTED,
                    )
                }
            },
        )
        TextButton(
            text = "批准",
            onClick = {
                scope.launch {
                    repository.setArtifactQuarantineState(
                        taskId,
                        artifact.artifactId,
                        A2AArtifactQuarantineState.APPROVED,
                    )
                }
            },
        )
    }
}

@Composable
internal fun CopyableEndpoint(label: String, value: String) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium)
            Text(
                text = value,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(text = "复制", onClick = { copyText(context, label, value) })
    }
}

internal fun readClipboardText(context: Context): String? =
    context.getSystemService(ClipboardManager::class.java)
        ?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        ?.coerceToText(context)?.toString()?.trim()?.takeIf(String::isNotEmpty)

internal fun copyText(
    context: Context,
    label: String,
    value: String,
    sensitive: Boolean = false,
) {
    val clip = ClipData.newPlainText(label, value)
    if (sensitive) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}

internal fun openAppBatterySettings(context: Context) {
    val uri = Uri.parse("package:${context.packageName}")
    val battery = Intent("android.settings.APPLICATION_BATTERY_SETTINGS", uri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(battery) }.onFailure { openAppDetails(context) }
}

@Composable
internal fun A2ACreatePeerTokenDialog(
    show: Boolean,
    label: String,
    onLabelChange: (String) -> Unit,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WindowDialog(
        show = show,
        title = "新增独立对端 Token",
        onDismissRequest = { if (!busy) onDismiss() },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "为单个对端签发独立凭证与权限白名单；后续轮换或撤销不会影响其他已授权设备。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            TextField(
                value = label,
                onValueChange = { onLabelChange(it.take(48)) },
                label = "对端名称",
                supportingText = "例如：MacBook Pro、公司台式机",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            MiuixDialogActions(
                confirmText = "创建并复制",
                cancelText = "取消",
                onCancel = { if (!busy) onDismiss() },
                onConfirm = onConfirm,
            )
        }
    }
}

@Composable
internal fun A2APeerTokenSection(
    record: A2APeerTokenRecord,
    tier: String,
    allowedToolsSummary: String,
    hasPairingEndpoint: Boolean,
    busy: Boolean,
    onSetTier: (String) -> Unit,
    onEditTools: () -> Unit,
    onCopyToken: () -> Unit,
    onCopyPairing: () -> Unit,
    onRotate: () -> Unit,
    onRevoke: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "${record.label} · ${record.peerId}",
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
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
        NexoEqualButtonRow(
            actions = listOf(
                NexoDialogActionSpec(
                    text = "只读",
                    enabled = !busy && tier != A2AToolTier.READ_ONLY,
                    onClick = { onSetTier(A2AToolTier.READ_ONLY) },
                ),
                NexoDialogActionSpec(
                    text = "授权受限",
                    enabled = !busy && tier != A2AToolTier.RESTRICTED,
                    onClick = { onSetTier(A2AToolTier.RESTRICTED) },
                ),
                NexoDialogActionSpec(
                    text = "编辑工具",
                    enabled = !busy,
                    onClick = onEditTools,
                ),
            ),
            buttonHeight = 38.dp,
        )
        NexoEqualButtonRow(
            actions = buildList {
                add(NexoDialogActionSpec(text = "复制 Token", enabled = !busy, onClick = onCopyToken))
                if (hasPairingEndpoint) {
                    add(NexoDialogActionSpec(text = "配对码", enabled = !busy, onClick = onCopyPairing))
                }
                add(NexoDialogActionSpec(text = "轮换", enabled = !busy, onClick = onRotate))
                add(NexoDialogActionSpec(text = "撤销", enabled = !busy, onClick = onRevoke))
            },
            buttonHeight = 38.dp,
        )
        Text(
            text = "已授权工具：$allowedToolsSummary",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
internal fun A2ABatteryOptimizationCard(
    ignoringBatteryOptimizations: Boolean,
    onRequestIgnoreOptimization: () -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    Card(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (ignoringBatteryOptimizations) {
                    "已忽略电池优化，息屏监听稳定性较好。"
                } else {
                    "未加入电池优化白名单，部分系统会在息屏后冻结网络服务。"
                },
                style = MiuixTheme.textStyles.body2,
                color = if (ignoringBatteryOptimizations) StatusSuccess else StatusError,
            )
            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(
                        text = "忽略电池优化",
                        enabled = !ignoringBatteryOptimizations,
                        onClick = onRequestIgnoreOptimization,
                    ),
                    NexoDialogActionSpec(
                        text = "应用电池设置",
                        onClick = onOpenBatterySettings,
                    ),
                ),
                buttonHeight = 42.dp,
            )
            Text(
                text = "ColorOS / MIUI / EMUI：请同时允许后台活动，并在最近任务中给 Nexo 加锁。不同系统名称可能略有差异。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

internal fun openAppDetails(context: Context) {
    val details = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(details) }
}
