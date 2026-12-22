package io.github.mangi.nexo.ui.screens.capability

import io.github.mangi.nexo.ui.pages.providers.CookieLoginActivity
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultEntry
import io.github.mangi.nexo.data.repository.CredentialVaultInspection
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val FILTER_ALL = 0
private const val FILTER_WEB = 1
private const val FILTER_PASSWORD = 2
private const val FILTER_TOKEN = 3

@Composable
internal fun CredentialVaultScreen(
    onBack: () -> Unit,
    onChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val repo = remember(appContext) { CredentialVaultRepository(appContext) }
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal

    var filter by rememberSaveable { mutableIntStateOf(FILTER_ALL) }
    var entries by remember { mutableStateOf<List<CredentialVaultEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var showGithub by remember { mutableStateOf(false) }
    if (showGithub) io.github.mangi.nexo.ui.components.GitHubLoginHost(null, { showGithub = false }) {
        showGithub = false
        reloadKey++
    }
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackError by remember { mutableStateOf(false) }
    var showWebLoginDialog by remember { mutableStateOf(false) }
    var showManualDialog by remember { mutableStateOf(false) }
    var inspecting by remember { mutableStateOf<CredentialVaultInspection?>(null) }
    var deleting by remember { mutableStateOf<CredentialVaultEntry?>(null) }

    val webLoginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val savedLabel = result.data?.getStringExtra(CookieLoginActivity.RESULT_LABEL).orEmpty()
            val cookies = result.data?.getIntExtra(CookieLoginActivity.RESULT_COOKIE_COUNT, 0) ?: 0
            feedback = "已加密保存「${savedLabel.ifBlank { "网页会话" }}」（Cookie $cookies 项）"
            feedbackError = false
            reloadKey++
            onChanged()
        } else if (result.resultCode == CookieLoginActivity.RESULT_ERROR) {
            feedback = result.data?.getStringExtra(CookieLoginActivity.RESULT_ERROR_MESSAGE)
                ?: "网页登录未完成"
            feedbackError = true
        }
    }

    LaunchedEffect(reloadKey) {
        loading = true
        runCatching {
            withContext(Dispatchers.IO) { repo.listAll() }
        }.onSuccess {
            entries = it
        }.onFailure {
            feedback = "无法读取凭证保险箱：${it.message?.take(120) ?: "请重试"}"
            feedbackError = true
        }
        loading = false
    }

    val visibleEntries = remember(entries, filter) {
        when (filter) {
            FILTER_WEB -> entries.filter { it.kind == CredentialVaultKind.WEB_SESSION }
            FILTER_PASSWORD -> entries.filter { it.kind == CredentialVaultKind.PASSWORD }
            FILTER_TOKEN -> entries.filter {
                it.kind == CredentialVaultKind.API_TOKEN ||
                    it.kind == CredentialVaultKind.OAUTH_TOKEN ||
                    it.kind == CredentialVaultKind.CUSTOM_HEADER
            }
            else -> entries
        }
    }

    EntryBackHandler(enabled = showWebLoginDialog || showManualDialog || inspecting != null || deleting != null) {
        showWebLoginDialog = false
        showManualDialog = false
        inspecting = null
        deleting = null
    }

    MiuixScaffoldPage(
        title = "统一凭证保险箱",
        compactTitle = true,
        onBack = onBack,
        actions = {
            NexoIconButton(enabled = !loading, onClick = { reloadKey++ }) {
                Icon(NexoIcons.Refresh, contentDescription = "刷新凭证")
            }
            NexoIconButton(onClick = { showManualDialog = true }) {
                Icon(NexoIcons.Add, contentDescription = "添加凭证")
            }
        },
    ) {
        feedback?.let { msg ->
            item("vault_feedback") {
                Text(
                    text = msg,
                    modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 8.dp),
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (feedbackError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }

        item("vault_quick_actions") {
            NexoSettingsSmallTitle("获取与添加凭证")
            NexoSettingsGroup {
                DetailListRow(
                    title = "登录 / 绑定 GitHub 账号",
                    icon = NexoIcons.VpnKey,
                    tone = NexoIconTone.DATA,
                    onClick = { showGithub = true },
                )
                CapabilityDivider()
                DetailListRow(
                    title = "网页登录获取凭证",
                    subtitle = "支持手机验证码、微信扫码及网页登录，自动加密保存会话",
                    icon = NexoIcons.Language,
                    tone = NexoIconTone.MODEL,
                    onClick = { showWebLoginDialog = true },
                )
                CapabilityDivider()
                DetailListRow(
                    title = "手动添加密码/令牌",
                    subtitle = "保存账号密码、Bearer Token 或自定义请求头，按域名隔离复用",
                    icon = NexoIcons.VpnKey,
                    tone = NexoIconTone.DATA,
                    onClick = { showManualDialog = true },
                )
            }
        }

        item("vault_filters") {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    FILTER_ALL to "全部 (${entries.size})",
                    FILTER_WEB to "网页会话",
                    FILTER_PASSWORD to "账号密码",
                    FILTER_TOKEN to "API 令牌",
                ).forEach { (id, title) ->
                    NexoChoiceChip(
                        text = title,
                        selected = filter == id,
                        onClick = { filter = id },
                    )
                }
            }
        }

        item("vault_list_header") {
            NexoSettingsSmallTitle("已保存凭证 (${visibleEntries.size})")
            if (!loading && visibleEntries.isEmpty()) {
                NexoSettingsGroup {
                    DetailListRow(
                        title = "暂无已保存凭证",
                        subtitle = "点按上方「网页登录获取凭证」或手动添加",
                        icon = NexoIcons.Lock,
                        tone = NexoIconTone.SYSTEM,
                        onClick = { showWebLoginDialog = true },
                    )
                }
            }
        }

        items(visibleEntries, key = { "vault:${it.id}" }) { entry ->
            NexoSettingsGroup {
                DetailListRow(
                    title = entry.label,
                    subtitle = buildEntrySubtitle(entry),
                    icon = vaultKindIcon(entry.kind),
                    tone = vaultKindTone(entry.kind),
                    value = vaultKindLabel(entry.kind),
                    onClick = {
                        scope.launch {
                            val detail = runCatching {
                                withContext(Dispatchers.IO) { repo.inspectMetadata(entry.id) }
                            }.getOrNull()
                            if (detail != null) inspecting = detail
                        }
                    },
                )
            }
        }
    }

    if (showWebLoginDialog) {
        WebLoginUrlDialog(
            onDismiss = { showWebLoginDialog = false },
            onLaunch = { url, label ->
                showWebLoginDialog = false
                webLoginLauncher.launch(
                    CookieLoginActivity.createIntent(
                        context = context,
                        initialUrl = url,
                        label = label,
                    ),
                )
            },
        )
    }

    if (showManualDialog) {
        ManualVaultEntryDialog(
            onDismiss = { showManualDialog = false },
            onSave = { draft ->
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { repo.upsert(draft) }
                        showManualDialog = false
                        feedback = "凭证已加密保存到保险箱"
                        feedbackError = false
                        reloadKey++
                        onChanged()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Throwable) {
                        feedback = err.message?.take(140) ?: "保存凭证失败"
                        feedbackError = true
                    }
                }
            },
        )
    }

    inspecting?.let { detail ->
        VaultEntryInspectDialog(
            inspection = detail,
            onDismiss = { inspecting = null },
            onCopySecret = {
                scope.launch {
                    val copied = runCatching {
                        withContext(Dispatchers.IO) { repo.readPayload(detail.entry.id) }
                    }.getOrNull()?.let { payload ->
                        payload.bearerToken.ifBlank {
                            payload.password.ifBlank {
                                payload.authorization.ifBlank {
                                    payload.headers.values.firstOrNull().orEmpty().ifBlank { payload.cookies }
                                }
                            }
                        }
                    }
                    if (!copied.isNullOrBlank()) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText(detail.entry.label, copied))
                        feedback = "已复制「${detail.entry.label}」凭证内容到剪贴板"
                        feedbackError = false
                    } else {
                        feedback = "无法读取凭证内容，可能需要重新登录"
                        feedbackError = true
                    }
                }
            },
            onRelogin = {
                inspecting = null
                webLoginLauncher.launch(
                    CookieLoginActivity.createIntent(
                        context = context,
                        initialUrl = detail.entry.originUrl,
                        label = detail.entry.label,
                        targetHost = detail.entry.host,
                        vaultEntryId = detail.entry.id,
                    ),
                )
            },
            onDelete = {
                inspecting = null
                deleting = detail.entry
            },
        )
    }

    deleting?.let { target ->
        NexoWindowDialog(
            show = true,
            title = "删除凭证？",
            summary = "将永久移除「${target.label}」（${target.host}）的加密凭证，已绑定它的连接需重新选择凭证。",
            onDismissRequest = { deleting = null },
        ) {
            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(text = "取消", onClick = { deleting = null }),
                    NexoDialogActionSpec(
                        text = "删除",
                        destructive = true,
                        onClick = {
                            deleting = null
                            scope.launch {
                                runCatching { withContext(Dispatchers.IO) { repo.delete(target.id) } }
                                feedback = "已删除「${target.label}」"
                                feedbackError = false
                                reloadKey++
                                onChanged()
                            }
                        },
                    ),
                ),
            )
        }
    }
}

@Composable
private fun WebLoginUrlDialog(
    onDismiss: () -> Unit,
    onLaunch: (url: String, label: String) -> Unit,
) {
    var url by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    NexoWindowDialog(
        show = true,
        title = "网页登录获取凭证",
        summary = "输入任意网站地址，支持手机验证码、微信/飞书扫码及桌面版切换，登录后一键加密保存。",
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            NexoTextField(value = url, onValueChange = { url = it.take(2_048) }, label = "登录网址",
                supportingText = "例如 https://example.com/login", singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            NexoTextField(value = label, onValueChange = { label = it.take(80) }, label = "凭证名称",
                supportingText = "可选，默认使用域名", singleLine = true, modifier = Modifier.fillMaxWidth())
            NexoEqualButtonRow(actions = listOf(
                NexoDialogActionSpec("打开登录页", onClick = { onLaunch(url.trim(), label.trim()) }, enabled = url.isNotBlank(), primary = true),
                NexoDialogActionSpec("取消", onClick = onDismiss),
            ))
        }
    }
}

@Composable
private fun ManualVaultEntryDialog(
    onDismiss: () -> Unit,
    onSave: (CredentialVaultDraft) -> Unit,
) {
    var kind by remember { mutableStateOf(CredentialVaultKind.API_TOKEN) }
    var label by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var usernameOrHeader by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }

    NexoWindowDialog(
        show = true,
        title = "手动添加凭证",
        summary = "凭据经 Android Keystore AES-GCM 加密并按域名绑定，绝不跨域名发送。",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    CredentialVaultKind.API_TOKEN to "API 令牌",
                    CredentialVaultKind.PASSWORD to "账号密码",
                    CredentialVaultKind.CUSTOM_HEADER to "自定义头",
                ).forEach { (itemKind, title) ->
                    NexoChoiceChip(text = title, selected = kind == itemKind, onClick = { kind = itemKind })
                }
            }
            NexoTextField(value = label, onValueChange = { label = it.take(80) }, label = "名称", singleLine = true, modifier = Modifier.fillMaxWidth())
            NexoTextField(value = host, onValueChange = { host = it.take(256) }, label = "域名/网址",
                supportingText = "例如 api.example.com", singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            if (kind == CredentialVaultKind.PASSWORD || kind == CredentialVaultKind.CUSTOM_HEADER) {
                NexoTextField(value = usernameOrHeader, onValueChange = { usernameOrHeader = it.take(128) },
                    label = if (kind == CredentialVaultKind.PASSWORD) "账号" else "请求头名",
                    supportingText = if (kind == CredentialVaultKind.CUSTOM_HEADER) "例如 X-API-Key" else null,
                    singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            NexoTextField(
                value = secret,
                onValueChange = { secret = it.take(8_192) },
                label = when (kind) {
                    CredentialVaultKind.PASSWORD -> "密码"
                    CredentialVaultKind.CUSTOM_HEADER -> "请求头值"
                    else -> "令牌"
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            NexoTextField(value = notes, onValueChange = { notes = it.take(300) }, label = "备注", singleLine = true, modifier = Modifier.fillMaxWidth())
            val headerReady = kind != CredentialVaultKind.CUSTOM_HEADER || usernameOrHeader.isNotBlank()
            NexoEqualButtonRow(actions = listOf(
                NexoDialogActionSpec(
                    text = "加密保存",
                    primary = true,
                    enabled = host.isNotBlank() && secret.isNotBlank() && headerReady,
                    onClick = {
                        val payload = when (kind) {
                            CredentialVaultKind.PASSWORD -> CredentialVaultPayload(password = secret)
                            CredentialVaultKind.CUSTOM_HEADER -> CredentialVaultPayload(headers = mapOf(usernameOrHeader.trim() to secret.trim()))
                            else -> CredentialVaultPayload(bearerToken = secret.trim())
                        }
                        onSave(CredentialVaultDraft(
                            label = label.trim(), kind = kind, hostOrUrl = host.trim(),
                            username = if (kind == CredentialVaultKind.PASSWORD) usernameOrHeader.trim() else "",
                            payload = payload, notes = notes.trim(),
                        ))
                    },
                ),
                NexoDialogActionSpec("取消", onClick = onDismiss),
            ))
        }
    }
}

@Composable
private fun VaultEntryInspectDialog(
    inspection: CredentialVaultInspection,
    onDismiss: () -> Unit,
    onCopySecret: () -> Unit,
    onRelogin: () -> Unit,
    onDelete: () -> Unit,
) {
    val entry = inspection.entry
    val summary = buildString {
        append("绑定域名：").append(entry.host)
        append("\n类型：").append(vaultKindLabel(entry.kind))
        if (entry.username.isNotBlank()) append("\n账号：").append(entry.username)
        if (inspection.hasCookies) append("\n会话 Cookie：已加密保存（").append(entry.cookieCount).append(" 项）")
        if (inspection.hasAuthorization || inspection.hasBearerToken) append("\n授权令牌：已加密（••••••••）")
        if (inspection.hasPassword) append("\n密码：已加密（••••••••）")
        if (inspection.headerNames.isNotEmpty()) {
            append("\n请求头：").append(inspection.headerNames.joinToString(", "))
        }
        if (inspection.storageTokenKeys.isNotEmpty()) {
            append("\n存储键：").append(inspection.storageTokenKeys.joinToString(", "))
        }
        if (!inspection.secretReadable) append("\n状态：密钥不可用，建议重新登录")
        if (entry.notes.isNotBlank()) append("\n备注：").append(entry.notes)
        append("\n更新：").append(formatVaultTime(entry.updatedAt))
        if (entry.lastUsedAt > 0L) append(" · 最近使用：").append(formatVaultTime(entry.lastUsedAt))
    }
    NexoWindowDialog(
        show = true,
        title = entry.label,
        summary = summary,
        onDismissRequest = onDismiss,
    ) {
        NexoEqualButtonRow(
            actions = buildList {
                if (entry.kind == CredentialVaultKind.WEB_SESSION) {
                    add(NexoDialogActionSpec(text = "重新登录", primary = true, onClick = onRelogin))
                }
                add(
                    NexoDialogActionSpec(
                        text = "复制凭据",
                        primary = entry.kind != CredentialVaultKind.WEB_SESSION,
                        enabled = inspection.secretReadable,
                        onClick = onCopySecret,
                    ),
                )
                add(NexoDialogActionSpec(text = "删除", destructive = true, onClick = onDelete))
                add(NexoDialogActionSpec(text = "关闭", onClick = onDismiss))
            },
        )
    }
}

internal fun vaultKindLabel(kind: String): String = when (kind) {
    CredentialVaultKind.WEB_SESSION -> "网页会话"
    CredentialVaultKind.PASSWORD -> "账号密码"
    CredentialVaultKind.API_TOKEN -> "API 令牌"
    CredentialVaultKind.OAUTH_TOKEN -> "OAuth 令牌"
    CredentialVaultKind.CUSTOM_HEADER -> "自定义头"
    else -> kind
}

private fun vaultKindIcon(kind: String) = when (kind) {
    CredentialVaultKind.WEB_SESSION -> NexoIcons.Language
    CredentialVaultKind.PASSWORD -> NexoIcons.Password
    CredentialVaultKind.CUSTOM_HEADER -> NexoIcons.Key
    else -> NexoIcons.VpnKey
}

private fun vaultKindTone(kind: String): NexoIconTone = when (kind) {
    CredentialVaultKind.WEB_SESSION -> NexoIconTone.MODEL
    CredentialVaultKind.PASSWORD -> NexoIconTone.MEMORY
    CredentialVaultKind.CUSTOM_HEADER -> NexoIconTone.AUTOMATION
    else -> NexoIconTone.DATA
}

private fun buildEntrySubtitle(entry: CredentialVaultEntry): String = buildList {
    add(entry.host)
    if (entry.kind == CredentialVaultKind.WEB_SESSION && entry.cookieCount > 0) {
        add("Cookie ${entry.cookieCount} 项")
    } else if (entry.username.isNotBlank()) {
        add(entry.username)
    }
    if (entry.lastUsedAt > 0L) add("已复用")
}.joinToString(" · ")

private fun formatVaultTime(epochMs: Long): String = runCatching {
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
}.getOrDefault("")
