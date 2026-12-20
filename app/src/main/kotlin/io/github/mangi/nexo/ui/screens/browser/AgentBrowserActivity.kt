package io.github.mangi.nexo.ui.screens.browser

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.browser.BrowserInteractionPolicy
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.AgentAppTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** WebView 保持在固定窗口内，进出动画由系统合成窗口，避免整页绘制裁剪介入网页渲染。 */
open class AgentBrowserActivity : ComponentActivity() {
    private var interactionController: BrowserInteractionController? = null
    private var downloadObserver: AutoCloseable? = null
    private var browserSession: AgentBrowserSession? = null
    private val initialNavigation = MutableStateFlow<Pair<Long, String>?>(null)
    private var navigationId = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sessionKey = intent.getStringExtra(EXTRA_SESSION_KEY)?.takeIf { it.isNotBlank() }
        if (sessionKey == null) {
            finish()
            return
        }
        enableEdgeToEdge()
        val session = appBrowserSessions.get(sessionKey)
        browserSession = session
        session.ensureDefaultDownloadDir(applicationContext)
        downloadObserver = session.observeUserDownloads { record ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val text = if (record.status.equals("completed", ignoreCase = true)) {
                    "已下载：${record.fileName}"
                } else {
                    "下载失败：${record.fileName}"
                }
                NexoNotice.show(this@AgentBrowserActivity, text, NexoNotice.SHORT)
            }
        }
        interactionController = BrowserInteractionController(this, session).also(session::bindInteractionHost)
        if (savedInstanceState == null) enqueueInitialNavigation(intent)
        lifecycleScope.launch {
            val initialAppearance = AppearanceSettingsRepository.settings()
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow().collectAsStateWithLifecycle(initialValue = initialAppearance)
                AgentAppTheme(
                    appearance = appearance,
                    applyInterfaceScale = true,
                    onResolvedDarkModeChange = { isDark ->
                        val style = if (isDark) {
                            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        } else {
                            SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                        }
                        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                    },
                ) {
                    AgentBrowserScreen(
                        session = session,
                        onBack = ::finish,
                        onScanQr = { interactionController?.showQrOptions() },
                        manualTakeover = intent.getBooleanExtra(EXTRA_MANUAL_TAKEOVER, false),
                    )
                    interactionController?.let { controller ->
                        controller.dialog?.let { prompt ->
                            io.github.zhh_lgtm.nexo.ui.foundation.NexoPromptDialog(prompt) { controller.resolve(prompt, it) }
                        }
                    }
                    val requestedNavigation by initialNavigation.collectAsStateWithLifecycle()
                    LaunchedEffect(requestedNavigation) {
                        requestedNavigation?.let { request ->
                            val (_, url) = request
                            // Consume the launch payload before navigating, so recreation cannot replay it over a form.
                            intent.removeExtra(EXTRA_INITIAL_URL)
                            try {
                                // AndroidView has attached the existing page synchronously before this effect runs.
                                val result = session.loadUrlFromUser(applicationContext, url)
                                if (!JSONObject(result.content).optBoolean("ok", false)) {
                                    NexoNotice.show(this@AgentBrowserActivity, R.string.browser_user_action_failed, NexoNotice.SHORT)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                AndroidAgentLogger.warn("Browser initial navigation failed: type=${failure.safeLogType()}")
                                NexoNotice.show(this@AgentBrowserActivity, R.string.browser_user_action_failed, NexoNotice.SHORT)
                            } finally {
                                initialNavigation.compareAndSet(request, null)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra(EXTRA_SESSION_KEY) != this.intent.getStringExtra(EXTRA_SESSION_KEY)) {
            startActivity(Intent(intent).apply {
                flags = flags and Intent.FLAG_ACTIVITY_SINGLE_TOP.inv() and Intent.FLAG_ACTIVITY_CLEAR_TOP.inv()
            })
            finish()
            return
        }
        setIntent(intent)
        enqueueInitialNavigation(intent)
    }

    private fun enqueueInitialNavigation(intent: Intent) {
        val url = intent.getStringExtra(EXTRA_INITIAL_URL)?.let(BrowserInteractionPolicy::confirmedQrWebAddress) ?: return
        initialNavigation.value = ++navigationId to url
    }

    override fun onStart() {
        interactionController?.setForeground(true)
        super.onStart()
    }

    override fun onStop() {
        interactionController?.setForeground(false)
        super.onStop()
    }

    override fun onDestroy() {
        downloadObserver?.close()
        downloadObserver = null
        interactionController?.let { controller ->
            controller.cancelPageRequests()
            browserSession?.unbindInteractionHost(controller)
        }
        interactionController = null
        browserSession = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_SESSION_KEY = "io.github.mangi.nexo.extra.BROWSER_SESSION_KEY"
        private const val EXTRA_INITIAL_URL = "io.github.mangi.nexo.extra.BROWSER_INITIAL_URL"
        private const val EXTRA_MANUAL_TAKEOVER = "io.github.mangi.nexo.extra.BROWSER_MANUAL_TAKEOVER"

        fun createIntent(context: Context, sessionKey: String, initialUrl: String? = null, takeover: Boolean = false): Intent {
            require(sessionKey.isNotBlank())
            return Intent(context, io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity::class.java).putExtra(EXTRA_SESSION_KEY, sessionKey).apply {
                initialUrl?.let(BrowserInteractionPolicy::confirmedQrWebAddress)?.let { putExtra(EXTRA_INITIAL_URL, it) }
                putExtra(EXTRA_MANUAL_TAKEOVER, takeover)
            }
        }
    }
}
