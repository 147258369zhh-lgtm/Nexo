package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator

/** The page scope caps a covered entry at CREATED. Keep loading feedback visible while scrolling. */
@Composable
fun NexoPageLoadingIndicator(
    size: Dp? = null,
    modifier: Modifier = Modifier,
    color: Color = MiuixTheme.colorScheme.primary,
) {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (!state.isAtLeast(Lifecycle.State.STARTED)) return
    if (size == null) InfiniteProgressIndicator(modifier = modifier, color = color)
    else InfiniteProgressIndicator(modifier = modifier, size = size, color = color)
}
