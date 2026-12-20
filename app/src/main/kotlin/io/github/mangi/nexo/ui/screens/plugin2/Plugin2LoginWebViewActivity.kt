package io.github.mangi.nexo.ui.screens.plugin2

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.mangi.nexo.AppProcessPolicy
import io.github.mangi.nexo.agent.browser.AuthorizationCoordinator
import io.github.mangi.nexo.agent.plugin2.Plugin2LoginPolicy
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.UUID

/**
 * Isolated WebView login activity for plugins via `nexo.ui.openLogin(...)`.
 * Returns final URL + explicitly requested cookies (`extractCookieNames`) on finish.
 */
class Plugin2LoginWebViewActivity : ComponentActivity() {
    private var webView: WebView? = null
    private var finished = false
    private var ownsProfile = false
    private var sessionId: String? = null
    private var loadedUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val id = intent.getStringExtra(EXTRA_SESSION_ID)
        sessionId = id?.takeIf { runCatching { UUID.fromString(it).toString() }.getOrNull() == it }
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_SESSION_ID, sessionId))
        val policy = runCatching {
            Plugin2LoginPolicy.fromJson(JSONObject(requireNotNull(intent.getStringExtra(EXTRA_LOGIN_POLICY))))
        }.getOrNull()
        if (sessionId == null || policy == null ||
            !AppProcessPolicy.isPluginLoginProcess(Application.getProcessName(), packageName) || profileInUse
        ) {
            finishCancelled()
            return
        }
        AuthorizationCoordinator.requirePluginLoginProcess(Application.getProcessName())
        profileInUse = true
        ownsProfile = true
        ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
        }
        clearProfile {
            if (!finished && !isFinishing && !isDestroyed) showLogin(policy)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showLogin(policy: Plugin2LoginPolicy) {
        val titleText = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "账号授权登录" }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(36, 28, 36, 24)
            setBackgroundColor(0xFF181B21.toInt())
        }
        val titleView = TextView(this).apply {
            text = titleText
            textSize = 16f
            setTextColor(0xFFF1F5F9.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val doneBtn = TextView(this).apply {
            text = "完成授权"
            textSize = 14f
            setPadding(24, 12, 24, 12)
            setTextColor(0xFF60A5FA.toInt())
            setOnClickListener {
                loadedUrl?.takeIf { it == webView?.url }?.let { completeWithCookies(policy, it) }
            }
        }
        val cancelBtn = TextView(this).apply {
            text = "取消"
            textSize = 14f
            setPadding(24, 12, 16, 12)
            setTextColor(0xFF94A3B8.toInt())
            setOnClickListener { finishCancelled() }
        }
        header.addView(titleView)
        header.addView(doneBtn)
        header.addView(cancelBtn)

        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url.toString()
                    if (request.isForMainFrame) {
                        loadedUrl = null
                        if (policy.matchesSuccess(url)) {
                            completeWithCookies(policy, url)
                            return true
                        }
                    }
                    return !policy.allowsNavigation(url)
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (policy.allowsNavigation(request.url.toString())) return null
                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(),
                        ByteArrayInputStream(ByteArray(0)))
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    loadedUrl = null
                    if (!policy.allowsNavigation(url)) {
                        view.stopLoading()
                        finishCancelled()
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (finished || url != view.url || !policy.allowsNavigation(url)) return
                    loadedUrl = url
                    if (policy.matchesSuccess(url)) completeWithCookies(policy, url)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (request.isForMainFrame) finishCancelled()
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (request.isForMainFrame) finishCancelled()
                }
            }
        }
        webView = wv
        root.addView(header)
        root.addView(wv)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, windowInsets ->
            val topBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            val bottomBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime())
            header.setPadding(36 + topBars.left, 28 + topBars.top, 36 + topBars.right, 24)
            v.setPadding(0, 0, 0, bottomBars.bottom)
            windowInsets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)

        wv.loadUrl(policy.startUrl)
    }

    private fun completeWithCookies(policy: Plugin2LoginPolicy, currentUrl: String) {
        if (finished || !policy.mayComplete(currentUrl)) return
        val cookies = runCatching {
            policy.cookieUrl?.let { url -> policy.extractCookies(CookieManager.getInstance().getCookie(url).orEmpty()) }
                ?: JSONObject()
        }.getOrElse { finishCancelled(); return }
        finished = true
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .putExtra(RESULT_FINAL_URL, currentUrl)
                .putExtra(RESULT_COOKIES_JSON, cookies.toString()),
        )
        finish()
    }

    private fun finishCancelled() {
        if (finished) return
        finished = true
        setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_SESSION_ID, sessionId))
        finish()
    }

    override fun onDestroy() {
        finished = true
        webView?.let { view ->
            view.stopLoading()
            view.clearCache(true)
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        webView = null
        if (ownsProfile) clearProfile { profileInUse = false }
        super.onDestroy()
    }

    private fun clearProfile(after: () -> Unit) {
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies { after() }
    }

    companion object {
        // Activity instances and cookie completion callbacks share the process main looper.
        private var profileInUse = false

        const val EXTRA_LOGIN_POLICY = "login_policy"
        const val EXTRA_SESSION_ID = "login_session_id"
        const val EXTRA_TITLE = "title"
        const val RESULT_FINAL_URL = "final_url"
        const val RESULT_COOKIES_JSON = "cookies_json"
    }
}
