package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zhh_lgtm.nexo.ui.foundation.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class ArtifactSelection(val ids: List<String>, val active: String, val select: (String) -> Unit)

@Composable
fun ArtifactCanvas(
    title: String,
    dismiss: () -> Unit,
    selection: ArtifactSelection? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    ReportNexoMotionBlock(true)
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        NexoMotionHost {
            ArtifactCanvasSurface(title, dismiss, selection, actions, content)
        }
    }
}

/** Also hosted directly in the separate, transparent artwork activity for WebView isolation. */
@Composable
fun ArtifactCanvasSurface(
    title: String,
    dismiss: () -> Unit,
    selection: ArtifactSelection? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val tokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(if (expanded) 0.dp else tokens.radius.sheet)
    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
        Box(Modifier.matchParentSize().clickable(interactionSource = null, indication = null, onClick = dismiss))
        Column(Modifier.fillMaxWidth().fillMaxHeight(if (expanded) 1f else .58f)
            .clip(shape).background(if (tokens.isGlass) tokens.surface.overlay else tokens.surface.cardElevated)
            .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, shape).padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                NexoSingleLineText(title, Modifier.weight(1f), style = MiuixTheme.textStyles.body1, color = colors.onSurface)
                CanvasAction(if (expanded) "半屏" else "全屏", false) { expanded = !expanded }
                CanvasAction("关闭", false, dismiss)
            }
            if (selection != null && selection.ids.size > 1) {
                val index = selection.ids.indexOf(selection.active).coerceAtLeast(0)
                val state = rememberLazyListState(initialFirstVisibleItemIndex = index)
                LaunchedEffect(index) { state.animateScrollToItem(index) }
                LazyRow(state = state) {
                    items(selection.ids.size, key = { selection.ids[it] }) { i ->
                        CanvasAction("v${i + 1}", index == i) { selection.select(selection.ids[i]) }
                    }
                }
            }
            if (actions != null) Row(Modifier.horizontalScroll(rememberScrollState()), content = actions)
            Column(Modifier.weight(1f).fillMaxWidth(), content = content)
        }
        NexoNoticeHost()
    }
}

@Composable
private fun CanvasAction(text: String, active: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Box(Modifier.defaultMinSize(48.dp, 48.dp).semantics { selected = active }
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center) {
        NexoSingleLineText(text, style = MiuixTheme.textStyles.footnote1,
            color = if (active) colors.primary else colors.onSurface)
    }
}
