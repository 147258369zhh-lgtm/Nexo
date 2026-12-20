package io.github.zhh_lgtm.nexo.ui.providers

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.layout.heightIn
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The server uses UID when present and otherwise a case-insensitive user name. */
fun magpieCheckinAccountKey(agent: String, uid: String, user: String): String =
    "${agent.lowercase()}|${uid.trim().ifBlank { user.trim().lowercase() }}"

data class MagpieCheckinOption(
    val agent: String,
    val selector: String,
    val label: String,
    val enabled: Boolean,
)

@Composable
fun MagpieCheckinOptions(
    platforms: List<MagpieCheckinOption>,
    accounts: List<MagpieCheckinOption>,
    privacyEnabled: Boolean,
    enabled: Boolean,
    onCheckinChanged: (MagpieCheckinOption, Boolean) -> Unit,
    onPrivacyChanged: (Boolean) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text("一键全签范围", style = MiuixTheme.textStyles.body2)
        Text("关闭后不参与一键全签和自动签到，仍可单独签到", style = MiuixTheme.textStyles.footnote2)
        platforms.forEach { platform ->
            MagpieOptionRow("平台 · ${platform.label}", platform.enabled, enabled) {
                onCheckinChanged(platform, it)
            }
            accounts.filter { it.agent == platform.agent }.forEach { account ->
                MagpieOptionRow("账号 · ${account.label}", account.enabled, enabled) {
                    onCheckinChanged(account, it)
                }
            }
        }
        MagpieOptionRow("请求隐私脱敏", privacyEnabled, true, onPrivacyChanged)
        Text("开启后对请求中的敏感内容进行脱敏", style = MiuixTheme.textStyles.footnote2)
    }
}

@Composable
private fun MagpieOptionRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        NexoSingleLineText(label, modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.body2)
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
