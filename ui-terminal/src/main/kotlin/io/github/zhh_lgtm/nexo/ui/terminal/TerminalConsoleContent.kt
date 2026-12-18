package io.github.zhh_lgtm.nexo.ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.application.api.TerminalFrame
import io.github.zhh_lgtm.nexo.application.api.TerminalKey
import io.github.zhh_lgtm.nexo.application.api.TerminalModifiers
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
data class TerminalConsoleGridState(
    val frame: TerminalFrame,
    val hasSession: Boolean,
    val connected: Boolean,
    val exited: Boolean,
    val failMessage: String?,
)

/** PTY presentation. The host owns the session and carries out these text, key, paste and resize actions. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalConsoleContent(
    state: TerminalConsoleGridState,
    fontFamily: FontFamily,
    keyLabels: TerminalKeyLabels,
    characterWidth: (Int) -> Int,
    onGridSize: (columns: Int, rows: Int) -> Unit,
    onText: (String, TerminalModifiers) -> Unit,
    onKey: (TerminalKey, TerminalModifiers) -> Unit,
    onPaste: () -> Unit,
    toolbar: @Composable () -> Unit,
    placeholder: @Composable (String?, Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    var composing by remember { mutableStateOf("") }
    val modifierKeys = remember { ConsoleModifierKeys() }
    val keyboard = remember { ConsoleKeyboardController() }
    val keyboardVisible = WindowInsets.isImeVisible
    val currentOnText by rememberUpdatedState(onText)
    val currentOnKey by rememberUpdatedState(onKey)
    val inputSink = remember(modifierKeys) {
        object : ConsoleInputSink {
            override fun onText(text: String, modifiers: TerminalModifiers) {
                currentOnText(text, modifierKeys.consume(modifiers))
            }

            override fun onKey(key: TerminalKey, modifiers: TerminalModifiers) {
                currentOnKey(key, modifierKeys.consume(modifiers))
            }

            override fun onComposingChange(text: String) {
                composing = text
            }
        }
    }
    LaunchedEffect(keyboard) { keyboard.show() }

    Column(modifier.imePadding().navigationBarsPadding()) {
        toolbar()
        ConsoleGrid(
            state = state,
            composing = composing,
            onGridSize = onGridSize,
            fontFamily = fontFamily,
            characterWidth = characterWidth,
            placeholder = placeholder,
            modifier = Modifier
                .weight(1f)
                .consoleTextInput(inputSink, keyboard)
                .pointerInput(keyboard) { detectTapGestures { keyboard.show() } },
        )
        NexoHairlineDivider()
        ConsoleKeyBar(
            modifierKeys = modifierKeys,
            fontFamily = fontFamily,
            labels = keyLabels,
            keyboardVisible = keyboardVisible,
            onKey = { inputSink.onKey(it, TerminalModifiers.NONE) },
            onText = { inputSink.onText(it, TerminalModifiers.NONE) },
            onPaste = onPaste,
            onToggleKeyboard = { if (keyboardVisible) keyboard.hide() else keyboard.show() },
        )
    }
}

private val GRID_HORIZONTAL_PADDING = 8.dp

/** 软键盘动画期间网格高度逐帧变化；停稳后再同步尺寸，避免程序被连续的 SIGWINCH 反复重绘。 */
private const val RESIZE_SETTLE_MS = 120L

@Composable
private fun ConsoleGrid(
    state: TerminalConsoleGridState,
    composing: String,
    onGridSize: (cols: Int, rows: Int) -> Unit,
    fontFamily: FontFamily,
    characterWidth: (Int) -> Int,
    placeholder: @Composable (String?, Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val cellStyle = MiuixTheme.textStyles.footnote1.copy(fontFamily = fontFamily)
    val glyphs = remember(textMeasurer, cellStyle) { ConsoleGlyphCache(textMeasurer, cellStyle) }
    val metrics = remember(glyphs) { glyphs.metrics() }
    val colors = MiuixTheme.colorScheme
    val palette = remember(colors.onSurface, colors.surface, colors.primary) {
        ConsolePalette(
            foreground = colors.onSurface,
            background = colors.surface,
            composing = colors.primary,
        )
    }
    val currentOnGridSize by rememberUpdatedState(onGridSize)
    val hasSession by rememberUpdatedState(state.hasSession)

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val cols = with(density) { ((maxWidth - GRID_HORIZONTAL_PADDING * 2).toPx() / metrics.width).toInt() }
        val rows = with(density) { (maxHeight.toPx() / metrics.height).toInt() }
        LaunchedEffect(cols, rows) {
            if (cols <= 0 || rows <= 0) return@LaunchedEffect
            if (hasSession) delay(RESIZE_SETTLE_MS)
            currentOnGridSize(cols, rows)
        }

        val frame = state.frame
        val listState = rememberLazyListState()
        val cursorLineIndex = frame.lines.size - frame.screenRows + frame.cursorRow
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = GRID_HORIZONTAL_PADDING),
        ) {
            itemsIndexed(
                items = frame.lines,
                key = { _, line -> "${frame.sessionId}:${line.id}" },
                contentType = { _, _ -> "console-line" },
            ) { index, line ->
                val onCursorLine = state.connected && index == cursorLineIndex
                ConsoleGridLine(
                    line = line,
                    cursorCol = if (onCursorLine && frame.cursorVisible) frame.cursorCol else null,
                    composing = if (onCursorLine) composing else "",
                    composingCol = frame.cursorCol,
                    characterWidth = characterWidth,
                    palette = palette,
                    metrics = metrics,
                    glyphs = glyphs,
                )
            }
        }

        TerminalFollowTail(listState, frame.sessionId)
        if (state.exited || state.failMessage != null) {
            placeholder(state.failMessage, Modifier.background(colors.surface))
        }
    }
}
