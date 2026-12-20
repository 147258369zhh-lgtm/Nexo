package io.github.zhh_lgtm.nexo.ui.providers

import android.webkit.WebView
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.zhh_lgtm.nexo.ui.foundation.LocalAppearanceSettings
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoActionButton
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenCardSurface
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonCornerRadius
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class CookieLoginHeader(
    val title: String,
    val status: String,
    val connector: Boolean,
    val desktop: Boolean,
    val saving: Boolean,
    val progress: Int,
)

@Composable
fun CookieLoginPanel(
    state: CookieLoginHeader,
    browser: WebView,
    popup: WebView?,
    onClose: () -> Unit,
    onSwitchAgent: () -> Unit,
    onSwitchAccount: () -> Unit,
    onExternal: () -> Unit,
    onSave: () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).safeDrawingPadding().imePadding()) {
        CookieLoginToolbar(state, popup != null, onClose, onSwitchAgent, onSwitchAccount, onExternal, onSave)
        // Keep the opener attached while an SSO child is using window.opener.
        Box(Modifier.fillMaxWidth().weight(1f)) {
            AndroidView(factory = { browser }, modifier = Modifier.fillMaxSize())
            if (popup != null) key(popup) {
                AndroidView(factory = { popup }, modifier = Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background))
            }
        }
    }
}

@Composable
fun CookieLoginToolbar(
    state: CookieLoginHeader,
    popup: Boolean,
    onClose: () -> Unit,
    onSwitchAgent: () -> Unit,
    onSwitchAccount: () -> Unit,
    onExternal: () -> Unit,
    onSave: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                NexoSingleLineText(state.title, style = MiuixTheme.textStyles.body1, color = colors.onSurface)
                NexoSingleLineText(if (popup) "授权窗口" else state.status,
                    style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
            }
            LoginAction(if (popup) "返回" else "关闭", !state.saving, onClose)
        }
        if (!popup) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LoginAction(if (state.desktop) "桌面版" else "移动版", !state.saving, onSwitchAgent, Modifier.weight(1f))
            if (state.connector) {
                LoginAction(if (state.saving) "保存中…" else "完成并保存凭证", !state.saving, onSave,
                    Modifier.weight(2f), primary = true)
            } else {
                LoginAction("换号", true, onSwitchAccount, Modifier.weight(1f))
                LoginAction("浏览器", true, onExternal, Modifier.weight(1f))
            }
        }
    }
    if (state.progress in 1..99 && !popup) {
        Box(Modifier.fillMaxWidth(state.progress / 100f).height(2.dp).background(colors.primary))
    }
}

@Composable
private fun LoginAction(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
) {
    val colors = MiuixTheme.colorScheme
    val radius = resolveNexoButtonCornerRadius(13.dp, LocalNexoDesignTokens.current.cornerRadiusScale,
        LocalAppearanceSettings.current.buttonCornerScale)
    NexoActionButton(
        onClick = onClick,
        modifier = modifier.alpha(if (enabled) 1f else 0.5f),
        surface = if (primary) Modifier.background(colors.primary, RoundedCornerShape(radius))
            else Modifier.nexoTokenCardSurface(radius),
        enabled = enabled,
        minWidth = 48.dp,
        minHeight = 32.dp,
        insideMargin = PaddingValues(horizontal = 8.dp),
        interactionSource = remember { MutableInteractionSource() },
        indication = LocalIndication.current,
    ) {
        NexoSingleLineText(text, style = MiuixTheme.textStyles.footnote1,
            color = if (primary) colors.onPrimary else colors.onSurface)
    }
}
