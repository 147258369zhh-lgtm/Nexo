package io.github.mangi.nexo.agent.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.mangi.nexo.agent.accessibility.MainThreadCallGate
import io.github.mangi.nexo.agent.tool.requiredText
import java.io.File
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject

/** 同一会话内由 Agent 与用户共享的多标签浏览器会话，支持每标签并发锁、离屏多标签运行与一键前台接管。 */
@SuppressLint("StaticFieldLeak")
class AgentBrowserSession(
    private val onIdle: () -> Unit = {},
    private val isDataClearing: () -> Boolean = { false },
    private val launchUserWindow: ((Context) -> Unit)? = null,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val operationLock = ReentrantLock()
    private val registryLock = ReentrantLock()
    private val tabLocks = ConcurrentHashMap<String, ReentrantLock>().apply { put(FIRST_TAB_ID, operationLock) }
    private val interrupted = AtomicBoolean(false)
    private val operationEpoch = AtomicLong(0L)
    private val tabManager = BrowserTabManager()
    private val fileTransferBridge = BrowserFileTransferBridge()
    private val blobDownloadBridge = BrowserBlobDownloadBridge(fileTransferBridge) {
        appContext?.let { File(it.filesDir, "browser-downloads") }
    }
    private val mutableSnapshots = MutableStateFlow(BrowserSessionSnapshot())
    val snapshots: StateFlow<BrowserSessionSnapshot> = mutableSnapshots.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var workspaceRootDir: File? = null
    @Volatile private var webView: WebView? = null
    @Volatile private var currentUrl: String = ""
    @Volatile private var lastSyncedWebView: WebView? = null
    @Volatile private var lastSyncedUrl: String = ""
    private var interactionHost: BrowserUserInteractionHost? = null
    private var hostForeground = false
    private var userHandoffGeneration = 0L

    @Volatile private var userControlActive: Boolean = false
    @Volatile private var agentTakeoverPending: Boolean = false
    @Volatile private var desktopModeEnabled: Boolean = false
    @Volatile private var defaultUserAgent: String = ""
    @Volatile private var activeActionIsUserInitiated: Boolean = false
    @Volatile private var activeOperationEpoch: Long = 0L
    @Volatile private var lastAgentToolCallId: String? = null
    @Volatile private var lastAgentRunId: String? = null
    @Volatile private var activeAgentRunId: String? = null
    @Volatile private var closed = false

    fun initialize(context: Context) {
        if (appContext == null) synchronized(this) { if (appContext == null) appContext = context.applicationContext }
    }

    internal fun lockForTab(tabId: String): ReentrantLock = tabLocks.computeIfAbsent(tabId) { ReentrantLock() }

    fun setDownloadRootDir(dir: File) = fileTransferBridge.setDownloadRootDir(dir)
    fun setWorkspaceRootDir(dir: File) { workspaceRootDir = dir.canonicalFile }
    fun setAllowedUploadRoots(roots: List<File>) = fileTransferBridge.setAllowedUploadRoots(roots)
    fun setUploadUriProvider(provider: ((File) -> Uri?)?) = fileTransferBridge.setUploadUriProvider(provider)
    fun setOnDownloadCompletedListener(listener: ((BrowserDownloadRecord) -> Unit)?) = fileTransferBridge.setOnDownloadCompletedListener(listener)
    fun setUserDownloadListener(listener: ((BrowserDownloadRecord) -> Unit)?) = fileTransferBridge.setUserDownloadListener(listener)
    fun ensureDefaultDownloadDir(context: Context) {
        if (fileTransferBridge.getDownloadRootDir() == null) fileTransferBridge.setDownloadRootDir(File(context.applicationContext.filesDir, "browser-downloads"))
    }
    fun getDownloads(limit: Int = 50): List<BrowserDownloadRecord> = fileTransferBridge.snapshotDownloads(limit)
    fun getCookieSummary(url: String? = null): BrowserCookieSummary = BrowserCookieIsolation.extractCookieSummary(url ?: tabManager.activeTab().url)
    fun withActiveWebViewOnMain(block: (WebView?) -> Unit) = runOnMain { block(tabManager.activeTab().webView) }
    fun execute(
        context: Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit = {},
        localPreviewResolver: BrowserLocalPreviewResolver? = null,
    ): BrowserToolResult {
        if (!args.optString("action").trim().equals("open_for_user", ignoreCase = true)) agentTakeoverPending = false
        val result = executeInternal(context, args, false, runId, checkCancellation, localPreviewResolver)
        if (runCatching { JSONObject(result.content).optBoolean("ok", false) }.getOrDefault(false) && toolCallId.isNotBlank()) {
            runCatching { callOnMain { lastAgentRunId = runId.takeIf(String::isNotBlank); lastAgentToolCallId = toolCallId; publishSnapshotOnMain() } }
        }
        return result
    }

    fun loadUrlFromUser(context: Context, url: String): BrowserToolResult {
        initialize(context)
        if (closed) return errorResult("navigate", "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
        if (isDataClearing()) return errorResult("navigate", "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
        val validated = BrowserUrlValidator.validateNavigationUrl(BrowserCookieIsolation.normalizeBareAddress(url))
            .getOrElse { return failureResult("navigate", it) }
        val tab = callOnMain(timeoutMs = WEBVIEW_START_TIMEOUT_MS) {
            syncMirrorFromReflection()
            tabManager.activeTab().also { active ->
                BrowserNavigationPolicy.prepareUserLoadOnMain(
                    active, ensureWebViewOnMain(active), validated, active.tabId == tabManager.activeTabId,
                    ::syncMirrorToActiveTab, ::publishSnapshotOnMain,
                )
            }
        }
        return toolResult(baseEnvelope("navigate", true, "ok", tab))
    }

    fun navigateFromUser(context: Context, url: String): BrowserToolResult = loadUrlFromUser(context, url)

    fun createTab(context: Context, url: String? = null): BrowserToolResult {
        val args = JSONObject().put("action", "tab_new")
        url?.trim()?.takeIf(String::isNotBlank)?.let { args.put("url", BrowserCookieIsolation.normalizeBareAddress(it)) }
        return executeInternal(context, args, userInitiated = true)
    }

    fun switchTab(tabId: String): BrowserToolResult = executeUserTabAction("tab_switch", tabId)
    fun closeTab(tabId: String): BrowserToolResult = executeUserTabAction("tab_close", tabId)
    fun goBackFromUser(): BrowserToolResult = dispatchUserHistoryOrReload("go_back", -1)
    fun goForwardFromUser(): BrowserToolResult = dispatchUserHistoryOrReload("go_forward", 1)
    fun reloadFromUser(): BrowserToolResult = dispatchUserHistoryOrReload("reload", 0)
    fun stopLoadingFromUser(): BrowserToolResult {
        if (closed) return errorResult("stop", "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
        val tab = callOnMain { syncMirrorFromReflection(); tabManager.activeTab().also { BrowserNavigationPolicy.stopUserLoadingOnMain(it, ::publishSnapshotOnMain) } }
        return toolResult(baseEnvelope("stop", true, "ok", tab))
    }
    fun stopFromUser(): BrowserToolResult { interruptCurrentAction(force = true); return toolResult(baseEnvelope("stop", true, "ok")) }

    fun setDesktopModeFromUser(enabled: Boolean): BrowserToolResult = withAllTabLocks {
        if (closed) return@withAllTabLocks errorResult("desktop_mode", "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
        callOnMain {
            syncMirrorFromReflection(); desktopModeEnabled = enabled
            tabManager.allTabs().forEach { tab ->
                tab.desktopModeOverride = enabled
                tab.webView?.let { v ->
                    if (defaultUserAgent.isBlank()) defaultUserAgent = BrowserTabManager.stripWebViewUaToken(v.settings.userAgentString.orEmpty())
                    v.settings.userAgentString = if (enabled) BrowserTabManager.DESKTOP_USER_AGENT else defaultUserAgent
                }
            }
            tabManager.activeTab().let { if (it.url.isNotBlank()) it.webView?.reload() }
            publishSnapshotOnMain()
        }
        toolResult(baseEnvelope("desktop_mode", true, "ok").put("desktop_mode", desktopModeEnabled))
    }

    fun resetFromUser(): BrowserToolResult {
        val context = appContext ?: return errorResult("reset", "BROWSER_NOT_INITIALIZED", "浏览器尚未初始化")
        return try {
            withAllTabLocks {
                if (closed) return@withAllTabLocks errorResult("reset", "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
                interrupted.set(true)
                tabManager.allTabs().forEach { t ->
                    t.interrupted.set(true)
                    t.currentLoadWaiter?.complete(BrowserLoadOutcome(false, "CANCELLED", "操作已取消"))
                }
                callOnMain { resetAllTabsOnMain() }; initialize(context)
                toolResult(baseEnvelope("reset", true, "ok"))
            }
        } finally { onIdle() }
    }

    fun interruptAgentAction(runId: String? = null) {
        if (userControlActive) return
        val sessionMatches = runId.isNullOrBlank() || activeAgentRunId == runId
        val matchingTabs = tabManager.allTabs().filter { !it.activeActionIsUserInitiated && (runId.isNullOrBlank() || it.activeAgentRunId == runId) }
        if (!sessionMatches && matchingTabs.isEmpty()) return
        if (sessionMatches) { interruptCurrentAction(force = false); return }
        matchingTabs.forEach { tab ->
            tab.interrupted.set(true); tab.activeOperationEpoch = 0L; tab.navigationGeneration.incrementAndGet()
            tab.currentLoadWaiter?.complete(BrowserLoadOutcome(false, "CANCELLED", "操作已取消"))
            mainHandler.post { runCatching { tab.webView?.stopLoading() }; tab.isLoading = false; tab.isPageVisible = tab.committedMainFrameUrl.isNotBlank(); publishSnapshotOnMain() }
        }
    }

    private fun markInterruptedState(force: Boolean) {
        interrupted.set(true); operationEpoch.incrementAndGet(); activeOperationEpoch = 0L
        tabManager.allTabs().filter { force || !it.activeActionIsUserInitiated }.forEach { tab ->
            tab.interrupted.set(true); tab.activeOperationEpoch = 0L; tab.navigationGeneration.incrementAndGet()
            tab.currentLoadWaiter?.complete(BrowserLoadOutcome(false, "CANCELLED", "操作已取消"))
        }
    }

    private fun stopInterruptedTabsOnMain(force: Boolean) {
        syncMirrorFromReflection()
        tabManager.allTabs().filter { force || !it.activeActionIsUserInitiated }.forEach { tab ->
            runCatching { tab.webView?.stopLoading() }; tab.isLoading = false; tab.isPageVisible = tab.committedMainFrameUrl.isNotBlank()
        }
        publishSnapshotOnMain()
    }

    private fun interruptCurrentAction(force: Boolean) { if (force || !activeActionIsUserInitiated) { markInterruptedState(force); runOnMain { stopInterruptedTabsOnMain(force) } } }
    private fun interruptCurrentActionOnMain(force: Boolean) { if (force || !activeActionIsUserInitiated) { markInterruptedState(force); stopInterruptedTabsOnMain(force) } }

    fun attachTo(container: ViewGroup, hostContext: Context) {
        if (closed) return
        initialize(hostContext)
        val wasControlling = userControlActive; userControlActive = true
        runOnMain {
            if (!wasControlling) interruptCurrentActionOnMain(force = true)
            syncMirrorFromReflection()
            if (tabManager.attachedContainer != null && tabManager.attachedContainer !== container) cancelPageRequestsOnMain()
            tabManager.attachContainer(container, hostContext); publishSnapshotOnMain()
        }
    }

    fun detachFrom(container: ViewGroup) = runOnMain {
        syncMirrorFromReflection()
        if (tabManager.attachedContainer === container) {
            cancelPageRequestsOnMain()
            val wasControlling = userControlActive; userControlActive = false; agentTakeoverPending = false
            if (wasControlling) interruptCurrentActionOnMain(force = true)
            tabManager.detachContainer(container, appContext); publishSnapshotOnMain(); onIdle()
        }
    }

    fun bindInteractionHost(host: BrowserUserInteractionHost) = runOnMain {
        if (interactionHost !== host) interactionHost?.cancelPageRequests(); interactionHost = host
    }

    fun setHostForeground(host: BrowserUserInteractionHost, foreground: Boolean) = runOnMain {
        if (interactionHost !== host) return@runOnMain
        syncMirrorFromReflection(); hostForeground = foreground
        val view = tabManager.activeTab().webView
        if (foreground) view?.onResume() else { interactionHost?.cancelMediaPermission(); view?.onPause(); CookieManager.getInstance().flush() }
    }

    fun unbindInteractionHost(host: BrowserUserInteractionHost) = runOnMain {
        if (interactionHost !== host) return@runOnMain
        cancelPageRequestsOnMain(); interactionHost = null; hostForeground = false
    }

    internal fun releaseIdlePage(dispose: Boolean = false): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (userControlActive) return false
        val acquired = tryLockAllOnMain() ?: return false
        return try { if (dispose) closed = true; resetAllTabsOnMain(); true } finally { acquired.asReversed().forEach(ReentrantLock::unlock) }
    }

    fun capturePreview(): BrowserImage? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val tab = tabManager.activeTab()
        val view = tab.webView ?: webView ?: return null
        if (tab.url.ifBlank { currentUrl }.isBlank()) return null
        return runCatching { captureViewport(view, preview = true) }.getOrNull()
    }

    private fun dispatchUserHistoryOrReload(action: String, delta: Int): BrowserToolResult {
        if (closed) return errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
        if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
        return callOnMain {
            syncMirrorFromReflection()
            val tab = tabManager.activeTab()
            val failure = BrowserNavigationPolicy.dispatchUserHistoryOrReloadOnMain(tab, delta, ::closePopupOnMain, ::publishSnapshotOnMain)
            if (failure != null) errorResult(action, failure.first, failure.second, tab = tab)
            else toolResult(baseEnvelope(action, true, "ok", tab))
        }
    }

    private fun executeUserTabAction(action: String, tabId: String): BrowserToolResult {
        if (Looper.myLooper() == Looper.getMainLooper()) return errorResult(action, "MAIN_THREAD_CALL", "浏览器操作不能阻塞主线程")
        val args = JSONObject().put("action", action).put("tab_id", tabId)
        return registryLock.withLock {
            if (closed) return@withLock errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
            runCatching { if (action == "tab_switch") tabSwitch(args) else tabCloseLocked(args) }.getOrElse { failureResult(action, it) }
        }
    }

    private fun executeInternal(
        context: Context, args: JSONObject, userInitiated: Boolean, agentRunId: String? = null,
        checkCancellation: () -> Unit = {}, localPreviewResolver: BrowserLocalPreviewResolver? = null,
    ): BrowserToolResult {
        initialize(context)
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        if (action !in BrowserSessionActionHelper.SUPPORTED_ACTIONS) return errorResult(action.ifBlank { "unknown" }, "INVALID_ACTION", "浏览器 action 无效或缺失")
        if (Looper.myLooper() == Looper.getMainLooper()) return errorResult(action, "MAIN_THREAD_CALL", "浏览器操作不能阻塞主线程")
        checkCancellation()
        if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")

        // Tab-registry actions coordinate via lightweight registryLock without blocking unrelated tabs.
        if (action in BrowserSessionActionHelper.REGISTRY_ACTIONS) {
            return executeRegistryAction(action, args, userInitiated, agentRunId, checkCancellation)
        }
        val explicitTabId = args.optString("tab_id").trim().takeIf(String::isNotEmpty)
        val targetTab = explicitTabId?.let { id ->
            tabManager.getTab(id) ?: return errorResult(action, "TAB_NOT_FOUND", "找不到标签页：$id")
        } ?: tabManager.activeTab()
        val tabLock = lockForTab(targetTab.tabId)
        while (!tabLock.tryLock(100L, TimeUnit.MILLISECONDS)) checkCancellation()
        return try {
            checkCancellation()
            if (closed) return errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
            if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
            if (!userInitiated && userControlActive) {
                return errorResult(action, "USER_CONTROL_ACTIVE", "用户正在接管浏览器，请等待用户离开浏览器页面后再继续", "blocked")
            }
            runWithTabEpoch(targetTab, userInitiated, agentRunId, checkCancellation) {
                callOnMain { syncMirrorFromReflection(); targetTab.error = null; publishSnapshotOnMain() }
                runCatching { BrowserSessionActionHelper.dispatch(actionHost, action, args, targetTab, localPreviewResolver) }.getOrElse { failureResult(action, it, targetTab) }
            }
        } finally { tabLock.unlock(); onIdle() }
    }

    private fun executeRegistryAction(
        action: String, args: JSONObject, userInitiated: Boolean, agentRunId: String?, checkCancellation: () -> Unit,
    ): BrowserToolResult {
        if (action == "tab_list") {
            if (closed) return errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
            if (!userInitiated && userControlActive) return errorResult(action, "USER_CONTROL_ACTIVE", "用户正在接管浏览器，请等待用户离开浏览器页面后再继续", "blocked")
            return toolResult(baseEnvelope(action, true, "ok").put("tab_count", tabManager.tabCount()).put("max_tabs", tabManager.maxTabs).put("tabs", tabManager.summariesJson()))
        }
        if (action == "tab_new") {
            val initialUrl = args.optString("url").trim()
            if (initialUrl.isNotEmpty()) {
                BrowserUrlValidator.validateNavigationUrl(initialUrl).onFailure { return failureResult(action, it) }
            }
            while (!registryLock.tryLock(100L, TimeUnit.MILLISECONDS)) checkCancellation()
            val created: BrowserTabState = try {
                checkCancellation()
                if (closed) return errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
                if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
                if (!userInitiated && userControlActive) return errorResult(action, "USER_CONTROL_ACTIVE", "用户正在接管浏览器，请等待用户离开浏览器页面后再继续", "blocked")
                val previous = tabManager.activeTab()
                val next = tabManager.createTab(switchTo = true).getOrElse {
                    return errorResult(action, "TAB_LIMIT_REACHED", it.message ?: "标签页数量已达上限")
                }
                callOnMain { tabManager.swapVisibleTab(previous, next, appContext); syncMirrorToActiveTab(); publishSnapshotOnMain() }
                next
            } finally { registryLock.unlock() }
            if (initialUrl.isEmpty()) {
                onIdle()
                return toolResult(baseEnvelope("tab_new", true, "ok", created).put("tab_id", created.tabId).put("tab_count", tabManager.tabCount()).put("tabs", tabManager.summariesJson()))
            }
            val newLock = lockForTab(created.tabId)
            while (!newLock.tryLock(100L, TimeUnit.MILLISECONDS)) checkCancellation()
            return try {
                runWithTabEpoch(created, userInitiated, agentRunId, checkCancellation) {
                    val loaded = runCatching { loadUrlAndAwait("tab_new", initialUrl, args, created) }.getOrElse { return@runWithTabEpoch failureResult(action, it, created) }
                    toolResult(JSONObject(loaded.content).put("tab_id", created.tabId).put("tab_count", tabManager.tabCount()).put("tabs", tabManager.summariesJson()))
                }
            } finally { newLock.unlock(); onIdle() }
        }
        while (!registryLock.tryLock(100L, TimeUnit.MILLISECONDS)) checkCancellation()
        return try {
            checkCancellation()
            if (closed) return errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
            if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
            if (!userInitiated && userControlActive) return errorResult(action, "USER_CONTROL_ACTIVE", "用户正在接管浏览器，请等待用户离开浏览器页面后再继续", "blocked")
            val active = tabManager.activeTab()
            runWithTabEpoch(active, userInitiated, agentRunId, checkCancellation) {
                runCatching {
                    when (action) {
                        "tab_switch" -> tabSwitch(args)
                        "tab_close" -> tabCloseLocked(args)
                        "open_for_user" -> openForUser(active)
                        else -> throw BrowserSessionFailure("INVALID_ACTION", "浏览器 action 无效")
                    }
                }.getOrElse { failureResult(action, it, active) }
            }
        } finally { registryLock.unlock(); onIdle() }
    }

    private inline fun <T> runWithTabEpoch(
        tab: BrowserTabState, userInitiated: Boolean, agentRunId: String?, checkCancellation: () -> Unit, block: () -> T,
    ): T {
        interrupted.set(false); tab.interrupted.set(false)
        val epoch = operationEpoch.incrementAndGet()
        tab.activeOperationEpoch = epoch; tab.activeActionIsUserInitiated = userInitiated
        tab.activeAgentRunId = agentRunId.takeUnless { userInitiated }
        if (tab.tabId == tabManager.activeTabId) {
            activeOperationEpoch = epoch; activeActionIsUserInitiated = userInitiated; activeAgentRunId = tab.activeAgentRunId
        }
        return try {
            checkCancellation()
            block()
        } finally {
            if (tab.activeOperationEpoch == epoch) tab.activeOperationEpoch = 0L
            tab.activeActionIsUserInitiated = false
            if (tab.activeAgentRunId == agentRunId) tab.activeAgentRunId = null
            if (activeOperationEpoch == epoch) activeOperationEpoch = 0L
            activeActionIsUserInitiated = false
            if (activeAgentRunId == agentRunId) activeAgentRunId = null
        }
    }

    private val actionHost = object : BrowserSessionActionHelper.Host {
        override val appContext: Context? get() = this@AgentBrowserSession.appContext
        override val workspaceRootDir: File? get() = this@AgentBrowserSession.workspaceRootDir
        override val defaultUserAgent: String get() = this@AgentBrowserSession.defaultUserAgent
        override val fileTransferBridge: BrowserFileTransferBridge get() = this@AgentBrowserSession.fileTransferBridge
        override fun isAttachedActiveTab(tab: BrowserTabState): Boolean = tabManager.attachedContainer != null && tab.tabId == tabManager.activeTabId
        override fun tabSummariesJson() = tabManager.summariesJson()
        override fun navigate(args: JSONObject, tab: BrowserTabState) = this@AgentBrowserSession.navigate(args, tab)
        override fun previewFile(args: JSONObject, resolver: BrowserLocalPreviewResolver?, tab: BrowserTabState) = this@AgentBrowserSession.previewFile(args, resolver, tab)
        override fun clickOnTab(args: JSONObject, tab: BrowserTabState) = this@AgentBrowserSession.clickOnTab(args, tab)
        override fun typeOnTab(args: JSONObject, tab: BrowserTabState) = this@AgentBrowserSession.typeOnTab(args, tab)
        override fun historyOrReload(action: String, delta: Int, tab: BrowserTabState) = this@AgentBrowserSession.historyOrReload(action, delta, tab)
        override fun dispatchBlobDownload(view: WebView, blobUrl: String, fileName: String, mimeType: String?) = this@AgentBrowserSession.dispatchBlobDownload(view, blobUrl, fileName, mimeType)
        override fun requirePage(tab: BrowserTabState): WebView = this@AgentBrowserSession.requirePage(tab)
        override fun ensureWebView(tab: BrowserTabState): WebView = this@AgentBrowserSession.ensureWebView(tab)
        override fun evaluate(tab: BrowserTabState, view: WebView, script: String): JSONObject = evaluateObject(tab, view, script)
        override fun captureViewport(view: WebView, preview: Boolean): BrowserImage = this@AgentBrowserSession.captureViewport(view, preview)
        override fun waitForPostAction(tab: BrowserTabState) = this@AgentBrowserSession.waitForPostAction(tab)
        override fun throwIfInterrupted(tab: BrowserTabState) = this@AgentBrowserSession.throwIfInterrupted(tab)
        override fun baseEnvelope(action: String, ok: Boolean, status: String, tab: BrowserTabState): JSONObject = this@AgentBrowserSession.baseEnvelope(action, ok, status, tab)
        override fun mergeValue(target: JSONObject, value: JSONObject): JSONObject = this@AgentBrowserSession.mergeValue(target, value)
        override fun toolResult(envelope: JSONObject, images: List<BrowserImage>): BrowserToolResult = this@AgentBrowserSession.toolResult(envelope, images)
        override fun <T> callOnMain(block: () -> T): T = this@AgentBrowserSession.callOnMain(block = block)
        override fun bootstrapDevToolsOnMain(tab: BrowserTabState, view: WebView) { this@AgentBrowserSession.callOnMain { view.evaluateJavascript(devToolsBootstrapFor(tab), null) } }
        override fun publishSnapshotOnMain() = this@AgentBrowserSession.publishSnapshotOnMain()
    }

    private fun navigate(args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val validated = BrowserUrlValidator.validateNavigationUrl(args.optString("url")).getOrThrow()
        tab.apply { activePreviewToken = ""; activePreviewBaseDir = ""; activeLocalPreviewResolver = null }
        return loadUrlAndAwait("navigate", validated, args, tab)
    }

    private fun previewFile(args: JSONObject, resolver: BrowserLocalPreviewResolver?, tab: BrowserTabState): BrowserToolResult {
        val previewUrl = fileTransferBridge.preparePreviewUrl(args, resolver, tab)
        return loadUrlAndAwait("preview_file", previewUrl, args, tab)
    }

    private fun loadUrlAndAwait(action: String, targetUrl: String, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = ensureWebView(tab)
        val epoch = tab.activeOperationEpoch
        val waiter = BrowserLoadWaiter().also { tab.currentLoadWaiter = it }
        val navTimeout = configuredNavigationTimeoutMs; val timeout = args.optLong("timeout_ms", navTimeout).coerceIn(500L, navTimeout)
        val generation = tab.navigationGeneration.incrementAndGet()
        tab.devTools.clear()
        callOnMain {
            requireActiveOperation(tab, epoch)
            if (tab.navigationGeneration.get() != generation) throw BrowserSessionFailure("NAVIGATION_SUPERSEDED", "页面导航已被新的操作替代", "cancelled")
            tab.markNavigationStarted(targetUrl)
            if (tab.tabId == tabManager.activeTabId) syncMirrorToActiveTab()
            publishSnapshotOnMain(); view.loadUrl(targetUrl)
        }
        val outcome = try {
            waiter.await(timeout) ?: run {
                tab.navigationGeneration.incrementAndGet()
                callOnMain {
                    view.stopLoading(); tab.isLoading = false; tab.isPageVisible = tab.committedMainFrameUrl.isNotBlank()
                    tab.error = "页面加载超时"; publishSnapshotOnMain()
                }
                throw BrowserSessionFailure("NAVIGATION_TIMEOUT", "页面加载超时", "timeout")
            }
        } finally { if (tab.currentLoadWaiter === waiter) tab.currentLoadWaiter = null }
        if (!outcome.ok) throw BrowserSessionFailure(outcome.code, outcome.message)
        throwIfInterrupted(tab)
        tab.httpStatus?.takeIf { it >= 400 }?.let { throw BrowserSessionFailure("HTTP_$it", "网页返回 HTTP $it") }
        return toolResult(baseEnvelope(action, true, "ok", tab).put("redirected", targetUrl != tab.url))
    }

    private fun tabSwitch(args: JSONObject): BrowserToolResult {
        val targetId = args.optString("tab_id").trim().ifEmpty { throw BrowserSessionFailure("INVALID_ARGUMENT", "tab_switch 缺少 tab_id") }
        val (previous, next) = tabManager.switchTab(targetId) ?: throw BrowserSessionFailure("TAB_NOT_FOUND", "找不到标签页：$targetId")
        callOnMain { tabManager.swapVisibleTab(previous, next, appContext); syncMirrorToActiveTab(); publishSnapshotOnMain() }
        return toolResult(baseEnvelope("tab_switch", true, "ok", next).put("tab_count", tabManager.tabCount()).put("tabs", tabManager.summariesJson()))
    }

    private fun tabCloseLocked(args: JSONObject): BrowserToolResult {
        val targetId = args.optString("tab_id").trim().ifEmpty { tabManager.activeTabId }
        val targetLock = lockForTab(targetId)
        return targetLock.withLock {
            val previous = tabManager.activeTab()
            val outcome = callOnMain {
                syncMirrorFromReflection()
                val closedOutcome = tabManager.closeTab(targetId) ?: throw BrowserSessionFailure("TAB_NOT_FOUND", "找不到标签页：$targetId")
                tabManager.swapVisibleTab(previous, closedOutcome.newActiveTab, appContext); syncMirrorToActiveTab(); publishSnapshotOnMain(); closedOutcome
            }
            if (targetId != FIRST_TAB_ID) tabLocks.remove(targetId, targetLock)
            toolResult(baseEnvelope("tab_close", true, "ok", outcome.newActiveTab).put("closed_tab_id", outcome.closedTabId).put("tab_count", outcome.remainingCount).put("tabs", tabManager.summariesJson()))
        }
    }

    private fun openForUser(tab: BrowserTabState): BrowserToolResult {
        val context = appContext ?: throw BrowserSessionFailure("BROWSER_NOT_INITIALIZED", "浏览器尚未初始化")
        val launch = launchUserWindow ?: throw BrowserSessionFailure("BROWSER_SESSION_NOT_SHARED", "当前浏览器未绑定可接管会话，请从当前对话重新打开浏览器")
        val epoch = tab.activeOperationEpoch
        callOnMain {
            requireActiveOperation(tab, epoch)
            val generation = ++userHandoffGeneration; userControlActive = true; agentTakeoverPending = true; publishSnapshotOnMain()
            try { launch(context) } catch (_: Exception) {
                userControlActive = tabManager.attachedContainer != null; agentTakeoverPending = false; publishSnapshotOnMain()
                throw BrowserSessionFailure("BROWSER_USER_HANDOFF_FAILED", "未能打开浏览器接管页面，请让用户从当前对话打开浏览器")
            }
            mainHandler.postDelayed({
                if (userHandoffGeneration == generation && tabManager.attachedContainer == null && userControlActive) {
                    userControlActive = false; publishSnapshotOnMain(); onIdle()
                }
            }, 15_000L)
        }
        return toolResult(
            baseEnvelope("open_for_user", true, "waiting_for_user", tab).put("requires_user_action", true).put("next_tool", "request_user_input")
                .put("message", "已请求打开当前会话浏览器。请立即调用 request_user_input，告知用户完成登录、授权或从浏览器菜单扫描二维码后返回对话并确认。用户接管期间不得继续操作网页；收到用户确认后再读取页面状态，禁止索要密码、验证码或登录Cookie。若系统未打开页面，请让用户从当前对话打开浏览器。"),
        )
    }

    private fun click(args: JSONObject): BrowserToolResult = clickOnTab(args, resolveTargetTab(args))

    private fun clickOnTab(args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val target = BrowserDomInspectScripts.parseTarget(args)
        val trusted = args.optBoolean("trusted", false)
        val view = requirePage(tab)
        val value = if (trusted) {
            val prepared = evaluateObject(tab, view, BrowserDomScripts.click(target.selector, target.x, target.y, ref = target.ref, prepareOnly = true))
            val cx = prepared.optDouble("click_x", (target.x ?: 0).toDouble()).toFloat()
            val cy = prepared.optDouble("click_y", (target.y ?: 0).toDouble()).toFloat()
            val (px, py) = callOnMain { BrowserCaptureHelper.dispatchTrustedClickOnMain(view, cx, cy) }
            prepared.put("trusted", true).put("touch_px_x", px.toInt()).put("touch_px_y", py.toInt())
        } else {
            evaluateObject(tab, view, BrowserDomScripts.click(target.selector, target.x, target.y, ref = target.ref))
        }
        waitForPostAction(tab)
        BrowserSessionActionHelper.drainDevTools(actionHost, tab, view)
        return toolResult(mergeValue(baseEnvelope("click", true, "ok", tab), value).put("side_effect", "possible"))
    }

    private fun type(args: JSONObject): BrowserToolResult = typeOnTab(args, resolveTargetTab(args))

    private fun typeOnTab(args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val inputText = args.requiredText("text")
        val submit = args.optBoolean("submit", false)
        val clear = args.optBoolean("clear", true)
        val target = BrowserDomInspectScripts.parseTarget(args)
        val view = requirePage(tab)
        val value = evaluateObject(tab, view, BrowserDomScripts.type(target.selector, target.x, target.y, inputText, submit, ref = target.ref, clear = clear))
        waitForPostAction(tab)
        return toolResult(mergeValue(baseEnvelope("type", true, "ok", tab), value).put("side_effect", if (submit) "possible" else "local_input"))
    }

    private fun historyOrReload(action: String, delta: Int, tab: BrowserTabState): BrowserToolResult {
        val view = requirePage(tab)
        if (delta < 0 && callOnMain { if (tab.webView === view && tab.popupParent != null && !view.canGoBack()) { closePopupOnMain(tab); true } else false }) {
            return toolResult(baseEnvelope(action, true, "ok", tab))
        }
        if (delta != 0 && !callOnMain { view.copyBackForwardList().let { (it.currentIndex + delta) in 0 until it.size } }) {
            throw BrowserSessionFailure("HISTORY_UNAVAILABLE", "当前没有可用的浏览记录")
        }
        val epoch = tab.activeOperationEpoch; val generation = tab.navigationGeneration.incrementAndGet()
        callOnMain {
            requireActiveOperation(tab, epoch)
            if (tab.navigationGeneration.get() != generation) return@callOnMain
            tab.isLoading = true; tab.isPageVisible = false; tab.progress = 0; publishSnapshotOnMain()
            when { delta < 0 -> view.goBack(); delta > 0 -> view.goForward(); else -> view.reload() }
        }
        waitForPostAction(tab)
        return toolResult(baseEnvelope(action, true, "ok", tab))
    }

    private fun dispatchBlobDownload(view: WebView, blobUrl: String, fileName: String, mimeType: String?) {
        val reqId = blobDownloadBridge.mintRequest(fileName, mimeType.orEmpty(), blobUrl)
        val script = BrowserSomScripts.readBlobToBridgeScript(reqId, blobUrl, fileName, mimeType.orEmpty(), BrowserFileTransferBridge.MAX_BLOB_DOWNLOAD_BYTES)
        runOnMain { runCatching { view.evaluateJavascript(script, null) } }
    }

    private fun resolveTargetTab(args: JSONObject): BrowserTabState =
        args.optString("tab_id").trim().takeIf(String::isNotEmpty)?.let { id ->
            tabManager.getTab(id) ?: throw BrowserSessionFailure("TAB_NOT_FOUND", "找不到标签页：$id")
        } ?: tabManager.activeTab()

    private fun requirePage(tab: BrowserTabState): WebView {
        val view = ensureWebView(tab)
        if (tab.url.isBlank()) throw BrowserSessionFailure("NO_PAGE", "当前没有网页，请先调用 navigate")
        throwIfInterrupted(tab)
        return view
    }

    private fun waitForPostAction(tab: BrowserTabState) {
        Thread.sleep(250L)
        val deadline = System.currentTimeMillis() + POST_ACTION_TIMEOUT_MS
        while (tab.isLoading && System.currentTimeMillis() < deadline) { throwIfInterrupted(tab); Thread.sleep(100L) }
        if (tab.isLoading) {
            tab.navigationGeneration.incrementAndGet(); mainHandler.post { runCatching { tab.webView?.stopLoading() } }
            throw BrowserSessionFailure("ACTION_TIMEOUT", "网页操作后的页面加载超时", "timeout")
        }
    }

    private fun ensureWebView(tab: BrowserTabState): WebView =
        tab.webView ?: callOnMain(timeoutMs = WEBVIEW_START_TIMEOUT_MS) { syncMirrorFromReflection(); ensureWebViewOnMain(tab) }

    private fun ensureWebViewOnMain(tab: BrowserTabState): WebView = tab.webView ?: run {
        BrowserCookieIsolation.requireMainBrowserProcess()
        val base = appContext ?: error("browser context unavailable")
        val container = tabManager.attachedContainer
        val wrapper = MutableContextWrapper(container?.context ?: base)
        val view = createSessionWebView(wrapper, tab)
        tab.contextWrapper = wrapper; tab.webView = view
        if (hostForeground && tab.tabId == tabManager.activeTabId) view.onResume()
        BrowserTabManager.layoutOffscreen(view, appContext, tab.customViewportWidth, tab.customViewportHeight)
        if (container != null && tab.tabId == tabManager.activeTabId) BrowserTabManager.attachWebView(view, container)
        syncMirrorToActiveTab(); publishSnapshotOnMain(); view
    }

    private fun createSessionWebView(context: Context, tab: BrowserTabState? = null): WebView {
        runCatching { onBeforeWebViewCreated?.invoke() }
        return WebView(context).let { view ->
        val effectiveDesktop = tab?.desktopModeOverride ?: desktopModeEnabled
        BrowserTabManager.configureWebView(
            view = view, desktopMode = effectiveDesktop,
            onDefaultUa = { ua -> if (defaultUserAgent.isBlank()) defaultUserAgent = ua },
            client = BrowserClient(), chrome = BrowserChrome(view),
            onDownload = { url, ua, disp, mime, len ->
                val trimmed = url.trim()
                if (trimmed.startsWith("blob:", ignoreCase = true)) {
                    val suggested = fileTransferBridge.extractDispositionFileName(disp) ?: "download"
                    dispatchBlobDownload(view, trimmed, suggested, mime)
                } else {
                    fileTransferBridge.enqueueDownload(
                        trimmed, ua, disp, mime, len, appContext?.let { File(it.filesDir, "browser-downloads") },
                        cookieProvider = { target -> runCatching { CookieManager.getInstance().getCookie(target) }.getOrNull() },
                    )
                }
            },
        ).also { configured ->
            tab?.customUserAgent?.takeIf(String::isNotBlank)?.let { configured.settings.userAgentString = it }
            runCatching { configured.addJavascriptInterface(blobDownloadBridge, BrowserBlobDownloadBridge.JS_BRIDGE_NAME) }
        }
        }
    }

    private fun devToolsBootstrapFor(tab: BrowserTabState): String = BrowserDomInspectScripts.devToolsBootstrap(
        captureBodies = tab.devTools.captureBodiesEnabled,
        capturePattern = tab.devTools.captureUrlPattern,
        maxBodyChars = tab.devTools.captureMaxBodyChars,
    )

    private fun resetAllTabsOnMain() {
        syncMirrorFromReflection(); cancelPageRequestsOnMain(); tabManager.resetAll()
        tabLocks.keys.filter { it != FIRST_TAB_ID }.forEach(tabLocks::remove)
        lastAgentRunId = null; lastAgentToolCallId = null; agentTakeoverPending = false; fileTransferBridge.clearArmedUpload()
        syncMirrorToActiveTab(); publishSnapshotOnMain()
    }

    private fun canShowUserPrompt(): Boolean =
        userControlActive && hostForeground && interactionHost != null && tabManager.attachedContainer != null && !isDataClearing()

    private fun cancelPageRequestsOnMain() {
        interactionHost?.cancelPageRequests()
        tabManager.activeTab().let { if (it.popupParent != null) closePopupOnMain(it) }
    }

    private fun closePopupOnMain(tab: BrowserTabState) {
        if (tabManager.closePopup(tab) { interactionHost?.cancelPageRequests() }) {
            syncMirrorToActiveTab(); publishSnapshotOnMain()
        }
    }

    private fun evaluateObject(tab: BrowserTabState, view: WebView, body: String): JSONObject {
        throwIfInterrupted(tab)
        val epoch = tab.activeOperationEpoch
        val future = CompletableFuture<String>()
        mainHandler.post {
            val owns = tabManager.findTabByWebView(view) != null || webView === view
            if (isDataClearing() || !owns || interrupted.get() || tab.interrupted.get() || tab.activeOperationEpoch != epoch || epoch == 0L) {
                future.completeExceptionally(BrowserSessionFailure("CANCELLED", "操作已取消", "cancelled"))
            } else {
                runCatching {
                    view.evaluateJavascript(BrowserDomScripts.wrap(body)) { raw ->
                        if (!isDataClearing() && !interrupted.get() && !tab.interrupted.get() && tab.activeOperationEpoch == epoch) future.complete(raw ?: "null")
                        else future.completeExceptionally(BrowserSessionFailure("CANCELLED", "操作已取消", "cancelled"))
                    }
                }.onFailure(future::completeExceptionally)
            }
        }
        val raw = try { future.get(JAVASCRIPT_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        catch (_: TimeoutException) {
            future.cancel(true)
            if (tab.activeOperationEpoch == epoch) { tab.interrupted.set(true); tab.activeOperationEpoch = 0L }
            mainHandler.post { runCatching { view.stopLoading() } }
            throw BrowserSessionFailure("SCRIPT_TIMEOUT", "网页响应超时", "timeout")
        } catch (error: ExecutionException) { throw error.cause ?: error }
        throwIfInterrupted(tab)
        return BrowserDomInspectScripts.decodeScriptEnvelope(raw)
            .getOrElse { throw BrowserSessionFailure("SCRIPT_FAILED", it.message ?: "网页元素操作失败") }
    }

    private fun captureViewport(view: WebView, preview: Boolean = false): BrowserImage =
        BrowserTabManager.encodeViewportBitmap(callOnMain { BrowserTabManager.drawViewportBitmap(view, appContext, preview) }, preview)

    private fun baseEnvelope(action: String, ok: Boolean, status: String, tab: BrowserTabState = tabManager.activeTab()): JSONObject =
        tabManager.buildEnvelope(action, ok, status, snapshots.value, tab)

    private fun mergeValue(target: JSONObject, value: JSONObject): JSONObject = target.apply { value.keys().forEach { put(it, value.opt(it)) } }
    private fun toolResult(envelope: JSONObject, images: List<BrowserImage> = emptyList()): BrowserToolResult = BrowserToolResult(BrowserPayloadLimiter.serialize(envelope), images)

    private fun failureResult(action: String, throwable: Throwable): BrowserToolResult = failureResult(action, throwable, tabManager.activeTab())

    private fun failureResult(action: String, throwable: Throwable, tab: BrowserTabState): BrowserToolResult {
        val failure = throwable as? BrowserSessionFailure
        val message = failure?.message ?: if (throwable is JSONException) throwable.message.orEmpty() else "浏览器操作失败"
        if (failure?.code !in setOf("CANCELLED", "USER_CONTROL_ACTIVE")) {
            runCatching { callOnMain { tab.apply { isLoading = false; isPageVisible = committedMainFrameUrl.isNotBlank(); error = message }; publishSnapshotOnMain() } }
        }
        return errorResult(action, failure?.code ?: if (throwable is JSONException) "INVALID_ARGUMENT" else "BROWSER_ERROR", message, failure?.status ?: "error", tab)
    }

    private fun errorResult(action: String, code: String, message: String, status: String = "error", tab: BrowserTabState = tabManager.activeTab()): BrowserToolResult =
        toolResult(baseEnvelope(action, false, status, tab).put("code", code).put("message", message))

    private fun syncMirrorFromReflection() {
        val active = tabManager.activeTab()
        if (webView !== lastSyncedWebView) { active.webView = webView; lastSyncedWebView = webView }
        if (currentUrl != lastSyncedUrl) { active.url = currentUrl; active.host = hostOf(currentUrl); lastSyncedUrl = currentUrl }
    }

    private fun syncMirrorToActiveTab() {
        val active = tabManager.activeTab()
        webView = active.webView; lastSyncedWebView = active.webView; currentUrl = active.url; lastSyncedUrl = active.url
    }

    private fun publishSnapshotOnMain() {
        syncMirrorFromReflection()
        mutableSnapshots.value = tabManager.buildSnapshot(userControlActive, lastAgentRunId, lastAgentToolCallId, desktopModeEnabled, agentTakeoverPending)
    }

    private fun throwIfInterrupted(tab: BrowserTabState) {
        if (isDataClearing() || interrupted.get() || tab.interrupted.get() || tab.activeOperationEpoch == 0L) {
            throw BrowserSessionFailure("CANCELLED", "操作已取消", "cancelled")
        }
    }

    private fun requireActiveOperation(tab: BrowserTabState, epoch: Long) {
        if (isDataClearing() || epoch == 0L || tab.activeOperationEpoch != epoch || interrupted.get() || tab.interrupted.get()) {
            throw BrowserSessionFailure("CANCELLED", "操作已取消", "cancelled")
        }
    }

    private fun setNavigationErrorOnMain(tab: BrowserTabState, code: String, message: String) {
        tab.navigationGeneration.incrementAndGet()
        tab.isLoading = false; tab.isPageVisible = tab.committedMainFrameUrl.isNotBlank(); tab.error = message
        tab.currentLoadWaiter?.complete(BrowserLoadOutcome(false, code, message)); publishSnapshotOnMain()
    }

    private inline fun <T> withAllTabLocks(block: () -> T): T = registryLock.withLock {
        val ids = (tabLocks.keys + tabManager.allTabs().map { it.tabId } + FIRST_TAB_ID).distinct().sorted()
        val acquired = mutableListOf<ReentrantLock>()
        try {
            ids.forEach { id -> lockForTab(id).also { it.lock(); acquired += it } }
            block()
        } finally {
            acquired.asReversed().forEach(ReentrantLock::unlock)
        }
    }

    private fun tryLockAllOnMain(): List<ReentrantLock>? {
        val acquired = mutableListOf<ReentrantLock>()
        if (!registryLock.tryLock()) return null
        acquired += registryLock
        val ids = (tabLocks.keys + tabManager.allTabs().map { it.tabId } + FIRST_TAB_ID).distinct().sorted()
        for (id in ids) {
            val l = lockForTab(id)
            if (!l.tryLock()) {
                acquired.asReversed().forEach(ReentrantLock::unlock)
                return null
            }
            acquired += l
        }
        return acquired
    }

    private fun <T> callOnMain(timeoutMs: Long = JAVASCRIPT_TIMEOUT_MS, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val future = CompletableFuture<T>(); val gate = MainThreadCallGate()
        val action = Runnable {
            if (gate.tryStart()) {
                try { future.complete(block()) } catch (failure: Throwable) { future.completeExceptionally(failure) } finally { gate.finish() }
            }
        }
        if (!mainHandler.post(action)) throw BrowserSessionFailure("MAIN_THREAD_UNAVAILABLE", "浏览器主线程不可用")
        return try { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (_: TimeoutException) {
            if (gate.cancelIfPending()) { mainHandler.removeCallbacks(action); throw BrowserSessionFailure("MAIN_THREAD_TIMEOUT", "浏览器主线程等待超时，本次操作未执行", "timeout") }
            throw BrowserSessionFailure("MAIN_THREAD_OUTCOME_UNKNOWN", "浏览器操作已开始但未及时返回；请先重新观察页面，勿重复提交", "timeout")
        } catch (interrupted: InterruptedException) {
            if (gate.cancelIfPending()) mainHandler.removeCallbacks(action); Thread.currentThread().interrupt(); throw interrupted
        } catch (error: ExecutionException) { throw error.cause ?: error }
    }

    private fun runOnMain(block: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block) }
    private fun hostOf(url: String): String = BrowserCookieIsolation.extractHost(url)
    private fun tabForCallback(view: WebView?): BrowserTabState? { syncMirrorFromReflection(); return tabManager.findTabByWebView(view)?.takeIf { it.webView === view } }

    private fun enqueueJsDialogOnMain(
        tab: BrowserTabState, type: String, url: String?, message: String?, defaultPrompt: String?,
        result: JsResult?, promptResult: JsPromptResult?,
    ): Boolean {
        if (canShowUserPrompt()) return false
        tab.dialogs.enqueue(
            type = type, url = url.orEmpty(), message = message.orEmpty(), defaultPrompt = defaultPrompt,
            result = result, promptResult = promptResult,
            scheduleAutoDismiss = { delayMs, action ->
                val task = Runnable { action() }
                mainHandler.postDelayed(task, delayMs)
                val cancel: () -> Unit = { mainHandler.removeCallbacks(task) }
                cancel
            },
        )
        publishSnapshotOnMain()
        return true
    }

    private inner class BrowserClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url?.toString().orEmpty()
            val tab = tabForCallback(view)
            return when (val decision = BrowserNavigationPolicy.decideUrlLoading(url, request.isForMainFrame, canShowUserPrompt(), tab?.popupParent != null)) {
                BrowserUrlLoadingDecision.Allow ->
                    if (request.isForMainFrame && BrowserCookieIsolation.isLoopbackOAuthCallback(request.url)) false
                    else super.shouldOverrideUrlLoading(view, request)
                BrowserUrlLoadingDecision.Block -> true
                is BrowserUrlLoadingDecision.LoadFallbackUrl -> { view.loadUrl(decision.url); true }
                is BrowserUrlLoadingDecision.OpenExternalScheme -> { interactionHost?.openExternalScheme(decision.url); true }
            }
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val url = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
            if (BrowserCookieIsolation.isForbiddenMainBrowserUrl(url)) return BrowserLocalPreviewPolicy.errorResponse(403, "Forbidden")
            val tab = tabManager.findTabByWebView(view) ?: tabManager.activeTab()
            if (request.url?.host.equals(BrowserLocalPreviewPolicy.PREVIEW_HOST, ignoreCase = true)) return BrowserLocalPreviewPolicy.interceptRequest(request, tab)
            BrowserAdBlockPolicy.interceptIfBlocked(request)?.let { return it }
            tab.devTools.recordNetwork(request.method.orEmpty().ifBlank { "GET" }, url, if (request.isForMainFrame) "document" else "subresource", request.isForMainFrame, initiator = "webview")
            return super.shouldInterceptRequest(view, request)
        }
        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            val tab = tabForCallback(view) ?: return
            if (tab.tabId == tabManager.activeTabId) interactionHost?.cancelPageRequests()
            tab.markNavigationStarted(url.orEmpty(), view.title.orEmpty())
            runCatching { view.evaluateJavascript(devToolsBootstrapFor(tab), null) }
            if (tab.tabId == tabManager.activeTabId) { syncMirrorToActiveTab(); publishSnapshotOnMain() }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            val tab = tabForCallback(view) ?: return
            tab.markNavigationFinished(url.orEmpty(), view.title.orEmpty())
            runCatching { view.evaluateJavascript(BrowserDomInspectScripts.NATIVE_SELECTION_SCRIPT, null) }
            runCatching { view.evaluateJavascript(devToolsBootstrapFor(tab), null) }
            CookieManager.getInstance().flush()
            if (tab.tabId == tabManager.activeTabId) syncMirrorToActiveTab()
            publishSnapshotOnMain(); tab.currentLoadWaiter?.complete(BrowserLoadOutcome(true, "OK", ""))
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            tabForCallback(view)?.let { it.committedMainFrameUrl = url.orEmpty(); it.isPageVisible = true; publishSnapshotOnMain() }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val tab = tabForCallback(view) ?: return
            tab.url = url.orEmpty(); tab.host = hostOf(tab.url); tab.title = view.title.orEmpty()
            if (tab.tabId == tabManager.activeTabId) syncMirrorToActiveTab(); publishSnapshotOnMain()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            tabForCallback(view)?.let { BrowserNavigationPolicy.handleReceivedErrorOnMain(it, request, error, ::setNavigationErrorOnMain, ::publishSnapshotOnMain) }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel(); tabForCallback(view)?.let { setNavigationErrorOnMain(it, "SSL_ERROR", "网站安全证书无效，已取消连接") }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            val tab = tabForCallback(view) ?: return
            tab.devTools.recordWebViewHttpError(request.method.orEmpty().ifBlank { "GET" }, request.url?.toString().orEmpty(), request.isForMainFrame, errorResponse.statusCode)
            if (request.isForMainFrame) {
                tab.httpStatus = errorResponse.statusCode
                if (!userControlActive && tab.currentLoadWaiter != null && errorResponse.statusCode >= 400) tab.error = "网页返回 HTTP ${errorResponse.statusCode}"
            }
            publishSnapshotOnMain()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val tab = tabForCallback(view) ?: return true
            mainHandler.post {
                if (tab.webView === view) {
                    BrowserTabManager.destroyTabWebViews(tab); tab.error = "网页渲染进程已退出，请重新打开页面"
                    if (tab.tabId == tabManager.activeTabId) syncMirrorToActiveTab(); publishSnapshotOnMain()
                }
            }
            tab.currentLoadWaiter?.complete(BrowserLoadOutcome(false, "RENDERER_GONE", "网页渲染进程已退出")); return true
        }
    }

    private inner class BrowserChrome(private val owner: WebView) : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            val tab = tabForCallback(owner) ?: return false
            if (consoleMessage == null) return false
            val level = BrowserNavigationPolicy.consoleLevelName(consoleMessage.messageLevel())
            tab.devTools.recordConsole(level, consoleMessage.message().orEmpty(), consoleMessage.sourceId().orEmpty(), consoleMessage.lineNumber())
            if (level == "ERROR") publishSnapshotOnMain()
            return super.onConsoleMessage(consoleMessage)
        }

        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean =
            tabForCallback(view ?: owner)?.let { enqueueJsDialogOnMain(it, "alert", url, message, null, result, null) } ?: false
        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean =
            tabForCallback(view ?: owner)?.let { enqueueJsDialogOnMain(it, "confirm", url, message, null, result, null) } ?: false
        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean =
            tabForCallback(view ?: owner)?.let { enqueueJsDialogOnMain(it, "prompt", url, message, defaultValue, null, result) } ?: false
        override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean =
            tabForCallback(view ?: owner)?.let { enqueueJsDialogOnMain(it, "beforeunload", url, message, null, result, null) } ?: false

        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileTransferBridge.consumeArmedUpload()?.let { callback.onReceiveValue(it); return true }
            val activeView = tabForCallback(view)?.takeIf { it.tabId == tabManager.activeTabId }?.webView
            if (activeView !== view || !canShowUserPrompt()) callback.onReceiveValue(null) else interactionHost?.chooseFiles(callback, params)
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            val tab = tabForCallback(owner)
            if (tab == null || tab.tabId != tabManager.activeTabId || !canShowUserPrompt() ||
                !BrowserInteractionPolicy.sameSecureOrigin(tab.url, request.origin.toString()) ||
                request.resources.any { it != PermissionRequest.RESOURCE_AUDIO_CAPTURE && it != PermissionRequest.RESOURCE_VIDEO_CAPTURE }
            ) { request.deny(); return }
            interactionHost?.requestMediaPermission(request) ?: request.deny()
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) { interactionHost?.cancelMediaPermission(request) }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            val tab = tabForCallback(view) ?: return false
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            val sync = { syncMirrorToActiveTab(); publishSnapshotOnMain() }
            if (canShowUserPrompt()) {
                return BrowserNavigationPolicy.handleUserCreateWindowOnMain(
                    tab, view, isDialog, isUserGesture, transport, resultMsg, tabManager, appContext, mainHandler,
                    { interactionHost?.cancelPageRequests() }, ::createSessionWebView, sync,
                )
            }
            if (userControlActive || closed || isDataClearing() || tabManager.tabCount() >= tabManager.maxTabs) return false
            return BrowserNavigationPolicy.handleAgentCreateWindowOnMain(view, transport, resultMsg, tabManager, appContext, ::createSessionWebView, sync)
        }

        override fun onCloseWindow(window: WebView) {
            val tab = tabForCallback(window) ?: return
            BrowserNavigationPolicy.handleCloseWindowOnMain(tab, window, tabManager, appContext, mainHandler, ::closePopupOnMain) {
                syncMirrorToActiveTab(); publishSnapshotOnMain()
            }
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null || callback == null) { callback?.onCustomViewHidden(); return }
            val tab = tabForCallback(owner)
            if (tab == null || tab.tabId != tabManager.activeTabId || !canShowUserPrompt()) { callback.onCustomViewHidden(); return }
            interactionHost?.showCustomView(view, callback) ?: callback.onCustomViewHidden()
        }

        override fun onHideCustomView() { interactionHost?.hideCustomView() }

        override fun onReceivedTitle(view: WebView, title: String?) { tabForCallback(view)?.let { it.title = title.orEmpty(); publishSnapshotOnMain() } }
        override fun onReceivedIcon(view: WebView?, icon: android.graphics.Bitmap?) {
            if (icon == null || icon.isRecycled) return
            val tab = tabForCallback(view ?: owner)
            val pageUrl = tab?.url?.ifBlank { view?.url.orEmpty() } ?: view?.url.orEmpty()
            val host = BrowserCookieIsolation.extractHost(pageUrl)
            if (host.isNotBlank()) {
                runCatching { onFaviconReceived?.invoke(pageUrl, host, icon) }
            }
        }
        override fun onProgressChanged(view: WebView, newProgress: Int) { tabForCallback(view)?.let { it.progress = newProgress.coerceIn(0, 100); publishSnapshotOnMain() } }
    }

    companion object {
        @Volatile var onBeforeWebViewCreated: (() -> Unit)? = null
        @Volatile var onFaviconReceived: ((url: String, host: String, icon: android.graphics.Bitmap) -> Unit)? = null
        const val MAX_TABS = BrowserTabManager.MAX_TABS
        const val FIRST_TAB_ID = BrowserTabManager.FIRST_TAB_ID
        private const val NAVIGATION_TIMEOUT_MS = 25_000L
        @Volatile var configuredNavigationTimeoutMs: Long = NAVIGATION_TIMEOUT_MS
        fun configureLimits(maxTabs: Int, navigationTimeoutMs: Long, maxDownloadBytes: Long) { BrowserTabManager.configuredMaxTabs = maxTabs.coerceIn(2, BrowserTabManager.MAX_TABS_CEILING); configuredNavigationTimeoutMs = navigationTimeoutMs.coerceIn(10_000L, 120_000L); BrowserFileTransferBridge.configuredMaxDownloadBytes = maxDownloadBytes.coerceIn(8L * 1024L * 1024L, 512L * 1024L * 1024L) }
        private const val JAVASCRIPT_TIMEOUT_MS = 8_000L
        private const val WEBVIEW_START_TIMEOUT_MS = 25_000L
        private const val POST_ACTION_TIMEOUT_MS = 10_000L
    }
}
