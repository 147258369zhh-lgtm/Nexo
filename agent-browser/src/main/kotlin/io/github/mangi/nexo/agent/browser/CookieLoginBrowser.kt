package io.github.mangi.nexo.agent.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebSettings
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/** One isolated account profile shared by the opener and its SSO window. */
class CookieLoginBrowser(
    private val activity: Activity,
    private val accountId: String,
    private val initialUrl: String,
    private var desktop: Boolean,
    private val onPopup: (WebView?) -> Unit,
    private val onProgress: (Int) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onNotice: (String) -> Unit,
    private val onLoopback: ((String) -> Unit)?,
) {
    private var closed = false
    private var popup: WebView? = null
    val view = WebView(activity)
    private val cookies = configure(view, child = false)

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(window: WebView, child: Boolean): CookieManager {
        val manager = try {
            AuthorizationCoordinator.assignCookieAccount(window, accountId)
        } catch (failure: IllegalStateException) {
            window.destroy()
            throw failure
        }
        window.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            manager.setAcceptCookie(true)
            manager.setAcceptThirdPartyCookies(this, true)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                try {
                    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
                } catch (_: UnsupportedOperationException) {
                    Log.w("CookieLoginBrowser", "WebView did not support the requested header policy")
                }
            }
            updateAgent(this)
            webChromeClient = chromeClient(child)
            webViewClient = navigationClient(child)
        }
        return manager
    }

    private fun chromeClient(child: Boolean) = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            if (!closed && !child) onProgress(newProgress)
        }

        override fun onCloseWindow(window: WebView?) {
            if (child && popup === window) dismissPopup()
        }

        override fun onCreateWindow(
            view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?,
        ): Boolean {
            if (closed || child) return false
            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
            dismissPopup()
            val window = WebView(activity)
            try {
                configure(window, child = true)
            } catch (_: IllegalStateException) {
                onNotice("无法创建隔离登录窗口")
                return false
            }
            popup = window
            onPopup(window)
            transport.webView = window
            resultMsg.sendToTarget()
            return true
        }
    }

    private fun navigationClient(child: Boolean) = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (BrowserCookieIsolation.isForbiddenMainBrowserUrl(request.url.toString())) {
                return BrowserLocalPreviewPolicy.errorResponse(403, "Forbidden")
            }
            return null
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (closed || (child && view !== popup)) return true
            val uri = request.url
            if (BrowserCookieIsolation.isForbiddenMainBrowserUrl(uri.toString())) return true
            if (!request.isForMainFrame) return uri.scheme !in setOf("http", "https")
            if (!handleHandoff(uri)) return false
            if (child) dismissPopup()
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (closed || (child && view !== popup) || url.isNullOrBlank()) return
            if (BrowserCookieIsolation.isForbiddenMainBrowserUrl(url)) {
                view.stopLoading()
            } else if (onLoopback != null && BrowserCookieIsolation.isLoopbackOAuthCallback(Uri.parse(url))) {
                view.stopLoading()
                onLoopback.invoke(url)
                if (child) dismissPopup()
            }
        }
    }

    private fun handleHandoff(uri: Uri): Boolean {
        val scheme = uri.scheme.orEmpty().lowercase()
        when {
            onLoopback != null && BrowserCookieIsolation.isLoopbackOAuthCallback(uri) -> onLoopback.invoke(uri.toString())
            scheme == "http" || scheme == "https" -> return false
            onLoopback != null && scheme in HANDOFF_DESKTOP_SCHEMES -> onStatus("授权已确认，正在完成凭据换取…")
            scheme in APP_SSO_SCHEMES -> try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: android.content.ActivityNotFoundException) {
                onNotice("未检测到对应客户端，可切换扫码或手机号登录")
            } catch (_: SecurityException) {
                onNotice("系统未允许打开客户端，请切换扫码或手机号登录")
            }
        }
        return true
    }

    fun load(clear: Boolean) {
        if (!clear) {
            view.loadUrl(initialUrl)
            return
        }
        view.stopLoading()
        WebViewCompat.getProfile(view).webStorage.deleteAllData()
        view.clearHistory()
        view.clearFormData()
        onStatus("正在清除本次登录会话…")
        cookies.removeAllCookies {
            if (!closed && !activity.isFinishing) {
                cookies.flush()
                onStatus("请登录新账号")
                view.loadUrl(initialUrl)
            }
        }
    }

    fun switchAgent(useDesktop: Boolean) {
        desktop = useDesktop
        updateAgent(view)
        view.reload()
    }

    private fun updateAgent(wv: WebView) {
        val settings = wv.settings
        if (desktop) {
            settings.userAgentString = DESKTOP_CHROME_UA
        } else {
            val defaultUa = WebSettings.getDefaultUserAgent(activity)
            val cleaned = defaultUa
                .replace("; wv", "")
                .replace(Regex("""Version/\d+\.\d+\s+"""), "")
                .trim()
            settings.userAgentString = cleaned.ifBlank { MOBILE_CHROME_UA }
        }
    }

    fun dismissPopup() {
        val child = popup ?: return
        popup = null
        onPopup(null)
        child.stopLoading()
        child.destroy()
    }

    fun capture(targetHost: String, onFailure: (String) -> Unit, onReady: (String, Array<String?>, Map<String, String>) -> Unit) {
        check(onLoopback == null) { "Session capture is only available for connectors" }
        WebSessionCapture.read(view, cookies, initialUrl, targetHost, { !closed && !activity.isFinishing }, onFailure, onReady)
    }

    fun close(finishing: Boolean) {
        if (closed) return
        closed = true
        dismissPopup()
        if (finishing && onLoopback != null) {
            // Only the one-time sign-in profile is disposable. Never clear the default profile.
            WebViewCompat.getProfile(view).webStorage.deleteAllData()
            cookies.removeAllCookies(null)
        }
        view.destroy()
    }

    companion object {
        fun isTargetCaptureUrl(url: String, targetHost: String): Boolean =
            WebSessionCapture.isTargetCaptureUrl(url, targetHost)

        fun isAllowedUrl(raw: String): Boolean {
            val uri = Uri.parse(raw)
            return (uri.scheme == "https" || uri.scheme == "http") && !uri.host.isNullOrBlank() &&
                !BrowserCookieIsolation.isForbiddenMainBrowserUrl(raw) &&
                !BrowserCookieIsolation.isForbiddenMainBrowserHost(uri.host)
        }

        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val HANDOFF_DESKTOP_SCHEMES = setOf(
            "zcode",
            "qwenwork-cn",
            "qoder-app",
            "workbuddy",
            "trae",
        )

        private val APP_SSO_SCHEMES = setOf(
            "weixin",
            "wxwork",
            "lark",
            "feishu",
            "alipays",
            "alipay",
            "doubao",
            "snssdk1128",
            "mqq",
            "wtloginmqq",
            "miaccount",
        )
    }
}
