package io.github.mangi.nexo.ui.pages.providers

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.mangi.nexo.agent.browser.CookieLoginBrowser
import io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.MagpieLoginLifecyclePolicy
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.providers.CookieLoginHeader
import io.github.zhh_lgtm.nexo.ui.providers.CookieLoginPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Hosts the shared login panel and returns the existing caller-specific result contract. */
class CookieLoginActivity : ComponentActivity() {
    private var browser: CookieLoginBrowser? = null
    private var popup by mutableStateOf<WebView?>(null)
    private var pageLoadPercent by mutableIntStateOf(0)
    private var status by mutableStateOf("正在等待网页授权…")
    private var desktop by mutableStateOf(false)
    private var saving by mutableStateOf(false)
    private var finished = false
    private var loginSessionId = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val connector = intent.hasExtra(EXTRA_INITIAL_URL)
        loginSessionId = if (connector) "" else extra(EXTRA_SESSION_ID)
        val raw = extra(if (connector) EXTRA_INITIAL_URL else EXTRA_URL)
        val url = if (connector && raw.isNotBlank() && "://" !in raw) "https://$raw" else raw
        val host = CredentialVaultRepository.normalizeHost(extra(EXTRA_TARGET_HOST).ifBlank { url })
        val invalidAccount = if (connector) host.isBlank() else loginSessionId.isBlank()
        if (!CookieLoginBrowser.isAllowedUrl(url) || invalidAccount) {
            finishWithError("登录链接无效")
            return
        }
        val entryId = extra(EXTRA_VAULT_ENTRY_ID)
        val title = if (connector) extra(EXTRA_LABEL).ifBlank { host } else extra(EXTRA_TITLE).ifBlank { "账号授权登录" }
        desktop = intent.getBooleanExtra(EXTRA_USE_DESKTOP_UA, false)
        if (connector) status = "仅保存 $host 的登录凭证"
        val session = try {
            CookieLoginBrowser(
                activity = this,
                accountId = if (connector) "connector:" + entryId.ifBlank { host } else "magpie:$loginSessionId",
                initialUrl = url,
                desktop = desktop,
                onPopup = { popup = it },
                onProgress = { pageLoadPercent = it },
                onStatus = { status = it },
                onNotice = ::notice,
                onLoopback = if (connector) null else ::submitLoopbackCallback,
            )
        } catch (_: IllegalStateException) {
            finishWithError("当前 WebView 不支持账号隔离，请更新系统 WebView 后重试")
            return
        }
        browser = session
        lifecycleScope.launch {
            val initial = AppearanceSettingsRepository.settings()
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow().collectAsStateWithLifecycle(initialValue = initial)
                AgentAppTheme(appearance, applyInterfaceScale = true) {
                    CookieLoginPanel(
                        state = CookieLoginHeader(title, status, connector, desktop, saving, pageLoadPercent),
                        browser = session.view,
                        popup = popup,
                        onClose = { if (popup == null) finishCancelled() else session.dismissPopup() },
                        onSwitchAgent = {
                            desktop = !desktop
                            session.switchAgent(desktop)
                        },
                        onSwitchAccount = { session.load(clear = true) },
                        onExternal = {
                            val external = session.view.url?.takeIf { it.startsWith("https://") } ?: url
                            openProviderAccountLink(this@CookieLoginActivity, external)?.let(::notice)
                        },
                        onSave = { if (connector) captureAndSave(session, entryId, host, title) },
                    )
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    saving -> return
                    popup != null -> session.dismissPopup()
                    session.view.canGoBack() -> session.view.goBack()
                    else -> finishCancelled()
                }
            }
        })
        if (!connector) observeLogin(loginSessionId)
        session.load(clear = intent.getBooleanExtra(EXTRA_CLEAR_COOKIES, false))
    }

    private fun extra(key: String) = intent.getStringExtra(key).orEmpty().trim()

    private fun notice(message: String) {
        NexoNotice.show(this, message, NexoNotice.SHORT)
    }

    private fun observeLogin(sessionId: String) = lifecycleScope.launch {
        while (!finished) {
            delay(1_200)
            val state = try {
                EmbeddedMagpieDaemon.pollSignIn(sessionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "暂时无法查询授权状态，正在重试…"
                continue
            }
            if (!MagpieLoginLifecyclePolicy.matchesPollResult(loginSessionId, sessionId, state.id)) {
                finishWithError("授权会话已更换，请重新登录")
                return@launch
            }
            when (state.state) {
                "done" -> finishSuccess(state.user, state.agent)
                "failed" -> finishWithError(state.error.ifBlank { "登录未完成" })
                "canceled" -> finishCancelled()
            }
        }
    }

    private fun submitLoopbackCallback(rawUrl: String) {
        status = "收到登录回调，正在校验凭据…"
        lifecycleScope.launch {
            try {
                EmbeddedMagpieDaemon.submitSignInCallback(loginSessionId, rawUrl)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "回调处理失败，请重试"
            }
        }
    }

    private fun captureAndSave(session: CookieLoginBrowser, entryId: String, host: String, label: String) {
        if (saving || finished) return
        saving = true
        session.capture(host, onFailure = ::saveFailed) { origin, headers, tokens ->
            val cookies = CredentialVaultRepository.mergeCookieStrings(*headers)
            if (cookies.isBlank() && tokens.isEmpty()) {
                saveFailed("尚未检测到登录 Cookie 或令牌，请先完成登录再保存")
                return@capture
            }
            lifecycleScope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        CredentialVaultRepository(applicationContext).saveWebSession(
                            entryId, label, host, origin, cookies, tokens,
                        )
                    }
                    finishSuccess(saved.id, saved.host, saved.label, saved.cookieCount, saved.originUrl)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    saveFailed("保存凭证失败，请确认目标网站后重试")
                }
            }
        }
    }

    private fun saveFailed(message: String) {
        saving = false
        notice(message)
    }

    private fun finishSuccess(user: String, agent: String) {
        if (finished) return
        finished = true
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_RESULT_SESSION_ID, loginSessionId)
                .putExtra(EXTRA_RESULT_USER, user)
                .putExtra(EXTRA_RESULT_AGENT, agent),
        )
        finish()
    }

    private fun finishSuccess(
        entryId: String,
        host: String,
        savedLabel: String,
        cookieCount: Int,
        finalUrl: String,
    ) {
        if (finished) return
        finished = true
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(RESULT_VAULT_ENTRY_ID, entryId)
                .putExtra(RESULT_HOST, host)
                .putExtra(RESULT_LABEL, savedLabel)
                .putExtra(RESULT_COOKIE_COUNT, cookieCount)
                .putExtra(RESULT_FINAL_URL, finalUrl),
        )
        finish()
    }

    private fun finishWithError(message: String) {
        if (finished) return
        finished = true
        setResult(RESULT_ERROR, Intent().putExtra(EXTRA_RESULT_SESSION_ID, loginSessionId)
            .putExtra(EXTRA_RESULT_ERROR, message).putExtra(RESULT_ERROR_MESSAGE, message))
        finish()
    }

    private fun finishCancelled() {
        if (finished) return
        finished = true
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_RESULT_SESSION_ID, loginSessionId))
        finish()
    }

    override fun onDestroy() {
        browser?.close(isFinishing)
        browser = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_USE_DESKTOP_UA = "use_desktop_ua"
        const val EXTRA_CLEAR_COOKIES = "clear_cookies"
        const val EXTRA_RESULT_SESSION_ID = "result_session_id"
        const val EXTRA_RESULT_USER = "result_user"
        const val EXTRA_RESULT_AGENT = "result_agent"
        const val EXTRA_RESULT_ERROR = "result_error"
        const val RESULT_ERROR = RESULT_FIRST_USER

        const val EXTRA_INITIAL_URL = "initial_url"
        const val EXTRA_LABEL = "label"
        const val EXTRA_TARGET_HOST = "target_host"
        const val EXTRA_VAULT_ENTRY_ID = "vault_entry_id"

        const val RESULT_VAULT_ENTRY_ID = "result_vault_entry_id"
        const val RESULT_HOST = "result_host"
        const val RESULT_LABEL = "result_label"
        const val RESULT_COOKIE_COUNT = "result_cookie_count"
        const val RESULT_FINAL_URL = "result_final_url"
        const val RESULT_ERROR_MESSAGE = "result_error"

        internal fun magpieIntent(
            context: Context, sessionId: String, url: String, title: String, clearCookies: Boolean,
        ): Intent = Intent(context, CookieLoginActivity::class.java)
            .putExtra(EXTRA_SESSION_ID, sessionId)
            .putExtra(EXTRA_URL, url)
            .putExtra(EXTRA_TITLE, title)
            .putExtra(EXTRA_USE_DESKTOP_UA, true)
            .putExtra(EXTRA_CLEAR_COOKIES, clearCookies)

        fun createIntent(
            context: Context,
            initialUrl: String,
            label: String = "",
            targetHost: String = "",
            vaultEntryId: String = "",
            useDesktopUa: Boolean = false,
        ): Intent = Intent(context, CookieLoginActivity::class.java)
            .putExtra(EXTRA_INITIAL_URL, initialUrl)
            .putExtra(EXTRA_LABEL, label)
            .putExtra(EXTRA_TARGET_HOST, targetHost)
            .putExtra(EXTRA_VAULT_ENTRY_ID, vaultEntryId)
            .putExtra(EXTRA_USE_DESKTOP_UA, useDesktopUa)
    }
}
