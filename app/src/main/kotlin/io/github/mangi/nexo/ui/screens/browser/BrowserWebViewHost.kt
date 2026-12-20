package io.github.mangi.nexo.ui.screens.browser

import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun BrowserWebViewHost(
    session: AgentBrowserSession,
    onTouchWebView: () -> Unit = {},
    modifier: Modifier = Modifier,
    manualTakeover: Boolean = false,
) {
    val backgroundColor = MiuixTheme.colorScheme.surface.toArgb()
    val currentOnTouch by rememberUpdatedState(onTouchWebView)
    AndroidView(
        factory = { context ->
            object : FrameLayout(context) {
                override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean {
                    if (ev?.actionMasked == MotionEvent.ACTION_DOWN) currentOnTouch()
                    return super.onInterceptTouchEvent(ev)
                }
            }.apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(backgroundColor)
                session.attachTo(this, context, manualTakeover)
            }
        },
        onRelease = { container -> session.detachFrom(container) },
        update = { view -> view.setBackgroundColor(backgroundColor) },
        modifier = modifier.fillMaxWidth(),
    )
}
