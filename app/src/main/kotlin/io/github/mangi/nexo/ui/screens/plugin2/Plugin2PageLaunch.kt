package io.github.mangi.nexo.ui.screens.plugin2

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.graphics.Color
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissionStore
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissions
import io.github.mangi.nexo.agent.plugin2.MiniAppToolApprovalRequest
import io.github.mangi.nexo.agent.plugin2.Plugin2LoginPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2PageAssetServer
import io.github.mangi.nexo.agent.plugin2.Plugin2PageBridgePolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2PageMediaCapability
import io.github.mangi.nexo.agent.plugin2.Plugin2PageNetworkProxy
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeFenceEnforcer
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject

internal const val PLUGIN2_APPROVAL_REQUIRED_MESSAGE =
    "该应用包含高敏感权限声明，请在应用详情页确认批准后再启动"

internal enum class Plugin2PageBlock(val message: String) {
    SAFE_MODE("当前已开启全局安全模式，请在「安全与权限」页关闭后启动应用"),
    APPROVAL(PLUGIN2_APPROVAL_REQUIRED_MESSAGE),
    DISABLED("该应用已停用，请在应用详情中重新启用"),
    TRIPPED("该应用已因运行异常暂停，请在应用详情中检查运行日志"),
}

internal fun plugin2PageBlock(record: Plugin2Record, safeMode: Boolean): Plugin2PageBlock? = when {
    safeMode -> Plugin2PageBlock.SAFE_MODE
    !record.approved -> Plugin2PageBlock.APPROVAL
    record.trippedReason != null -> Plugin2PageBlock.TRIPPED
    !record.enabled -> Plugin2PageBlock.DISABLED
    else -> null
}

internal fun plugin2ApprovalScopeLines(record: Plugin2Record): List<String> = buildList {
    addAll(record.manifest.permissionSummaryLines())
    record.manifest.login?.allowedOrigins?.let { origins ->
        add("网页登录范围")
        addAll(origins)
    }
    if (isEmpty()) add("插件声明了需批准的应用界面或运行能力。")
}

internal open class Plugin2LoggingWebChromeClient(
    private val pagePolicy: Plugin2PageBridgePolicy,
    private val isCurrent: () -> Boolean,
    private val appendLog: (level: String, message: String) -> Unit,
) : WebChromeClient() {
    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
        if (consoleMessage == null || !isCurrent()) return false
        val level = when (consoleMessage.messageLevel()) {
            ConsoleMessage.MessageLevel.ERROR -> "WEBVIEW_ERR"
            ConsoleMessage.MessageLevel.WARNING -> "WEBVIEW_WARN"
            ConsoleMessage.MessageLevel.DEBUG -> "WEBVIEW_DEBUG"
            ConsoleMessage.MessageLevel.TIP, ConsoleMessage.MessageLevel.LOG -> "WEBVIEW_LOG"
            else -> return false
        }
        val source = consoleMessage.sourceId()?.let(pagePolicy::pluginFile)
        val body = consoleMessage.message().orEmpty().take(680)
        val location = source?.let { " (${it.take(90)}:${consoleMessage.lineNumber()})" }.orEmpty()
        appendLog(level, body + location)
        return true
    }
}

internal sealed interface Plugin2WebPermissionTarget {
    val originUrl: String?
    fun grant()
    fun deny()

    class Media(val request: PermissionRequest) : Plugin2WebPermissionTarget {
        override val originUrl: String? get() = request.origin?.toString()?.trimEnd('/')
        override fun grant() { request.grant(request.resources) }
        override fun deny() { request.deny() }
    }

    class Geolocation(
        val origin: String,
        val callback: GeolocationPermissions.Callback,
    ) : Plugin2WebPermissionTarget {
        override val originUrl: String get() = origin.trimEnd('/')
        // retain = false ensures WebView never caches geolocation across Nexo permission revocations.
        override fun grant() { callback.invoke(origin, true, false) }
        override fun deny() { callback.invoke(origin, false, false) }
    }
}

internal data class Plugin2LoginDocument(val view: WebView, val generation: Long)

internal data class PendingWebPermission(
    val target: Plugin2WebPermissionTarget,
    val record: Plugin2Record,
    val document: Plugin2LoginDocument,
    val versions: Map<String, Long>,
    val capabilities: List<Plugin2PageMediaCapability>,
) {
    fun allAndroidPermissionsGranted(context: Context): Boolean =
        capabilities.all { it.isAndroidPermissionGranted(context) }

    fun missingAndroidPermissions(context: Context): List<String> =
        capabilities.filterNot { it.isAndroidPermissionGranted(context) }
            .flatMap { it.requestableAndroidPermissions() }
            .distinct()
}

internal data class PendingToolApproval(
    val request: MiniAppToolApprovalRequest,
    val document: Plugin2LoginDocument,
    val result: CompletableDeferred<Boolean> = CompletableDeferred(),
)

internal data class Plugin2PendingLogin(
    val sessionId: String,
    val record: Plugin2Record,
    val document: Plugin2LoginDocument,
    val policy: Plugin2LoginPolicy,
    val result: CompletableDeferred<JSONObject> = CompletableDeferred(),
)

internal fun cancelledPluginLogin(): JSONObject = JSONObject().put("cancelled", true)

internal fun openExternalUriSafely(context: Context, uri: Uri): JSONObject = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    JSONObject().put("opened", true).put("target", uri.scheme.orEmpty()).put("error", JSONObject.NULL)
} catch (notFound: ActivityNotFoundException) {
    JSONObject().put("opened", false).put("target", "none")
        .put("error", notFound.message ?: "未找到可打开该链接的应用")
} catch (err: Throwable) {
    JSONObject().put("opened", false).put("target", "none")
        .put("error", err.message ?: err.javaClass.simpleName)
}

internal fun parseHexColorOrNull(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    return runCatching {
        Color(android.graphics.Color.parseColor(hex.trim()))
    }.getOrNull()
}

internal fun interceptPluginPageRequest(
    appContext: Context,
    record: Plugin2Record,
    permissions: MiniAppPermissionStore,
    pagePolicy: Plugin2PageBridgePolicy,
    request: WebResourceRequest?,
    rootCss: String,
    onBlockedExternal: (host: String, code: String) -> Unit,
): WebResourceResponse {
    val url = request?.url?.toString()
        ?: return Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.INVALID_REQUEST)
    if (request.method != "GET") {
        return Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.METHOD_NOT_ALLOWED)
    }
    if (!request.isForMainFrame) {
        pagePolicy.sdkAsset(url)?.let { name ->
            return Plugin2PageAssetServer.serveSdkAsset(appContext, name, rootCss)
                ?: Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_UNAVAILABLE)
        }
    }
    val relativePath = pagePolicy.pluginFile(url)
    if (relativePath == null) {
        return Plugin2PageNetworkProxy.proxySubresource(
            record = record,
            permissions = permissions,
            rawUrl = url,
            isForMainFrame = request.isForMainFrame,
            method = request.method.orEmpty(),
            isolatedOrigin = pagePolicy.origin,
            requestHeaders = request.requestHeaders.orEmpty(),
            onBlocked = onBlockedExternal,
        )
    }
    return runCatching {
        val root = File(record.installDir).canonicalFile
        var file = File(root, relativePath).canonicalFile
        val miniApp = record.manifest.miniApp
        if ((!file.isFile || file == root) &&
            miniApp?.spaFallback == true &&
            request.isForMainFrame &&
            !relativePath.substringAfterLast('/').contains('.')
        ) {
            file = File(root, miniApp.entry).canonicalFile
        }
        if (file == root || !file.toPath().startsWith(root.toPath())) {
            return Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_NOT_ALLOWED)
        }
        val allowedOrigins = Plugin2PageAssetServer.allowedOriginsForRecord(record, permissions)
        Plugin2PageAssetServer.servePluginFile(file, allowedOrigins)
    }.getOrElse { Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_UNAVAILABLE) }
}

internal class Plugin2PagePermissionChromeClient(
    private val webView: WebView,
    private val record: Plugin2Record,
    private val pagePolicy: Plugin2PageBridgePolicy,
    private val permissions: MiniAppPermissionStore,
    private val currentRecord: () -> Plugin2Record?,
    private val isCurrentView: () -> Boolean,
    private val isCurrentLogin: () -> Boolean,
    private val canAdmitPermission: () -> Boolean,
    private val documentGeneration: () -> Long,
    private val onEnqueuePermission: (PendingWebPermission, allAppGranted: Boolean) -> Unit,
    private val onCancelMedia: (PermissionRequest) -> Unit,
    private val onCancelGeolocation: () -> Unit,
    private val appendLog: (level: String, message: String) -> Unit,
    private val onShowFileChooserCallback: (
        (filePathCallback: ValueCallback<Array<Uri>>, acceptTypes: Array<String>, allowMultiple: Boolean) -> Boolean
    )? = null,
) : Plugin2LoggingWebChromeClient(pagePolicy, isCurrentView, appendLog) {

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
    ): Boolean {
        if (filePathCallback == null) return false
        val handler = onShowFileChooserCallback
        val current = currentRecord()
        if (handler == null || !isCurrentView() || current == null || !isCurrentLogin() ||
            this.webView.url?.let(pagePolicy::pluginFile) == null
        ) {
            runCatching { filePathCallback.onReceiveValue(null) }
            return false
        }
        val acceptTypes = normalizeFileChooserMimeTypes(fileChooserParams?.acceptTypes)
        val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
        return runCatching {
            val launched = handler(filePathCallback, acceptTypes, allowMultiple)
            if (!launched) runCatching { filePathCallback.onReceiveValue(null) }
            launched
        }.getOrElse {
            runCatching { filePathCallback.onReceiveValue(null) }
            false
        }
    }

    override fun onPermissionRequest(request: PermissionRequest?) {
        if (request == null) return
        val current = currentRecord()
        val origin = request.origin?.toString()?.trimEnd('/')
        if (!isCurrentView() || current == null || !isCurrentLogin() ||
            origin != pagePolicy.origin || webView.url?.let(pagePolicy::pluginFile) == null ||
            !canAdmitPermission()
        ) {
            runCatching { request.deny() }
            return
        }
        val resources = request.resources.orEmpty().toSet()
        val media = Plugin2PageMediaCapability.entries.filter { it.resource in resources }
        if (resources.isEmpty() || media.size != resources.size) {
            appendLog("WEBVIEW_ERR", "拒绝未受支持的 WebView 权限请求：${resources.joinToString()}")
            runCatching { request.deny() }
            return
        }
        val requiredCaps = media.map { it.capability }
        val undeclared = requiredCaps.filterNot { permissions.isDeclared(current, it) }
        if (undeclared.isNotEmpty()) {
            appendLog("WEBVIEW_ERR", "插件清单未声明所需权限（请添加 ${undeclared.joinToString()}）：${resources.joinToString()}")
            runCatching { request.deny() }
            return
        }
        val pending = PendingWebPermission(
            Plugin2WebPermissionTarget.Media(request),
            record,
            Plugin2LoginDocument(webView, documentGeneration()),
            permissions.grantVersions(record.id, requiredCaps),
            media,
        )
        onEnqueuePermission(pending, requiredCaps.all { permissions.isGranted(current, it) })
    }

    override fun onPermissionRequestCanceled(request: PermissionRequest?) {
        if (request != null) onCancelMedia(request)
    }

    override fun onGeolocationPermissionsShowPrompt(
        origin: String?,
        callback: GeolocationPermissions.Callback?,
    ) {
        if (origin.isNullOrBlank() || callback == null) return
        val current = currentRecord()
        if (!isCurrentView() || current == null || !isCurrentLogin() ||
            origin.trimEnd('/') != pagePolicy.origin || webView.url?.let(pagePolicy::pluginFile) == null ||
            !canAdmitPermission()
        ) {
            runCatching { callback.invoke(origin, false, false) }
            return
        }
        if (!permissions.isDeclared(current, MiniAppPermissions.LOCATION)) {
            appendLog("WEBVIEW_ERR", "插件清单未声明定位权限（请在 miniApp.permissions 添加 location）")
            runCatching { callback.invoke(origin, false, false) }
            return
        }
        val pending = PendingWebPermission(
            Plugin2WebPermissionTarget.Geolocation(origin, callback),
            record,
            Plugin2LoginDocument(webView, documentGeneration()),
            permissions.grantVersions(record.id, listOf(MiniAppPermissions.LOCATION)),
            listOf(Plugin2PageMediaCapability.LOCATION),
        )
        onEnqueuePermission(pending, permissions.isGranted(current, MiniAppPermissions.LOCATION))
    }

    override fun onGeolocationPermissionsHidePrompt() {
        onCancelGeolocation()
    }
}

internal class Plugin2HostWebViewClient(
    private val context: Context,
    private val appContext: Context,
    private val record: Plugin2Record,
    private val permissions: MiniAppPermissionStore,
    private val pagePolicy: Plugin2PageBridgePolicy,
    private val liveTheme: LivePluginThemeState,
    private val isCurrentView: (WebView?) -> Boolean,
    private val onBlockedExternal: (host: String, code: String) -> Unit,
    private val onPageNavigationStarted: (view: WebView?, url: String?) -> Unit,
    private val onPageLoaded: () -> Unit,
    private val onMainFrameError: (String) -> Unit,
    private val onRenderGone: (WebView?, crashed: Boolean) -> Unit,
    private val appendLog: (level: String, message: String) -> Unit,
) : WebViewClient() {

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val targetUrl = request.url?.toString().orEmpty()
        if (request.isForMainFrame && pagePolicy.pluginFile(targetUrl) != null) return false
        if (request.hasGesture() && Plugin2RuntimeFenceEnforcer.isSafeMapNavigationUri(targetUrl)) {
            val res = openExternalUriSafely(context, Uri.parse(targetUrl))
            if (!res.optBoolean("opened", false)) {
                appendLog("WEBVIEW_WARN", "外部地图跳转失败：${res.optString("error")}")
            }
        }
        return true
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
    ): WebResourceResponse = interceptPluginPageRequest(
        appContext = appContext,
        record = record,
        permissions = permissions,
        pagePolicy = pagePolicy,
        request = request,
        rootCss = liveTheme.rootCss,
        onBlockedExternal = { host, code ->
            view?.post { onBlockedExternal(host, code) }
        },
    )

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        if (!isCurrentView(view)) return
        onPageNavigationStarted(view, url)
    }

    override fun onPageCommitVisible(view: WebView?, url: String?) {
        if (isCurrentView(view)) {
            view?.evaluateJavascript(liveTheme.liveUpdateScript(), null)
        }
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        if (isCurrentView(view)) {
            onPageLoaded()
            view?.evaluateJavascript(liveTheme.liveUpdateScript(), null)
        }
    }

    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?,
    ) {
        if (!isCurrentView(view)) return
        val msg = Plugin2PageAssetServer.resourceLoadDiagnostic(error?.errorCode, request?.url?.host)
        appendLog("WEBVIEW_ERR", msg)
        if (request?.isForMainFrame == true) {
            onMainFrameError("页面加载异常：${error?.description ?: "请查看运行日志"}")
        }
    }

    override fun onReceivedHttpError(
        view: WebView?,
        request: WebResourceRequest?,
        errorResponse: WebResourceResponse?,
    ) {
        if (!isCurrentView(view)) return
        val status = errorResponse?.statusCode ?: 0
        val code = errorResponse?.responseHeaders?.get(Plugin2PageAssetServer.ERROR_CODE_HEADER)
        appendLog("WEBVIEW_ERR", "HTTP $status ${code.orEmpty()}: ${request?.url?.host.orEmpty()}")
        if (request?.isForMainFrame == true) {
            onMainFrameError("页面加载失败（HTTP $status），请查看运行日志")
        }
    }

    override fun onRenderProcessGone(
        view: WebView?,
        detail: RenderProcessGoneDetail?,
    ): Boolean {
        val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) detail?.didCrash() == true else true
        appendLog("WEBVIEW_ERR", "WebView 渲染进程退出（didCrash=$crashed）")
        onRenderGone(view, crashed)
        return true
    }
}
