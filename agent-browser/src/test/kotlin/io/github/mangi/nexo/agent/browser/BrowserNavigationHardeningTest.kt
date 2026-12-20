package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserNavigationHardeningTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun agentCallWaitsForUserToReturnBrowser() {
        val session = AgentBrowserSession()
        val container = FrameLayout(context)
        session.attachTo(container, context, manualTakeover = true)
        val started = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<BrowserToolResult> {
                started.countDown()
                session.execute(context, JSONObject().put("action", "tab_list"), "run", "")
            }
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertThrows(java.util.concurrent.TimeoutException::class.java) {
                result.get(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            session.detachFrom(container)
            assertTrue(JSONObject(result.get(2, java.util.concurrent.TimeUnit.SECONDS).content).getBoolean("ok"))
        } finally {
            session.detachFrom(container)
            executor.shutdownNow()
        }
    }

    @Test
    fun waitingAgentCallHonorsCancellation() {
        val session = AgentBrowserSession()
        val container = FrameLayout(context)
        session.attachTo(container, context, manualTakeover = true)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val started = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<BrowserToolResult> {
                session.execute(context, JSONObject().put("action", "tab_list"), "run", "call", {
                    started.countDown()
                    check(!cancelled.get()) { "cancelled" }
                })
            }
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
            cancelled.set(true)
            val failure = org.junit.Assert.assertThrows(java.util.concurrent.ExecutionException::class.java) {
                result.get(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertTrue(failure.cause is IllegalStateException)
        } finally {
            session.detachFrom(container)
            executor.shutdownNow()
        }
    }

    @Test
    fun requiringAnEmptyPageDoesNotCreateWebView() {
        val session = AgentBrowserSession()
        session.initialize(context)
        val tab = BrowserTabState("tab_1")
        val requirePage = AgentBrowserSession::class.java.getDeclaredMethod("requirePage", BrowserTabState::class.java)
            .apply { isAccessible = true }

        val failure = org.junit.Assert.assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            requirePage.invoke(session, tab)
        }
        assertTrue(failure.cause is BrowserSessionFailure)
        assertNull(tab.webView)
    }

    @Test
    fun errAbortedAndStaleSupersededErrorsAreSuppressedWithoutFlashingFailure() {
        val tab = BrowserTabState("tab_1")
        tab.markNavigationStarted("https://www.baidu.com/s?wd=test")
        tab.markNavigationStarted("https://example.org/target")
        assertEquals("https://www.baidu.com/s?wd=test", tab.previousUrl)

        var errorCalls = 0
        var lastMessage = ""
        val onError: (BrowserTabState, String, String) -> Unit = { _, _, msg ->
            errorCalls++
            lastMessage = msg
        }

        // 1. ERR_ABORTED must be completely ignored (neither tab.error nor network error count).
        BrowserNavigationPolicy.handleReceivedErrorOnMain(
            tab = tab,
            method = "GET",
            failedUrl = "https://example.org/target",
            isForMainFrame = true,
            errorCode = WebViewClient.ERROR_UNKNOWN,
            description = "net::ERR_ABORTED",
            setNavigationError = onError,
            publishSnapshot = {},
        )
        assertEquals(0, errorCalls)
        assertEquals(0, tab.devTools.networkErrorCount)

        // 2. Late error for the superseded previousUrl must be ignored after navigation moved on.
        BrowserNavigationPolicy.handleReceivedErrorOnMain(
            tab = tab,
            method = "GET",
            failedUrl = "https://www.baidu.com/s?wd=test",
            isForMainFrame = true,
            errorCode = WebViewClient.ERROR_CONNECT,
            description = "net::ERR_CONNECTION_RESET",
            setNavigationError = onError,
            publishSnapshot = {},
        )
        assertEquals(0, errorCalls)

        // 3. Genuine error on the current URL or a redirect target must surface with accurate Chinese text.
        BrowserNavigationPolicy.handleReceivedErrorOnMain(
            tab = tab,
            method = "GET",
            failedUrl = "https://example.org/target",
            isForMainFrame = true,
            errorCode = WebViewClient.ERROR_CONNECT,
            description = "net::ERR_CONNECTION_RESET",
            setNavigationError = onError,
            publishSnapshot = {},
        )
        assertEquals(1, errorCalls)
        assertEquals("连接被重置（目标站可能不可直连）", lastMessage)
        assertEquals(1, tab.devTools.networkErrorCount)
    }

    @Test
    fun webViewErrorCodesMapToAccurateChineseDiagnosticsInsteadOfBlanketOfflineMessage() {
        val cases = listOf(
            Triple(WebViewClient.ERROR_UNKNOWN, "net::ERR_CLEARTEXT_NOT_PERMITTED", "不支持明文 HTTP 连接"),
            Triple(WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED", "域名解析失败"),
            Triple(WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_RESET", "连接被重置（目标站可能不可直连）"),
            Triple(WebViewClient.ERROR_TIMEOUT, "net::ERR_TIMED_OUT", "页面连接超时"),
            Triple(WebViewClient.ERROR_UNKNOWN, "net::ERR_INTERNET_DISCONNECTED", "当前无网络连接"),
            Triple(WebViewClient.ERROR_UNSUPPORTED_SCHEME, "net::ERR_UNKNOWN_URL_SCHEME", "不支持该链接协议"),
        )
        for ((code, desc, expectedMessage) in cases) {
            val classified = BrowserNavigationPolicy.classifyWebViewError(code, desc)
            assertEquals(desc, expectedMessage, classified.message)
            assertNotEquals("页面加载失败，请检查网络连接", classified.message)
        }
    }

    @Test
    fun intentFallbackUrlsSubFrameCustomSchemesAndTelMailtoAreHandledSafely() {
        // Main-frame intent:// with valid https fallback URL extracts & decodes fallback.
        val baiduIntent =
            "intent://m.baidu.com/s?word=nexo#Intent;scheme=https;package=com.baidu.searchbox;" +
                "S.browser_fallback_url=https%3A%2F%2Fm.baidu.com%2Fs%3Fwd%3Dnexo%26from%3D1;end"
        assertEquals(
            BrowserUrlLoadingDecision.LoadFallbackUrl("https://m.baidu.com/s?wd=nexo&from=1"),
            BrowserNavigationPolicy.decideUrlLoading(baiduIntent, isForMainFrame = true, isInteractiveUserMode = true, isPopupWindow = false),
        )

        // Dangerous or forbidden fallback URLs inside intent:// must be blocked.
        val evilIntent = "intent://open#Intent;S.browser_fallback_url=javascript%3Aalert(1);end"
        assertEquals(
            BrowserUrlLoadingDecision.Block,
            BrowserNavigationPolicy.decideUrlLoading(evilIntent, isForMainFrame = true, isInteractiveUserMode = true, isPopupWindow = false),
        )
        val pluginIntent = "intent://open#Intent;S.browser_fallback_url=https%3A%2F%2Fauth.plugin.nexo.local%2Flogin;end"
        assertEquals(
            BrowserUrlLoadingDecision.Block,
            BrowserNavigationPolicy.decideUrlLoading(pluginIntent, isForMainFrame = true, isInteractiveUserMode = true, isPopupWindow = false),
        )

        // Sub-frame app-wakeup custom schemes are blocked so Baidu iframes never emit ERR_UNKNOWN_URL_SCHEME.
        for (subFrameUrl in listOf(
            "baiduboxapp://v1/easybrowse/open",
            "bdapp://map/show",
            "intent://open#Intent;package=com.baidu.searchbox;end",
            "weixin://dl/business/",
            "alipays://platformapi/startapp",
            "tel:10086",
            "https://auth.plugin.nexo.local/secret",
        )) {
            assertEquals(
                subFrameUrl,
                BrowserUrlLoadingDecision.Block,
                BrowserNavigationPolicy.decideUrlLoading(subFrameUrl, isForMainFrame = false, isInteractiveUserMode = true, isPopupWindow = false),
            )
        }
        assertEquals(
            BrowserUrlLoadingDecision.Allow,
            BrowserNavigationPolicy.decideUrlLoading("https://m.baidu.com/frame", isForMainFrame = false, isInteractiveUserMode = true, isPopupWindow = false),
        )
        assertEquals(
            BrowserUrlLoadingDecision.Allow,
            BrowserNavigationPolicy.decideUrlLoading("about:blank", isForMainFrame = false, isInteractiveUserMode = true, isPopupWindow = false),
        )

        // tel: / mailto: open externally in interactive user mode, silently blocked in agent mode or popups.
        assertEquals(
            BrowserUrlLoadingDecision.OpenExternalScheme("tel:10086"),
            BrowserNavigationPolicy.decideUrlLoading("tel:10086", isForMainFrame = true, isInteractiveUserMode = true, isPopupWindow = false),
        )
        assertEquals(
            BrowserUrlLoadingDecision.OpenExternalScheme("mailto:support@example.com"),
            BrowserNavigationPolicy.decideUrlLoading("mailto:support@example.com", isForMainFrame = true, isInteractiveUserMode = true, isPopupWindow = false),
        )
        assertEquals(
            BrowserUrlLoadingDecision.Block,
            BrowserNavigationPolicy.decideUrlLoading("tel:10086", isForMainFrame = true, isInteractiveUserMode = false, isPopupWindow = false),
        )
        assertEquals(
            BrowserUrlLoadingDecision.Block,
            BrowserNavigationPolicy.decideUrlLoading("mailto:support@example.com", isForMainFrame = true, isInteractiveUserMode = true, isPopupWindow = true),
        )
    }

    @Test
    fun configureWebViewStripsWebViewUaTokenByDefaultAndEnablesMixedContentCompatibility() {
        val rawUa =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Build/AP3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.0.0 Mobile Safari/537.36"
        val view = WebView(context)
        view.settings.userAgentString = rawUa
        var capturedDefaultUa = ""
        try {
            BrowserTabManager.configureWebView(
                view = view,
                desktopMode = false,
                onDefaultUa = { capturedDefaultUa = it },
                client = WebViewClient(),
                chrome = WebChromeClient(),
                onDownload = { _, _, _, _, _ -> },
            )
            assertEquals(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE, view.settings.mixedContentMode)
            assertFalse("Default UA must strip '; wv)'", view.settings.userAgentString.contains("; wv)"))
            assertFalse("Default UA must strip 'Version/4.0'", view.settings.userAgentString.contains("Version/4.0"))
            assertTrue(view.settings.userAgentString.contains("Chrome/134.0.0.0"))
            assertEquals(view.settings.userAgentString, capturedDefaultUa)
        } finally {
            view.destroy()
        }
    }

    @Test
    fun interactiveHttpErrorDoesNotSetErrorBannerAndAttachToStopsSynchronouslyWithoutRacingLoad() {
        val session = AgentBrowserSession()
        session.initialize(context)
        val stopCount = AtomicInteger(0)
        val loadedUrls = mutableListOf<String>()
        val view = object : WebView(context) {
            override fun stopLoading() { stopCount.incrementAndGet() }
            override fun loadUrl(url: String) { loadedUrls += url }
        }
        AgentBrowserSession::class.java.getDeclaredField("webView").apply { isAccessible = true }.set(session, view)
        val container = FrameLayout(context)
        try {
            // attachTo must stop synchronously BEFORE returning, so an immediate loadUrlFromUser is never stopped later!
            session.attachTo(container, context)
            val stopsAfterAttach = stopCount.get()
            assertTrue("attachTo must invoke synchronous stop before returning", stopsAfterAttach >= 1)
            assertFalse("Direct attach without open_for_user must not show agent takeover footer", session.snapshots.value.isAgentTakeover)

            val loadRes = session.loadUrlFromUser(context, "https://www.baidu.com/s?wd=nexo")
            assertTrue(JSONObject(loadRes.content).getBoolean("ok"))
            assertEquals(listOf("https://www.baidu.com/s?wd=nexo"), loadedUrls)

            // Drain any pending main looper messages; no delayed stopLoading() may fire!
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Delayed stopLoading must never race with loadUrlFromUser", stopsAfterAttach, stopCount.get())

            // Interactive 403/404 HTTP error must NOT set snapshot.error (Cloudflare challenges & 404 render cleanly).
            val clientType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserClient" }
            val client = clientType.getDeclaredConstructor(AgentBrowserSession::class.java)
                .apply { isAccessible = true }.newInstance(session) as WebViewClient
            val req = fakeRequest("https://www.baidu.com/s?wd=nexo", isMainFrame = true)
            val resp = WebResourceResponse("text/html", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            client.onReceivedHttpError(view, req, resp)
            assertNull("Interactive HTTP 403 must not trigger error banner/toast", session.snapshots.value.error)
        } finally {
            session.detachFrom(container)
            session.resetFromUser()
        }
    }

    @Test
    fun userModeTargetBlankOpensRealTabsAndFallsBackWhenFullWhileDialogsUsePopupParent() {
        val session = AgentBrowserSession()
        session.initialize(context)
        val container = FrameLayout(context)
        val host = object : BrowserUserInteractionHost {
            override fun chooseFiles(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams) = callback.onReceiveValue(null)
            override fun requestMediaPermission(request: PermissionRequest) = request.deny()
            override fun cancelMediaPermission(request: PermissionRequest?) {}
            override fun cancelPageRequests() {}
        }
        val initialView = WebView(context)
        AgentBrowserSession::class.java.getDeclaredField("webView").apply { isAccessible = true }.set(session, initialView)
        session.bindInteractionHost(host)
        session.setHostForeground(host, true)
        session.attachTo(container, context)
        val chromeType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserChrome" }
        fun chromeFor(owner: WebView): WebChromeClient =
            chromeType.getDeclaredConstructor(AgentBrowserSession::class.java, WebView::class.java)
                .apply { isAccessible = true }.newInstance(session, owner) as WebChromeClient
        try {
            // 1. Normal target="_blank" (isDialog=false) opens a real tab_2 instead of popupParent.
            val t1 = initialView.WebViewTransport()
            val m1 = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = t1 }
            assertTrue(chromeFor(initialView).onCreateWindow(initialView, false, true, m1))
            val tab2View = t1.webView
            assertNotNull(tab2View)
            assertEquals("tab_2", session.snapshots.value.activeTabId)
            assertEquals(2, session.snapshots.value.tabs.size)

            // 2. Multi-hop target="_blank" from tab_2 opens tab_3 (never a dead tap!).
            val t2 = tab2View!!.WebViewTransport()
            val m2 = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = t2 }
            assertTrue(chromeFor(tab2View).onCreateWindow(tab2View, false, true, m2))
            val tab3View = t2.webView
            assertNotNull(tab3View)
            assertEquals("tab_3", session.snapshots.value.activeTabId)
            assertEquals(3, session.snapshots.value.tabs.size)

            // 3. Fill up to MAX_TABS, then another target="_blank" returns true with same-tab fallback proxy.
            var activeView = tab3View!!
            repeat(AgentBrowserSession.MAX_TABS - 3) {
                val tr = activeView.WebViewTransport()
                val msg = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = tr }
                assertTrue(chromeFor(activeView).onCreateWindow(activeView, false, true, msg))
                activeView = tr.webView!!
            }
            assertEquals(AgentBrowserSession.MAX_TABS, session.snapshots.value.tabs.size)
            val overflowTransport = activeView.WebViewTransport()
            val overflowMsg = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = overflowTransport }
            assertTrue("User target=_blank when full must fall back to same-tab proxy", chromeFor(activeView).onCreateWindow(activeView, false, true, overflowMsg))
            assertNotNull(overflowTransport.webView)
            assertEquals(AgentBrowserSession.MAX_TABS, session.snapshots.value.tabs.size)

            // 4. OAuth dialog (isDialog=true) uses popupParent so Back closes the dialog cleanly.
            val dialogTransport = activeView.WebViewTransport()
            val dialogMsg = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = dialogTransport }
            assertTrue(chromeFor(activeView).onCreateWindow(activeView, true, true, dialogMsg))
            assertNotNull(dialogTransport.webView)
            assertTrue("Dialog popup enables Back to return to parent", session.snapshots.value.canGoBack)
        } finally {
            session.detachFrom(container)
            session.unbindInteractionHost(host)
            session.resetFromUser()
        }
    }

    private fun fakeRequest(url: String, isMainFrame: Boolean): WebResourceRequest = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame(): Boolean = isMainFrame
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = true
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }
}
