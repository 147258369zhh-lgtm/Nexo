package io.github.zhh_lgtm.nexo.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Track user intent separately from a transient gap caused by asynchronous text layout. */
@Composable
fun BoxScope.TerminalFollowTail(state: LazyListState, session: Any?) {
    var following by remember(session) { mutableStateOf(true) }
    val dragging by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(state, session, dragging) {
        if (dragging) following = false
        else snapshotFlow { !state.isScrollInProgress && !state.canScrollForward }.collect {
            if (it) following = true
        }
    }
    LaunchedEffect(state, session, following, dragging) {
        if (!following || dragging) return@LaunchedEffect
        snapshotFlow {
            val info = state.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            listOf(info.totalItemsCount, info.viewportEndOffset, last?.index, last?.size, last?.offset)
        }.distinctUntilChanged().collect {
            val info = state.layoutInfo
            if (!state.isScrollInProgress && state.canScrollForward && info.totalItemsCount > 0) {
                if (info.visibleItemsInfo.lastOrNull()?.index != info.totalItemsCount - 1)
                    state.scrollToItem(info.totalItemsCount - 1)
                // A single command can be taller than the whole viewport.
                val updated = state.layoutInfo
                val tail = updated.visibleItemsInfo.lastOrNull() ?: return@collect
                val remaining = tail.offset + tail.size + updated.afterContentPadding - updated.viewportEndOffset
                if (remaining > 0) state.scrollBy(remaining.toFloat())
            }
        }
    }
    if (!following && !dragging && state.canScrollForward) {
        val colors = MiuixTheme.colorScheme
        Text("↓  回到底部", style = MiuixTheme.textStyles.footnote1, color = colors.primary,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                .clip(CircleShape).background(colors.surfaceContainer)
                .clickable { following = true }.padding(horizontal = 18.dp, vertical = 12.dp))
    }
}
