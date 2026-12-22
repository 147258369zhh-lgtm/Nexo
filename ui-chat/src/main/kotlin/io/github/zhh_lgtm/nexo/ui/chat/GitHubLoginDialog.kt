package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun GitHubLoginDialog(
    accounts: List<Pair<String, String>>,
    busy: Boolean,
    code: String?,
    error: String?,
    onAccount: (String) -> Unit,
    onPaste: () -> Unit,
    onGenerate: () -> Unit,
    onAuthorize: (() -> Unit)?,
    onCopyAndOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConversationProjectDialog(true, "登录 / 绑定 GitHub 账号", onDismiss) {
        if (code != null) {
            Text("在 GitHub 输入设备码 $code")
            WorkflowButton("复制设备码并打开 GitHub", Modifier.fillMaxWidth(), onClick = onCopyAndOpen)
            Text("等待授权…", style = MiuixTheme.textStyles.footnote1)
        } else {
            accounts.forEach { (id, name) ->
                WorkflowButton(name, Modifier.fillMaxWidth(), primary = false, enabled = !busy) { onAccount(id) }
            }
            Text("粘贴 Fine-grained 或 Classic 令牌后，将向 GitHub 验证并加密存入凭据保险箱。",
                style = MiuixTheme.textStyles.footnote1)
            WorkflowButton(if (busy) "正在验证…" else "粘贴并验证令牌", Modifier.fillMaxWidth(),
                enabled = !busy, onClick = onPaste)
            if (onAuthorize != null) {
                WorkflowButton("GitHub 设备授权", Modifier.fillMaxWidth(), primary = false,
                    enabled = !busy, onClick = onAuthorize)
            }
            if (!busy) ProjectLink("去 GitHub 生成令牌", onGenerate)
        }
        error?.let { Text(it, color = MiuixTheme.colorScheme.error) }
        ProjectLink("取消", onDismiss)
    }
}
