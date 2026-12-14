package io.github.mangi.nexo.ui

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import io.github.mangi.nexo.agent.runtime.AgentRuntimeService
import io.github.mangi.nexo.agent.voice.NexoAssistantOverlayService
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.core.NexoUiPresence
import io.github.mangi.nexo.core.StartupFirstFrame
import io.github.mangi.nexo.core.traceStartup
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.AgentAppRoot
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.app.AgentAppViewModel
import io.github.mangi.nexo.ui.app.PredictiveBackController
import io.github.mangi.nexo.ui.app.installStartupSplash
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

open class MainActivity : ComponentActivity() {
    private val appViewModel by viewModels<AgentAppViewModel>()
    private var launchRequests by mutableStateOf(MainActivityLaunchRequests())
    private var appliedPredictiveBackEnabled = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidAgentLogger.info("Agent UI created: task=$taskId restored=${savedInstanceState != null}")
        var contentReady = false
        installStartupSplash { contentReady }
        enableEdgeToEdge()
        launchRequests = MainActivityLaunchRequests.restore(savedInstanceState, intent)
        // Restore the selected conversation concurrently with appearance, not after first composition.
        val viewModel = appViewModel
        fullyDrawnReporter.addOnReportDrawnListener { StartupFirstFrame.notifyConversationUiReady() }
        val firstFrameReady = { viewModel.state != null }
        lifecycleScope.launch {
            val settings = AppearanceSettingsRepository.settingsFlow()
            val initialAppearance = traceStartup("Nexo/read appearance") { settings.first() }
            appliedPredictiveBackEnabled = initialAppearance.predictiveBackEnabled
            setContent {
                ReportDrawnWhen(firstFrameReady)
                val appearance by settings.collectAsStateWithLifecycle(initialValue = initialAppearance)

                LaunchedEffect(appearance.themeMode) {
                    updateApplicationNightMode(appearance.themeMode)
                }

                LaunchedEffect(appearance.predictiveBackEnabled) {
                    val enabled = appearance.predictiveBackEnabled
                    if (enabled != appliedPredictiveBackEnabled &&
                        PredictiveBackController.apply(applicationInfo, enabled)
                    ) {
                        appliedPredictiveBackEnabled = enabled
                        recreateWithoutTransition()
                    }
                }

                AgentAppTheme(
                    appearance = appearance,
                    applyInterfaceScale = true,
                    onResolvedDarkModeChange = ::updateSystemBars,
                ) {
                    AgentAppRoot(
                        appViewModel = viewModel,
                        assistantConversationKey = launchRequests.assistantConversationKey,
                        requestedConversationId = launchRequests.conversationId,
                        onRequestedConversationOpened = {
                            launchRequests = launchRequests.copy(conversationId = null)
                            intent?.action = null
                        },
                        requestedArchivedConversation = launchRequests.archivedConversation,
                        onArchivedConversationOpened = {
                            launchRequests = launchRequests.copy(archivedConversation = null)
                            intent?.action = null
                        },
                        requestedScheduledTaskId = launchRequests.scheduledTaskId,
                        onScheduledTaskOpened = {
                            launchRequests = launchRequests.copy(scheduledTaskId = null)
                            intent?.action = null
                        },
                        sharedContent = launchRequests.sharedContent,
                        onSharedContentAccepted = {
                            launchRequests = launchRequests.copy(sharedContent = null)
                            intent?.action = null
                        },
                        openSpeechSettings = launchRequests.speechSettings,
                        openTerminal = launchRequests.terminal,
                        openNotebook = launchRequests.notebook,
                        onNotebookOpened = {
                            launchRequests = launchRequests.copy(notebook = false)
                            intent?.action = null
                        },
                        onTerminalOpened = {
                            launchRequests = launchRequests.copy(terminal = false)
                            intent?.action = null
                        },
                        onSpeechSettingsOpened = {
                            launchRequests = launchRequests.copy(speechSettings = false)
                            intent?.action = null
                        },
                        onAssistantConversationOpened = { opened ->
                            launchRequests = launchRequests.copy(assistantConversationKey = null)
                            intent?.action = null
                            if (opened) {
                                NexoAssistantOverlayService.notifyHandoffReady(this@MainActivity)
                            }
                        },
                    )
                }
            }
            contentReady = true
            window.decorView.doOnPreDraw { view ->
                // The splash gate has opened. Notify after this traversal, not during compose.
                view.post { StartupFirstFrame.notifyDrawn() }
            }
        }
    }

    private val startupWindow = Any()
    private val startupTouch = Any()

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> StartupFirstFrame.hold(startupTouch, true)
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> StartupFirstFrame.hold(startupTouch, false)
        }
        return super.dispatchTouchEvent(event)
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) StartupFirstFrame.interaction()
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        StartupFirstFrame.foreground(startupWindow, true)
        NexoUiPresence.setForeground(true)
        AgentRuntimeService.onNexoUiVisibilityChanged()
    }

    override fun onStop() {
        StartupFirstFrame.hold(startupTouch, false)
        StartupFirstFrame.foreground(startupWindow, false)
        if (!isChangingConfigurations) NexoUiPresence.setForeground(false)
        AgentRuntimeService.onNexoUiVisibilityChanged()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val fromLauncher = intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        AndroidAgentLogger.info("Agent UI new intent: task=$taskId launcher=$fromLauncher")
        setIntent(intent)
        launchRequests = launchRequests.accept(intent)
    }

    override fun onDestroy() {
        if (isFinishing) NexoUiPresence.setForeground(false)
        AndroidAgentLogger.info(
            "Agent UI destroyed: task=$taskId changing_configuration=$isChangingConfigurations finishing=$isFinishing",
        )
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        launchRequests.saveTo(outState)
        super.onSaveInstanceState(outState)
    }

    private fun updateApplicationNightMode(themeMode: AppearanceThemeMode) {
        val mode = when (themeMode) {
            AppearanceThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
            AppearanceThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
            // 应用级 AUTO 清除夜间模式覆盖，恢复跟随系统。
            AppearanceThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
        }
        if (lastAppliedNightMode == mode) return
        lastAppliedNightMode = mode
        try {
            getSystemService(UiModeManager::class.java).setApplicationNightMode(mode)
        } catch (failure: RuntimeException) {
            lastAppliedNightMode = null
            throw failure
        }
    }

    private fun updateSystemBars(isDark: Boolean) {
        val style = if (isDark) {
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(
                scrim = android.graphics.Color.TRANSPARENT,
                darkScrim = android.graphics.Color.TRANSPARENT,
            )
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
        window.decorView.post {
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun recreateWithoutTransition() {
        overridePendingTransition(0, 0)
        recreate()
        overridePendingTransition(0, 0)
    }

    companion object {
        private var lastAppliedNightMode: Int? = null
        const val ACTION_OPEN_TERMINAL = NexoUiContract.ACTION_OPEN_TERMINAL
        /** 运行浮层的结果卡片回到本体：App 发起的 run 带会话 ID，直接打开该会话。 */
        const val ACTION_OPEN_CONVERSATION_ID = NexoUiContract.ACTION_OPEN_CONVERSATION_ID
        const val EXTRA_CONVERSATION_ID = NexoUiContract.EXTRA_CONVERSATION_ID
        /** 系统助手等外部入口发起的 run 按来源与会话键归档，回到本体时打开对应的归档会话。 */
        const val ACTION_OPEN_ARCHIVED_CONVERSATION = NexoUiContract.ACTION_OPEN_ARCHIVED_CONVERSATION
        const val EXTRA_HANDOFF_SOURCE = NexoUiContract.EXTRA_HANDOFF_SOURCE
        const val EXTRA_CONVERSATION_KEY = NexoUiContract.EXTRA_CONVERSATION_KEY
        const val ACTION_OPEN_SCHEDULED_TASK_DETAIL = NexoUiContract.ACTION_OPEN_SCHEDULED_TASK_DETAIL
        const val EXTRA_SCHEDULED_TASK_ID = NexoUiContract.EXTRA_SCHEDULED_TASK_ID
    }
}
