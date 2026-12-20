package io.github.mangi.nexo.ui.screens.capability

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.attachNexoNotices
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Interactive WebView login activity for capturing web session cookies & storage auth tokens
 * (phone SMS login, WeChat/Feishu/Alipay QR or SSO handoff, web forms) into [CredentialVaultRepository].
 */
class ConnectorWebLoginActivity : ComponentActivity() {
    private var webView: WebView? = null
    private var progressBar: ProgressBar? = null
    private var subtitleView: TextView? = null
    private var saveBtn: TextView? = null
    private var uaBtn: TextView? = null

    private var initialUrl: String = ""
    private var label: String = ""
    private var targetHost: String = ""
    private var vaultEntryId: String = ""
    private var useDesktopUa: Boolean = false
    private var saving: Boolean = false
    private var finished: Boolean = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        initialUrl = normalizeInitialUrl(intent.getStringExtra(EXTRA_INITIAL_URL).orEmpty())
        targetHost = CredentialVaultRepository.normalizeHost(
            intent.getStringExtra(EXTRA_TARGET_HOST).orEmpty().ifBlank { initialUrl },
        )
        label = intent.getStringExtra(EXTRA_LABEL).orEmpty().trim().ifBlank { targetHost.ifBlank { "网页会话登录" } }
        vaultEntryId = intent.getStringExtra(EXTRA_VAULT_ENTRY_ID).orEmpty().trim()
        useDesktopUa = intent.getBooleanExtra(EXTRA_USE_DESKTOP_UA, false)

        if (initialUrl.isBlank()) {
            finishWithError("登录网址无效，请填写 http(s) 网址")
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0F172A.toInt())
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 24, 24, 20)
            setBackgroundColor(0xFF181B21.toInt())
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleView = TextView(this).apply {
            text = label
            textSize = 15f
            maxLines = 1
            setTextColor(0xFFF1F5F9.toInt())
        }
        val subtitle = TextView(this).apply {
            text = targetHost.ifBlank { "登录后点击右侧按钮保存凭证" }
            textSize = 11.5f
            maxLines = 1
            setTextColor(0xFF94A3B8.toInt())
        }.also { subtitleView = it }
        titleCol.addView(titleView)
        titleCol.addView(subtitle)

        val saveButton = TextView(this).apply {
            text = "完成并保存凭证"
            textSize = 13f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(24, 14, 24, 14)
            background = GradientDrawable().apply {
                cornerRadius = 24f
                setColor(0xFF2563EB.toInt())
            }
            setOnClickListener { captureAndSave() }
        }.also { saveBtn = it }

        val uaToggle = TextView(this).apply {
            text = if (useDesktopUa) "桌面版" else "移动版"
            textSize = 12.5f
            setPadding(18, 12, 14, 12)
            setTextColor(0xFF93C5FD.toInt())
            setOnClickListener {
                useDesktopUa = !useDesktopUa
                text = if (useDesktopUa) "桌面版" else "移动版"
                applyUserAgent(webView)
                webView?.reload()
            }
        }.also { uaBtn = it }

        val cancelButton = TextView(this).apply {
            text = "取消"
            textSize = 12.5f
            setPadding(12, 12, 8, 12)
            setTextColor(0xFFF87171.toInt())
            setOnClickListener { finishCancelled() }
        }

        header.addView(titleCol)
        header.addView(saveButton)
        header.addView(uaToggle)
        header.addView(cancelButton)

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 6)
            visibility = View.GONE
        }.also { progressBar = it }

        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                useWideViewPort = true
                loadWithOverviewMode = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            applyUserAgent(this)

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    bar.progress = newProgress
                    bar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val popup = WebView(this@ConnectorWebLoginActivity).apply {
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                popupView: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val target = request?.url?.toString().orEmpty()
                                if (target.isNotBlank() && !handleCustomUrl(target)) {
                                    view?.loadUrl(target)
                                }
                                destroy()
                                return true
                            }
                        }
                    }
                    transport.webView = popup
                    resultMsg.sendToTarget()
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    val host = CredentialVaultRepository.normalizeHost(url.orEmpty())
                    if (host.isNotBlank()) subtitleView?.text = host
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val host = CredentialVaultRepository.normalizeHost(url.orEmpty())
                    if (host.isNotBlank()) subtitleView?.text = "$host · 登录后点保存"
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    return handleCustomUrl(target)
                }
            }
        }
        webView = wv

        root.addView(header)
        root.addView(bar)
        root.addView(wv)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, windowInsets ->
            val topBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val bottomBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime(),
            )
            header.setPadding(32 + topBars.left, 20 + topBars.top, 20 + topBars.right, 18)
            v.setPadding(0, 0, 0, bottomBars.bottom)
            windowInsets
        }
        setContentView(root)
        attachNexoNotices()
        ViewCompat.requestApplyInsets(root)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView?.canGoBack() == true) {
                        webView?.goBack()
                    } else {
                        finishCancelled()
                    }
                }
            },
        )

        wv.loadUrl(initialUrl)
    }

    private fun applyUserAgent(wv: WebView?) {
        val settings = wv?.settings ?: return
        settings.userAgentString = if (useDesktopUa) DESKTOP_CHROME_UA else MOBILE_CHROME_UA
    }

    private fun handleCustomUrl(target: String): Boolean {
        if (target.isBlank()) return false
        if (target.startsWith("https://", ignoreCase = true) || target.startsWith("http://", ignoreCase = true)) {
            return false
        }
        val scheme = runCatching { Uri.parse(target).scheme.orEmpty().lowercase() }.getOrDefault("")
        if (scheme in SAFE_SSO_SCHEMES) {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
            }.onFailure {
                NexoNotice.show(this, "未检测到对应客户端，可切换扫码或手机验证码登录", NexoNotice.SHORT)
            }
            return true
        }
        return true
    }

    private fun captureAndSave() {
        if (saving || finished) return
        val wv = webView ?: return
        saving = true
        saveBtn?.isEnabled = false
        saveBtn?.text = "保存中…"

        val currentUrl = wv.url.orEmpty().ifBlank { initialUrl }
        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()
        val currentCookies = runCatching { cookieManager.getCookie(currentUrl) }.getOrNull()
        val initialCookies = runCatching { cookieManager.getCookie(initialUrl) }.getOrNull()
        val targetHostCookies = targetHost.takeIf(String::isNotBlank)
            ?.let { host -> runCatching { cookieManager.getCookie("https://$host/") }.getOrNull() }
        val mergedCookies = CredentialVaultRepository.mergeCookieStrings(
            initialCookies,
            targetHostCookies,
            currentCookies,
        )

        wv.evaluateJavascript(EXTRACT_STORAGE_TOKENS_JS) { rawJsResult ->
            val storageTokens = parseJsTokensResult(rawJsResult)
            persistCapturedSession(currentUrl, mergedCookies, storageTokens)
        }
    }

    private fun persistCapturedSession(
        currentUrl: String,
        mergedCookies: String,
        storageTokens: Map<String, String>,
    ) {
        if (mergedCookies.isBlank() && storageTokens.isEmpty()) {
            saving = false
            saveBtn?.isEnabled = true
            saveBtn?.text = "完成并保存凭证"
            NexoNotice.show(this, "尚未检测到登录 Cookie 或令牌，请先完成登录再保存", NexoNotice.SHORT)
            return
        }
        val effectiveHost = targetHost.ifBlank {
            CredentialVaultRepository.normalizeHost(currentUrl).ifBlank {
                CredentialVaultRepository.normalizeHost(initialUrl)
            }
        }
        val effectiveLabel = label.ifBlank { effectiveHost }
        val cookieCount = CredentialVaultRepository.countCookies(mergedCookies)
        val explicitAuth = storageTokens.entries
            .firstOrNull { it.key.equals("authorization", ignoreCase = true) }
            ?.value
            .orEmpty()

        lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    CredentialVaultRepository(applicationContext).upsert(
                        CredentialVaultDraft(
                            id = vaultEntryId,
                            label = effectiveLabel,
                            kind = CredentialVaultKind.WEB_SESSION,
                            hostOrUrl = effectiveHost,
                            originUrl = currentUrl.ifBlank { initialUrl },
                            payload = CredentialVaultPayload(
                                cookies = mergedCookies,
                                authorization = explicitAuth,
                                storageTokens = storageTokens,
                            ),
                            cookieCount = cookieCount,
                            notes = "网页会话捕获（Cookie $cookieCount 项，令牌 ${storageTokens.size} 项）",
                        ),
                    )
                }
                finishSuccess(saved.id, saved.host, saved.label, saved.cookieCount, currentUrl)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                saving = false
                saveBtn?.isEnabled = true
                saveBtn?.text = "完成并保存凭证"
                NexoNotice.show(
                    this@ConnectorWebLoginActivity,
                    failure.message?.take(120) ?: "保存凭证失败，请重试",
                    NexoNotice.SHORT,
                )
            }
        }
    }

    private fun parseJsTokensResult(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank() || raw == "null") return emptyMap()
        val unwrapped = runCatching {
            val trimmed = raw.trim()
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                JSONObject("{\"v\":$trimmed}").getString("v")
            } else {
                trimmed
            }
        }.getOrNull() ?: return emptyMap()
        val obj = runCatching { JSONObject(unwrapped) }.getOrNull() ?: return emptyMap()
        return buildMap {
            obj.keys().forEach { key ->
                val value = obj.optString(key).trim()
                if (key.isNotBlank() && value.isNotBlank() && size < 24) {
                    put(key.take(128), value.take(8_192))
                }
            }
        }
    }

    private fun normalizeInitialUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "https" && scheme != "http") return ""
        if (uri.host.isNullOrBlank()) return ""
        return withScheme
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
        setResult(RESULT_ERROR, Intent().putExtra(RESULT_ERROR_MESSAGE, message))
        finish()
    }

    private fun finishCancelled() {
        if (finished) return
        finished = true
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        webView?.let { view ->
            view.stopLoading()
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        webView = null
        progressBar = null
        subtitleView = null
        saveBtn = null
        uaBtn = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_INITIAL_URL = "initial_url"
        const val EXTRA_LABEL = "label"
        const val EXTRA_TARGET_HOST = "target_host"
        const val EXTRA_VAULT_ENTRY_ID = "vault_entry_id"
        const val EXTRA_USE_DESKTOP_UA = "use_desktop_ua"

        const val RESULT_VAULT_ENTRY_ID = "result_vault_entry_id"
        const val RESULT_HOST = "result_host"
        const val RESULT_LABEL = "result_label"
        const val RESULT_COOKIE_COUNT = "result_cookie_count"
        const val RESULT_FINAL_URL = "result_final_url"
        const val RESULT_ERROR_MESSAGE = "result_error"
        const val RESULT_ERROR = RESULT_FIRST_USER

        fun createIntent(
            context: Context,
            initialUrl: String,
            label: String = "",
            targetHost: String = "",
            vaultEntryId: String = "",
            useDesktopUa: Boolean = false,
        ): Intent = Intent(context, ConnectorWebLoginActivity::class.java)
            .putExtra(EXTRA_INITIAL_URL, initialUrl)
            .putExtra(EXTRA_LABEL, label)
            .putExtra(EXTRA_TARGET_HOST, targetHost)
            .putExtra(EXTRA_VAULT_ENTRY_ID, vaultEntryId)
            .putExtra(EXTRA_USE_DESKTOP_UA, useDesktopUa)

        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val SAFE_SSO_SCHEMES = setOf(
            "weixin",
            "wxwork",
            "alipays",
            "alipay",
            "mqq",
            "wtloginmqq",
            "feishu",
            "lark",
        )

        private const val EXTRACT_STORAGE_TOKENS_JS = """
            (function() {
              var out = {};
              var matchKey = function(k) {
                var low = String(k || '').toLowerCase();
                return low === 'token' || low === 'access_token' || low === 'accesstoken' ||
                  low === 'auth_token' || low === 'authtoken' || low === 'jwt' ||
                  low === 'id_token' || low === 'authorization' || low === 'x-auth-token' ||
                  low === 'session_token' || low === 'csrf_token';
              };
              var scan = function(store) {
                if (!store) return;
                for (var i = 0; i < store.length && Object.keys(out).length < 16; i++) {
                  var k = store.key(i);
                  if (k && matchKey(k)) {
                    var v = store.getItem(k);
                    if (v && v.length > 0 && v.length <= 8192) out[k] = v;
                  }
                }
              };
              try { scan(window.localStorage); } catch (e) {}
              try { scan(window.sessionStorage); } catch (e) {}
              return JSON.stringify(out);
            })();
        """
    }
}
