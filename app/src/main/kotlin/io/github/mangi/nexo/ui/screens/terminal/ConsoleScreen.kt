package io.github.mangi.nexo.ui.screens.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.nexo.R
import io.github.zhh_lgtm.nexo.workspace.terminal.terminalCharWidth
import io.github.mangi.nexo.ui.app.ConsoleStore
import io.github.mangi.nexo.ui.app.UserTerminalStore
import io.github.mangi.nexo.ui.components.NexoMonospace
import io.github.mangi.nexo.ui.components.nexoPageAtmosphere
import io.github.zhh_lgtm.nexo.ui.terminal.TerminalConsoleContent
import io.github.zhh_lgtm.nexo.ui.terminal.TerminalConsoleGridState
import io.github.zhh_lgtm.nexo.ui.terminal.TerminalKeyLabels
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 终端入口：PTY 可用时默认进入交互式控制台，块式终端作为“跑一条命令看结果”的简洁模式。 */
@Composable
internal fun TerminalEntryScreen(
    terminalStore: UserTerminalStore,
    consoleStore: ConsoleStore,
    onOpenEnvironment: () -> Unit,
    isVisible: Boolean = true,
) {
    val consoleState by consoleStore.uiState.collectAsStateWithLifecycle()
    var consoleMode by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        terminalStore.refreshLinuxReady()
        consoleStore.refreshLinuxEnvironment()
        consoleStore.probePtySupport()
    }
    when {
        // 探测只检查随包组件，结果几乎立即返回；期间留白，避免先闪出块式终端再切换。
        consoleState.ptySupported == null -> Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MiuixTheme.colorScheme.surface),
        )
        consoleMode && consoleState.ptySupported == true -> ConsoleScreen(
            store = consoleStore,
            terminalStore = terminalStore,
            onExitConsole = { consoleMode = false },
            onOpenEnvironment = onOpenEnvironment,
            isVisible = isVisible,
        )
        else -> UserTerminalScreen(
            store = terminalStore,
            onOpenEnvironment = onOpenEnvironment,
            onOpenConsole = if (consoleState.ptySupported == true) {
                { consoleMode = true }
            } else {
                null
            },
        )
    }
}

/**
 * 控制台：PTY 全屏视图，面向 TUI 与交互式 CLI。
 * 网格区域本身是输入目标，输入法与硬件键盘的输入直接编码为终端字节；键条补齐软键盘没有的按键。
 */
@Composable
internal fun ConsoleScreen(
    store: ConsoleStore,
    terminalStore: UserTerminalStore,
    onExitConsole: () -> Unit,
    onOpenEnvironment: () -> Unit,
    isVisible: Boolean = true,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(store, lifecycleOwner, isVisible) {
        fun updateVisibility() {
            store.setRenderingEnabled(isVisible && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        val observer = LifecycleEventObserver { _, _ -> updateVisibility() }
        lifecycleOwner.lifecycle.addObserver(observer)
        updateVisibility()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            store.setRenderingEnabled(false)
        }
    }
    val state by store.uiState.collectAsStateWithLifecycle()
    val terminalState by terminalStore.uiState.collectAsStateWithLifecycle()
    var showTasks by remember { mutableStateOf(false) }
    var showSessions by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val themeForeground = MiuixTheme.colorScheme.onSurface
    val themeBackground = MiuixTheme.colorScheme.surface
    LaunchedEffect(themeForeground, themeBackground) {
        store.setThemeColors(themeForeground.toArgb().toLong() and 0xFFFFFFFFL, themeBackground.toArgb().toLong() and 0xFFFFFFFFL)
    }

    TerminalConsoleContent(
        state = TerminalConsoleGridState(
            frame = state.frame,
            hasSession = state.activeSessionId != null,
            connected = state.connected,
            exited = state.exited,
            failMessage = state.failMessage,
        ),
        fontFamily = NexoMonospace,
        keyLabels = TerminalKeyLabels(
            left = stringResource(R.string.terminal_key_left),
            up = stringResource(R.string.terminal_key_up),
            down = stringResource(R.string.terminal_key_down),
            right = stringResource(R.string.terminal_key_right),
            enter = stringResource(R.string.terminal_key_enter),
            paste = stringResource(R.string.terminal_key_paste),
            showKeyboard = stringResource(R.string.terminal_keyboard_show),
            hideKeyboard = stringResource(R.string.terminal_keyboard_hide),
        ),
        characterWidth = ::terminalCharWidth,
        onGridSize = { cols, rows -> store.open(state.environment, cols, rows) },
        onText = store::sendText,
        onKey = store::sendKey,
        onPaste = {
            scope.launch {
                val clip = clipboard.getClipEntry()?.clipData ?: return@launch
                val text = (0 until clip.itemCount)
                    .joinToString("") { clip.getItemAt(it).coerceToText(context) }
                if (text.isNotEmpty()) store.paste(text)
            }
        },
        toolbar = {
            TerminalToolbar(
                environment = state.environment,
                linuxEnvironment = state.linuxEnvironment,
                onSwitchEnvironment = store::switchEnvironment,
                sessionCount = state.sessions.size,
                daemonRunning = terminalState.daemonTasks.any { it.running },
                onOpenSessions = { showSessions = true },
                onOpenTasks = {
                    terminalStore.refreshDaemonTasks()
                    showTasks = true
                },
                modeTarget = TerminalModeTarget.BLOCKS,
                onSwitchMode = onExitConsole,
            )
        },
        placeholder = { failMessage, modifier ->
            TerminalPlaceholder(
                icon = Icons.Rounded.Terminal,
                message = failMessage ?: stringResource(R.string.terminal_session_closed),
                actionText = stringResource(R.string.terminal_reconnect),
                onAction = store::reconnect,
                secondaryActionText = failMessage?.let { stringResource(R.string.terminal_open_environment) },
                onSecondaryAction = onOpenEnvironment,
                modifier = modifier,
            )
        },
        modifier = Modifier.fillMaxSize().nexoPageAtmosphere(),
    )

    if (showTasks) {
        DaemonTasksDialog(
            tasks = terminalState.daemonTasks,
            onDismiss = { showTasks = false },
            onStop = terminalStore::stopDaemonTask,
            onLoadLogs = terminalStore::daemonLogs,
        )
    }

    if (showSessions) {
        SessionListDialog(
            rows = state.sessions.map { session ->
                SessionDialogRow(
                    id = session.id,
                    environment = session.environment,
                    subtitle = "",
                    active = session.id == state.activeSessionId,
                    running = !session.exited,
                    alive = !session.exited,
                )
            },
            onDismiss = { showSessions = false },
            onSelect = store::switchSession,
            onRestart = store::restartSession,
            onClose = store::closeSession,
            onNew = store::newSession,
        )
    }
}
