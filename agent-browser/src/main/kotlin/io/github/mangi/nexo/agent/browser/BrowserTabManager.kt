package io.github.mangi.nexo.agent.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.mangi.nexo.agent.media.encodeAgentScreenPng
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

data class BrowserSessionSnapshot(
    val available: Boolean = false,
    val url: String = "",
    val displayUrl: String = "",
    val host: String = "",
    val title: String = "",
    val isLoading: Boolean = false,
    val isPageVisible: Boolean = false,
    val hasCommittedPage: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val error: String? = null,
    val isUserControlling: Boolean = false,
    val lastAgentRunId: String? = null,
    val lastAgentToolCallId: String? = null,
    val desktopMode: Boolean = false,
    val activeTabId: String = "tab_1",
    val tabs: List<BrowserTabSummary> = emptyList(),
    val networkErrorCount: Int = 0,
    val consoleErrorCount: Int = 0,
    val isAgentTakeover: Boolean = false,
)

data class BrowserImage(val dataUrl: String, val mimeType: String, val bytes: Int, val width: Int, val height: Int)

data class BrowserToolResult(val content: String, val images: List<BrowserImage> = emptyList())

data class BrowserTabSummary(
    val tabId: String,
    val title: String,
    val url: String,
    val active: Boolean,
    val loading: Boolean,
    val consoleErrorCount: Int = 0,
    val networkErrorCount: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("tab_id", tabId).put("title", title).put("url", url).put("active", active)
        .put("loading", loading).put("console_error_count", consoleErrorCount).put("network_error_count", networkErrorCount)
}

internal class BrowserTabState(val tabId: String) {
    val queue = BrowserTabQueue()
    private var publishedNavigation: NavigationState? = null

    fun signalNavigationOnMain() {
        val next = NavigationState(navigationGeneration.get(), url, isLoading, isPageVisible, error)
        if (publishedNavigation != next) {
            publishedNavigation = next
            queue.signal()
        }
    }

    private data class NavigationState(
        val generation: Long, val url: String, val loading: Boolean, val visible: Boolean, val error: String?,
    )

    @Volatile var webView: WebView? = null
    @Volatile var popupParent: WebView? = null
    @Volatile var contextWrapper: MutableContextWrapper? = null
    val devTools: BrowserDevToolsCollector = BrowserDevToolsCollector()
    val dialogs: BrowserDialogManager = BrowserDialogManager()
    val interrupted: AtomicBoolean = AtomicBoolean(false)
    val navigationGeneration: AtomicLong = AtomicLong(0L)
    @Volatile var activeOperationEpoch: Long = 0L
    @Volatile var activeActionIsUserInitiated: Boolean = false
    @Volatile var activeAgentRunId: String? = null
    @Volatile var currentLoadWaiter: BrowserLoadWaiter? = null
    @Volatile var url: String = ""
    @Volatile var previousUrl: String = ""
    @Volatile var host: String = ""
    @Volatile var title: String = ""
    @Volatile var openedByWindowOpen: Boolean = false
    @Volatile var error: String? = null
    @Volatile var httpStatus: Int? = null
    @Volatile var progress: Int = 0
    @Volatile var isLoading: Boolean = false
    @Volatile var isPageVisible: Boolean = false
    @Volatile var committedMainFrameUrl: String = ""
    @Volatile var activePreviewToken: String = ""
    @Volatile var activePreviewBaseDir: String = ""
    @Volatile var activeLocalPreviewResolver: BrowserLocalPreviewResolver? = null
    @Volatile var activeFrameDescriptor: String = "top"
    @Volatile var customViewportWidth: Int? = null
    @Volatile var customViewportHeight: Int? = null
    @Volatile var customUserAgent: String? = null
    @Volatile var desktopModeOverride: Boolean? = null

    fun clearPageState() {
        url = ""; previousUrl = ""; host = ""; title = ""; error = null; httpStatus = null
        progress = 0; isLoading = false; isPageVisible = false; committedMainFrameUrl = ""
        openedByWindowOpen = false
        activePreviewToken = ""; activePreviewBaseDir = ""; activeLocalPreviewResolver = null
        activeFrameDescriptor = "top"
        dialogs.dismissAll()
        devTools.clear()
    }

    fun markNavigationStarted(newUrl: String, newTitle: String = "") {
        if (url.isNotBlank() && url != newUrl) previousUrl = url
        url = newUrl; host = BrowserCookieIsolation.extractHost(newUrl); title = newTitle
        error = null; httpStatus = null; isLoading = true; isPageVisible = false; progress = 0
        activeFrameDescriptor = "top"
        dialogs.dismissAll()
        queue.signal()
    }

    fun markNavigationFinished(finalUrl: String, finalTitle: String) {
        url = finalUrl; host = BrowserCookieIsolation.extractHost(finalUrl); committedMainFrameUrl = finalUrl
        isPageVisible = true; title = finalTitle; isLoading = false; progress = 100
        queue.signal()
    }

    fun markPopupOpening(parent: WebView, popup: WebView) {
        parent.releaseWindowListeners()
        popupParent = parent; webView = popup; url = ""; title = ""; host = ""
        committedMainFrameUrl = ""; isPageVisible = false; isLoading = true; progress = 0
        error = null; httpStatus = null; activeFrameDescriptor = "top"
    }
}

internal data class BrowserTabCloseOutcome(val closedTabId: String, val newActiveTab: BrowserTabState, val remainingCount: Int)
internal data class BrowserLoadOutcome(val ok: Boolean, val code: String, val message: String)

internal class BrowserLoadWaiter {
    private val latch = CountDownLatch(1)
    @Volatile private var outcome: BrowserLoadOutcome? = null
    fun complete(value: BrowserLoadOutcome) {
        if (outcome != null) return
        synchronized(this) { if (outcome == null) { outcome = value; latch.countDown() } }
    }
    fun await(timeoutMs: Long): BrowserLoadOutcome? = if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) outcome else null
}

internal class BrowserSessionFailure(
    val code: String,
    override val message: String,
    val status: String = "error",
) : RuntimeException(message)

/** Multi-tab state and WebView container lifecycle manager (`tab_1..tab_N`, capped at [MAX_TABS_CEILING]). */
internal class BrowserTabManager(private val explicitMaxTabs: Int? = null) {
    constructor(maxTabs: Int) : this(explicitMaxTabs = maxTabs)

    val maxTabs: Int
        get() = (explicitMaxTabs ?: configuredMaxTabs).coerceIn(1, MAX_TABS_CEILING)

    init {
        if (explicitMaxTabs != null) {
            require(explicitMaxTabs in 1..MAX_TABS_CEILING) { "maxTabs must be in 1..$MAX_TABS_CEILING" }
        }
    }

    private val lock = Any()
    private val tabs = mutableListOf<BrowserTabState>()
    private var nextSequence = 1

    @Volatile var activeTabId: String = FIRST_TAB_ID; private set
    @Volatile var attachedContainer: ViewGroup? = null; private set

    init {
        val initial = BrowserTabState(allocateTabIdLocked())
        tabs.add(initial)
        activeTabId = initial.tabId
    }

    fun activeTab(): BrowserTabState = synchronized(lock) { tabs.firstOrNull { it.tabId == activeTabId } ?: tabs.first() }
    fun getTab(tabId: String): BrowserTabState? = synchronized(lock) { tabs.firstOrNull { it.tabId == tabId } }
    fun findTabByWebView(view: WebView?): BrowserTabState? =
        if (view == null) null else synchronized(lock) { tabs.firstOrNull { it.webView === view || it.popupParent === view } }
    fun tabCount(): Int = synchronized(lock) { tabs.size }
    fun allTabs(): List<BrowserTabState> = synchronized(lock) { tabs.toList() }

    fun createTab(initialUrl: String = "", switchTo: Boolean = true): Result<BrowserTabState> = synchronized(lock) {
        if (tabs.size >= maxTabs) return Result.failure(IllegalStateException("最多同时打开 $maxTabs 个标签页"))
        val tab = BrowserTabState(allocateTabIdLocked())
        if (initialUrl.isNotBlank()) { tab.url = initialUrl; tab.host = BrowserCookieIsolation.extractHost(initialUrl) }
        tabs.add(tab)
        if (switchTo) activeTabId = tab.tabId
        Result.success(tab)
    }

    fun switchTab(tabId: String): Pair<BrowserTabState, BrowserTabState>? = synchronized(lock) {
        val target = tabs.firstOrNull { it.tabId == tabId } ?: return null
        val previous = tabs.firstOrNull { it.tabId == activeTabId } ?: target
        activeTabId = target.tabId
        previous to target
    }

    fun closeTab(tabId: String, destroyTab: (BrowserTabState) -> Unit = ::destroyTabWebViews): BrowserTabCloseOutcome? {
        val (removed, nextActive, remaining) = synchronized(lock) {
            val index = tabs.indexOfFirst { it.tabId == tabId }
            if (index < 0) return null
            val target = tabs.removeAt(index)
            val active = if (tabs.isEmpty()) {
                BrowserTabState(allocateTabIdLocked()).also { tabs.add(it); activeTabId = it.tabId }
            } else if (activeTabId == target.tabId) {
                tabs[(index - 1).coerceAtLeast(0)].also { activeTabId = it.tabId }
            } else {
                tabs.firstOrNull { it.tabId == activeTabId } ?: tabs.first().also { activeTabId = it.tabId }
            }
            Triple(target, active, tabs.size)
        }
        destroyTab(removed)
        return BrowserTabCloseOutcome(removed.tabId, nextActive, remaining)
    }

    fun resetAll(destroyTab: (BrowserTabState) -> Unit = ::destroyTabWebViews): BrowserTabState {
        val existing = synchronized(lock) {
            val snapshot = tabs.toList()
            tabs.clear(); nextSequence = 1
            val fresh = BrowserTabState(allocateTabIdLocked())
            tabs.add(fresh); activeTabId = fresh.tabId
            snapshot
        }
        existing.forEach(destroyTab)
        return activeTab()
    }

    fun attachContainer(container: ViewGroup, hostContext: Context) {
        attachedContainer?.takeIf { it !== container }?.let { previous ->
            activeTab().webView?.releaseWindowListeners()
            previous.removeAllViews()
        }
        attachedContainer = container
        val active = activeTab()
        active.contextWrapper?.baseContext = hostContext
        val view = active.webView
        if (view != null) attachWebView(view, container) else container.removeAllViews()
    }

    fun swapVisibleTab(previous: BrowserTabState?, next: BrowserTabState, appContext: Context?) {
        val container = attachedContainer ?: return
        if (previous != null && previous !== next) {
            previous.webView?.let { oldView ->
                oldView.releaseWindowListeners()
                runCatching { oldView.onPause() }
                if (oldView.parent === container) container.removeView(oldView)
            }
            appContext?.let { previous.contextWrapper?.baseContext = it }
        }
        next.contextWrapper?.baseContext = container.context
        val nextView = next.webView
        if (nextView != null) { attachWebView(nextView, container); runCatching { nextView.onResume() } }
        else container.removeAllViews()
    }

    fun detachContainer(container: ViewGroup, appContext: Context?): Boolean {
        if (attachedContainer !== container) return false
        val active = activeTab()
        active.webView?.let { view ->
            view.releaseWindowListeners()
            runCatching { view.onPause() }
            if (view.parent === container) container.removeView(view)
        }
        appContext?.let { active.contextWrapper?.baseContext = it }
        attachedContainer = null
        return true
    }

    fun closePopup(tab: BrowserTabState, cancelRequests: () -> Unit): Boolean {
        val parent = tab.popupParent ?: return false
        val child = tab.webView ?: return false
        tab.popupParent = null; tab.webView = parent
        cancelRequests()
        (child.parent as? ViewGroup)?.removeView(child)
        child.releaseWindowListeners()
        child.destroy()
        if (tab.tabId == activeTabId) attachedContainer?.let { attachWebView(parent, it) }
        tab.url = parent.url.orEmpty(); tab.host = BrowserCookieIsolation.extractHost(tab.url)
        tab.title = parent.title.orEmpty(); tab.progress = parent.progress
        tab.isLoading = tab.progress < 100; tab.isPageVisible = !tab.isLoading && tab.url.isNotBlank()
        tab.committedMainFrameUrl = if (tab.isPageVisible) tab.url else ""
        tab.httpStatus = null; tab.error = null
        return true
    }

    fun buildSnapshot(
        isUserControlling: Boolean,
        lastAgentRunId: String?,
        lastAgentToolCallId: String?,
        desktopMode: Boolean,
        isAgentTakeover: Boolean = false,
    ): BrowserSessionSnapshot {
        val active = activeTab()
        val view = active.webView
        val available = view != null && active.url.isNotBlank()
        return BrowserSessionSnapshot(
            available = available,
            url = if (available) active.url else "",
            displayUrl = if (available) active.url else "",
            host = if (available) active.host else "",
            title = safeTitle(active.title),
            isLoading = active.isLoading,
            isPageVisible = active.isPageVisible,
            hasCommittedPage = active.committedMainFrameUrl.isNotBlank(),
            progress = active.progress.coerceIn(0, 100),
            canGoBack = active.popupParent != null || runCatching { view?.canGoBack() == true }.getOrDefault(false),
            canGoForward = runCatching { view?.canGoForward() == true }.getOrDefault(false),
            error = active.error,
            isUserControlling = isUserControlling,
            lastAgentRunId = lastAgentRunId,
            lastAgentToolCallId = lastAgentToolCallId,
            desktopMode = active.desktopModeOverride ?: desktopMode,
            activeTabId = activeTabId,
            tabs = summaries(::safeTitle),
            networkErrorCount = active.devTools.networkErrorCount,
            consoleErrorCount = active.devTools.consoleErrorCount,
            isAgentTakeover = isAgentTakeover,
        )
    }

    fun buildEnvelope(action: String, ok: Boolean, status: String, snapshot: BrowserSessionSnapshot, tab: BrowserTabState = activeTab()): JSONObject {
        val errors = tab.devTools.snapshotConsole(errorsOnly = true, limit = 5)
        return JSONObject()
            .put("ok", ok).put("tool", "browser_use").put("action", action).put("status", status)
            .put("active_tab_id", activeTabId).put("tab_id", tab.tabId)
            .put("url", tab.url).put("display_url", tab.url).put("host", tab.host)
            .put("title", safeTitle(tab.title)).put("is_loading", tab.isLoading)
            .put("can_go_back", if (tab.tabId == activeTabId) snapshot.canGoBack else false)
            .put("can_go_forward", if (tab.tabId == activeTabId) snapshot.canGoForward else false)
            .put("console_error_count", tab.devTools.consoleErrorCount)
            .put("network_error_count", tab.devTools.networkErrorCount)
            .also { json ->
                tab.httpStatus?.let { json.put("http_status", it) }
                if (tab.activeFrameDescriptor != "top") json.put("active_frame", tab.activeFrameDescriptor)
                if (tab.dialogs.hasPending()) json.put("pending_dialogs", tab.dialogs.pendingToJson())
                if (errors.isNotEmpty()) json.put("recent_console_errors", JSONArray(errors.map { "[L${it.line}] ${it.message}" }))
            }
    }

    fun summaries(titleCleaner: (String) -> String = ::safeTitle): List<BrowserTabSummary> = synchronized(lock) {
        tabs.map { tab ->
            BrowserTabSummary(
                tabId = tab.tabId, title = titleCleaner(tab.title), url = tab.url,
                active = tab.tabId == activeTabId, loading = tab.isLoading,
                consoleErrorCount = tab.devTools.consoleErrorCount, networkErrorCount = tab.devTools.networkErrorCount,
            )
        }
    }

    fun summariesJson(titleCleaner: (String) -> String = ::safeTitle): JSONArray =
        JSONArray().apply { summaries(titleCleaner).forEach { put(it.toJson()) } }

    private fun allocateTabIdLocked(): String = "tab_${nextSequence++}"

    companion object {
        const val MAX_TABS = 8
        const val MAX_TABS_CEILING = 24
        @Volatile var configuredMaxTabs: Int = MAX_TABS
        const val FIRST_TAB_ID = "tab_1"
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private const val OFFSCREEN_MAX_WIDTH = 1_280
        private const val OFFSCREEN_MAX_HEIGHT = 2_400
        private const val PREVIEW_MAX_WIDTH = 480
        private const val PREVIEW_MAX_HEIGHT = 900
        private const val PREVIEW_QUALITY = 60

        fun safeTitle(value: String): String =
            value.filterNot(Char::isISOControl).replace(Regex("\\s+"), " ").trim().take(160)

        /** Strips the Android WebView `; wv)` marker cleanly for stealth/standard browser UAs. */
        fun stripWebViewUaToken(userAgent: String): String =
            userAgent
                .replace("; wv)", ")")
                .replace(Regex("""\s+Version/\d+(?:\.\d+)*\s+"""), " ")
                .trim()

        fun attachWebView(view: WebView, container: ViewGroup) {
            view.setLayerType(View.LAYER_TYPE_NONE, null)
            view.isLongClickable = true; view.isFocusableInTouchMode = true
            (view.parent as? ViewGroup)?.takeIf { it !== container }?.removeView(view)
            if (view.parent == null) {
                container.removeAllViews()
                container.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }

        fun layoutOffscreen(
            view: WebView,
            appContext: Context?,
            customWidth: Int? = null,
            customHeight: Int? = null,
        ) {
            if (customWidth == null && customHeight == null && view.width > 0 && view.height > 0) return
            val metrics = appContext?.resources?.displayMetrics
            val width = customWidth?.coerceIn(BrowserCaptureHelper.MIN_VIEWPORT_WIDTH, BrowserCaptureHelper.MAX_VIEWPORT_WIDTH)
                ?: metrics?.widthPixels?.coerceIn(720, OFFSCREEN_MAX_WIDTH)
                ?: return
            val height = customHeight?.coerceIn(BrowserCaptureHelper.MIN_VIEWPORT_HEIGHT, BrowserCaptureHelper.MAX_VIEWPORT_HEIGHT)
                ?: metrics?.heightPixels?.coerceIn(1_280, OFFSCREEN_MAX_HEIGHT)
                ?: return
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
        }

        fun destroyTabWebViews(tab: BrowserTabState) {
            tab.dialogs.dismissAll()
            listOfNotNull(tab.webView, tab.popupParent).distinct().forEach { view ->
                (view.parent as? ViewGroup)?.removeView(view)
                view.releaseWindowListeners()
                runCatching { view.stopLoading() }; runCatching { view.clearHistory() }
                runCatching { view.clearFormData() }; runCatching { view.destroy() }
            }
            tab.webView = null; tab.popupParent = null; tab.contextWrapper = null; tab.clearPageState()
        }

        @SuppressLint("SetJavaScriptEnabled")
        fun configureWebView(
            view: WebView, desktopMode: Boolean, onDefaultUa: (String) -> Unit,
            client: WebViewClient, chrome: WebChromeClient,
            onDownload: (String, String?, String?, String?, Long) -> Unit,
        ): WebView = view.apply {
            setBackgroundColor(Color.WHITE); isLongClickable = true; isFocusable = true; isFocusableInTouchMode = true
            setOnLongClickListener { false }
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            settings.allowFileAccess = false; settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = true; settings.setSupportMultipleWindows(true)
            settings.mediaPlaybackRequiresUserGesture = true; settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.safeBrowsingEnabled = true; settings.useWideViewPort = true; settings.loadWithOverviewMode = true
            settings.setSupportZoom(true); settings.builtInZoomControls = true; settings.displayZoomControls = false
            val rawUa = settings.userAgentString.orEmpty()
            val cleanDefaultUa = stripWebViewUaToken(rawUa)
            onDefaultUa(cleanDefaultUa)
            if (desktopMode) {
                settings.userAgentString = DESKTOP_USER_AGENT
            } else if (cleanDefaultUa.isNotEmpty() && cleanDefaultUa != rawUa) {
                settings.userAgentString = cleanDefaultUa
            }
            setDownloadListener { url, ua, disp, mime, len -> onDownload(url, ua, disp, mime, len) }
            webViewClient = client; webChromeClient = chrome
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        }

        fun drawViewportBitmap(view: WebView, appContext: Context?, preview: Boolean): Bitmap {
            layoutOffscreen(view, appContext)
            val sourceWidth = view.width.coerceAtLeast(1); val sourceHeight = view.height.coerceAtLeast(1)
            val scale = if (preview) minOf(1f, PREVIEW_MAX_WIDTH.toFloat() / sourceWidth, PREVIEW_MAX_HEIGHT.toFloat() / sourceHeight) else 1f
            val captured = Bitmap.createBitmap((sourceWidth * scale).roundToInt().coerceAtLeast(1), (sourceHeight * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                Canvas(captured).also { canvas ->
                    if (preview) { canvas.drawColor(Color.WHITE); canvas.scale(scale, scale) }
                    view.draw(canvas)
                }
                return captured
            } catch (failure: Throwable) { captured.recycle(); throw failure }
        }

        fun encodeViewportBitmap(bitmap: Bitmap, preview: Boolean): BrowserImage = try {
            if (preview) {
                val bytes = ByteArrayOutputStream().use { s -> check(bitmap.compress(Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, s)); s.toByteArray() }
                BrowserImage("data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP), "image/jpeg", bytes.size, bitmap.width, bitmap.height)
            } else {
                val bytes = encodeAgentScreenPng(bitmap)
                BrowserImage("data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP), "image/png", bytes.size, bitmap.width, bitmap.height)
            }
        } finally { bitmap.recycle() }
    }
}

private fun WebView.releaseWindowListeners() {
    setOnLongClickListener(null)
    setFindListener(null)
    clearMatches()
}
