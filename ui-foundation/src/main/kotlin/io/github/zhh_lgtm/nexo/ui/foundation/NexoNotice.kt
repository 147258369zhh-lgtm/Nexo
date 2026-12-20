package io.github.zhh_lgtm.nexo.ui.foundation

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Adds the same focused notice surface above legacy View content without consuming touch. */
fun android.app.Activity.attachNexoNotices() {
    val host = androidx.compose.ui.platform.ComposeView(this)
    host.setContent {
        NexoTheme(io.github.zhh_lgtm.nexo.application.api.AppearanceSettings(), false,
            resolveFontFamily = { androidx.compose.ui.text.font.FontFamily.Default }) {
            NexoNoticeHost()
        }
    }
    addContentView(host, android.view.ViewGroup.LayoutParams(-1, -1))
}

/** Separate the public overlay from private messages in focused windows. */
object NexoNotice {
    const val SHORT = 0
    const val LONG = 1
    internal class Entry(val text: String, val until: Long)
    internal val current = MutableStateFlow<Entry?>(null)
    internal val overlay = MutableStateFlow<Entry?>(null)
    val latestText: String? get() = current.value?.takeIf { it.until > SystemClock.elapsedRealtime() }?.text

    fun show(context: Context, message: Int, duration: Int = 0) =
        show(context, context.getText(message), duration)

    fun show(context: Context, message: CharSequence?, duration: Int = 0) =
        post(current, context, message, duration)

    fun showOverlay(context: Context, message: String) = post(overlay, context, message, SHORT)

    private fun post(target: MutableStateFlow<Entry?>, context: Context, message: CharSequence?, duration: Int) {
        val text = message?.toString()?.takeIf(String::isNotBlank) ?: return
        val manager = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        val timeout = if (duration == LONG) 3500 else 2200
        val millis = manager?.getRecommendedTimeoutMillis(timeout,
            android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT) ?: timeout
        val notice = Entry(text, SystemClock.elapsedRealtime() + millis)
        target.value = notice
        // Expire even when no window is currently composed.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            target.compareAndSet(notice, null)
        }, millis.toLong())
    }
}

@Composable
fun NexoNoticeHost(overlay: Boolean = false) {
    val target = if (overlay) NexoNotice.overlay else NexoNotice.current
    val entry by target.collectAsState()
    val notice = entry ?: return
    val remaining = notice.until - SystemClock.elapsedRealtime()
    LaunchedEffect(notice) {
        delay(remaining.coerceAtLeast(0))
        target.compareAndSet(notice, null)
    }
    if (remaining <= 0 || (!overlay && !LocalWindowInfo.current.isWindowFocused)) return
    val tokens = LocalNexoThemeTokens.current
    val shape = RoundedCornerShape(tokens.radius.card)
    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(18.dp), Alignment.BottomCenter) {
        Text(
            notice.text,
            Modifier.widthIn(max = 460.dp).padding(bottom = 42.dp)
                .background(if (tokens.isGlass) tokens.surface.overlay else tokens.surface.cardElevated, shape)
                .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, shape)
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            color = tokens.onSurface, style = MiuixTheme.textStyles.body2,
        )
    }
}
