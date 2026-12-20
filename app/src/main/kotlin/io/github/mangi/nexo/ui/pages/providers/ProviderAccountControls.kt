package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.data.repository.ProviderLoginPhase
import io.github.mangi.nexo.data.repository.ProviderLoginState
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProviderAccountControls(
    state: ProviderLoginState,
    authMode: String,
    enabled: Boolean,
    browserError: String?,
    onOpenBrowser: () -> Unit,
    onManageUsage: () -> Unit,
    onLogin: () -> Unit,
    onDisconnect: () -> Unit,
    onCancel: () -> Unit,
) {
    val prompt = state.prompt

    val account = state.account
    val loggedIn = account != null && !account.needsReauthentication
    val needsLogin = !loggedIn || !account.planEnabled
    val brand = if (authMode == ProviderAuthModes.XAI_GROK) "Grok" else "Codex"
    BasicComponent(
        title = account?.email ?: account?.displayName ?: "$brand 账号",
        summary = browserError ?: state.message ?: when (state.phase) {
            ProviderLoginPhase.Loading -> "正在读取登录状态…"
            ProviderLoginPhase.Saving -> "正在保存配置…"
            ProviderLoginPhase.Disconnecting -> "正在退出登录…"
            ProviderLoginPhase.Authorizing -> if (prompt == null) "正在准备授权…" else "请在浏览器中完成授权"
            ProviderLoginPhase.SyncingModels -> "登录成功，正在拉取最新模型…"
            ProviderLoginPhase.AwaitingProbe -> "已同步模型目录，等待你确认试跑"
            ProviderLoginPhase.Probing -> "正在验证选中的模型…"
            ProviderLoginPhase.Idle -> when {
                account == null -> if (authMode == ProviderAuthModes.OPENAI_CHATGPT) {
                    "使用 ChatGPT 账号登录 Codex"
                } else {
                    "登录后使用 Grok 订阅额度"
                }
                account.needsReauthentication -> "请重新登录"
                !account.planEnabled -> "账号尚未授予模型调用权限"
                authMode == ProviderAuthModes.OPENAI_CHATGPT -> "已登录 Codex"
                else -> "已登录 Grok"
            }
        },
    )
    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        prompt?.userCode?.let { userCode ->
            SelectionContainer {
                Text(
                    text = userCode,
                    style = MiuixTheme.textStyles.headline1,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
        }
        val actions = buildList {
            if (state.isBusy) {
                if (prompt != null) {
                    add(NexoDialogActionSpec(text = "打开浏览器", primary = true, onClick = onOpenBrowser))
                }
                if (state.phase in setOf(
                        ProviderLoginPhase.Saving,
                        ProviderLoginPhase.Authorizing,
                        ProviderLoginPhase.SyncingModels,
                        ProviderLoginPhase.AwaitingProbe,
                        ProviderLoginPhase.Probing,
                    )
                ) {
                    add(NexoDialogActionSpec(text = "取消", onClick = onCancel))
                }
            } else {
                if (needsLogin) {
                    add(
                        NexoDialogActionSpec(
                            text = if (loggedIn) "重新授权" else "使用 $brand 登录",
                            enabled = enabled,
                            primary = true,
                            onClick = onLogin,
                        ),
                    )
                } else if (authMode == ProviderAuthModes.OPENAI_CHATGPT) {
                    add(NexoDialogActionSpec(text = "管理用量", enabled = enabled, onClick = onManageUsage))
                }
                if (loggedIn) {
                    add(NexoDialogActionSpec(text = "退出登录", enabled = enabled, onClick = onDisconnect))
                }
            }
        }
        NexoEqualButtonRow(actions = actions, buttonHeight = 44.dp)
    }
}

internal fun openProviderAccountLink(context: Context, url: String): String? {
    val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return "授权链接无效"
    val needsNewTask = context !is android.app.Activity
    val customTabIntent = Intent(Intent.ACTION_VIEW, uri).apply {
        val extras = android.os.Bundle().apply {
            putBinder("android.support.customtabs.extra.SESSION", null)
        }
        putExtras(extras)
        putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
        putExtra("android.support.customtabs.extra.SHARE_MENU_ITEM", true)
        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(customTabIntent)
        null
    } catch (_: Exception) {
        try {
            val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
            null
        } catch (_: ActivityNotFoundException) {
            "未找到可用系统浏览器，请点击复制链接后在外部浏览器中打开"
        } catch (_: SecurityException) {
            "无法拉起系统浏览器，请检查浏览器权限或复制链接手动打开"
        }
    }
}
