package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Scaffold

/** Measures the complete stack, including wrapped controls, workflow and input method insets. */
@Composable
fun ConversationScaffold(
    modifier: Modifier,
    bottomBar: @Composable () -> Unit,
    content: @Composable (bottomInset: Dp) -> Unit,
) {
    var barHeightPx by remember { mutableIntStateOf(0) }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0.dp, 0.dp, 0.dp, 0.dp),
        bottomBar = {
            Box(Modifier.fillMaxWidth().onSizeChanged { barHeightPx = it.height }) { bottomBar() }
        },
    ) { padding ->
        val measured = with(LocalDensity.current) { barHeightPx.toDp() }
        content(maxOf(measured, padding.calculateBottomPadding()))
    }
}
