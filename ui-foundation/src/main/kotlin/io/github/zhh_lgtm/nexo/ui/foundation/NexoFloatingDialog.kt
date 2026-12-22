package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.animation.core.animate
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

enum class NexoDialogKind { Question, Approval, Confirm, ModelPicker, Briefing }

internal class DialogDrag : NestedScrollConnection {
    var offset by mutableFloatStateOf(0f)
        private set
    var release: () -> Unit = {}
    fun move(delta: Float): Float {
        val old = offset
        offset = (old + delta).coerceAtLeast(0f)
        return offset - old
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (source == NestedScrollSource.UserInput && offset > 0 && available.y < 0)
            Offset(0f, move(available.y)) else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (source == NestedScrollSource.UserInput && available.y > 0)
            Offset(0f, move(available.y)) else Offset.Zero

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (offset == 0f) return Velocity.Zero
        release()
        return Velocity(0f, available.y)
    }
}

@Composable
private fun Modifier.dialogDrag(onDismissRequest: () -> Unit): Modifier {
    val threshold = with(LocalDensity.current) { 84.dp.toPx() }
    val scope = rememberCoroutineScope()
    val drag = remember { DialogDrag() }
    var rebound by remember { mutableStateOf<Job?>(null) }
    val dismiss by rememberUpdatedState(onDismissRequest)
    SideEffect {
        drag.release = {
            rebound?.cancel()
            if (drag.offset >= threshold) dismiss()
            rebound = scope.launch {
                animate(drag.offset, 0f) { value, _ -> drag.move(value - drag.offset) }
            }
        }
    }
    return offset { IntOffset(0, drag.offset.roundToInt()) }
        .nestedScroll(drag)
        .draggable(
            state = rememberDraggableState { drag.move(it) },
            orientation = Orientation.Vertical,
            onDragStarted = { rebound?.cancel() },
            onDragStopped = { drag.release() },
        )
}

@Composable
fun NexoFloatingDialog(
    onDismissRequest: () -> Unit,
    kind: NexoDialogKind = NexoDialogKind.Confirm,
    cornerRadius: Dp? = null,
    contentPadding: Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    ReportNexoMotionBlock(true)
    Dialog(onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        ApplyDialogWindowGlassBlur()
        CompositionLocalProvider(LocalNexoBackdrop provides null) {
            NexoMotionHost {
                val tokens = LocalNexoThemeTokens.current
                val large = kind == NexoDialogKind.Briefing
                Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.Center) {
                    Box(Modifier.matchParentSize().clickable(interactionSource = null, indication = null, onClick = onDismissRequest))
                    val extent = when (kind) {
                        NexoDialogKind.Briefing -> Modifier.widthIn(max = 560.dp).fillMaxWidth(.92f).fillMaxHeight(.76f)
                        NexoDialogKind.Question -> if (contentPadding == null) Modifier.widthIn(max = 590.dp).fillMaxWidth(.95f)
                            else Modifier.padding(horizontal = 13.dp).widthIn(max = 590.dp).fillMaxWidth()
                        NexoDialogKind.Confirm -> if (contentPadding == null) Modifier.widthIn(max = 420.dp).fillMaxWidth(.95f)
                            else Modifier.padding(horizontal = 13.dp).widthIn(max = 420.dp).fillMaxWidth()
                        else -> Modifier.widthIn(max = 590.dp).fillMaxWidth(.95f)
                    }
                    NexoFrostedSurface(
                        cornerRadius = cornerRadius ?: tokens.radius.sheet,
                        modifier = Modifier.padding(vertical = if (large) 16.dp else 8.dp).then(extent)
                            .dialogDrag(onDismissRequest),
                    ) {
                        Column(Modifier.padding(horizontal = contentPadding ?: 14.dp, vertical = contentPadding ?: 12.dp), content = content)
                    }
                    NexoNoticeHost()
                }
            }
        }
    }
}

class NexoPrompt(
    val title: String,
    val options: List<String>,
    val cancelLabel: String,
    val message: String? = null,
    val cancel: () -> Unit = {},
    val select: (Int) -> Unit,
)

@Composable
fun NexoPromptDialog(prompt: NexoPrompt, resolve: (Int?) -> Unit) {
    NexoFloatingDialog(onDismissRequest = { resolve(null) }) {
        val colors = MiuixTheme.colorScheme
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(prompt.title, style = MiuixTheme.textStyles.title3, color = colors.onSurface)
            prompt.message?.let { Text(it, Modifier.padding(vertical = 10.dp), color = colors.onSurface) }
            (prompt.options + prompt.cancelLabel).forEachIndexed { index, label ->
                val choice = index.takeIf { it < prompt.options.size }
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { resolve(choice) }, contentAlignment = Alignment.Center) {
                    Text(label, color = if (choice != null) colors.primary else colors.onSurfaceVariantSummary)
                }
            }
        }
    }
}
