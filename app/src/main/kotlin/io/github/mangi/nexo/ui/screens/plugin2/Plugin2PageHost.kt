package io.github.mangi.nexo.ui.screens.plugin2

import io.github.mangi.nexo.agent.plugin2.Plugin2PageBlock
import io.github.mangi.nexo.agent.plugin2.plugin2PageBlock
import io.github.mangi.nexo.agent.plugin2.capturePluginWindowBounded
import io.github.mangi.nexo.agent.plugin2.Plugin2PageBridgePolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2PageRequest
import io.github.mangi.nexo.agent.plugin2.Plugin2PageRequestSequence

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.plugin2.BlockedExternalResourceNotice
import io.github.mangi.nexo.agent.plugin2.MiniAppLocationProvider
import io.github.mangi.nexo.agent.plugin2.MiniAppMediaCapabilities
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.approval.PluginChatAudit
import io.github.mangi.nexo.agent.plugin2.Plugin2DocumentTransfer
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissions
import io.github.mangi.nexo.agent.plugin2.NexusAppPackager
import io.github.mangi.nexo.agent.plugin2.Plugin2LoginPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeFenceEnforcer
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.mangi.nexo.ui.components.MiuixBackButton
import io.github.mangi.nexo.ui.components.NexoCompactAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID

private const val BRIDGE_NAME = "__NexoAndroidBridge"

@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun Plugin2PageHost(
    pluginId: String,
    pagePath: String,
    title: String = "",
    onBack: () -> Unit,
    onOpenPreferences: ((String) -> Unit)? = null,
    onAgentPrompt: (suspend (String, String, () -> Boolean) -> Boolean)? = null,
    onOpenApproval: ((String) -> Unit)? = null,
    approvalReviewActive: Boolean = false,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val manager = remember(appContext) { Plugin2RuntimeManager.get(appContext) }
    val store = manager.store
    val rev by store.revisionFlow().collectAsStateWithLifecycle()
    val permRev by manager.permissionStore.revisionFlow.collectAsStateWithLifecycle()

    val record = remember(pluginId, rev) { store.findRecord(pluginId) }
    val pageBlock = if (approvalReviewActive) Plugin2PageBlock.APPROVAL else
        remember(record, rev) { record?.let { plugin2PageBlock(it, store.isSafeMode()) } }
    val safeFolder = remember(pluginId) { pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_") }
    val isolatedOrigin = remember(pluginId) { Plugin2PageBridgePolicy.originForApp(pluginId) }
    val pagePolicy = remember(safeFolder, isolatedOrigin) {
        Plugin2PageBridgePolicy(safeFolder, isolatedOrigin)
    }
    val targetPageUrl = remember(pagePolicy, pagePath, record) {
        val resolvedPage = pagePath.ifBlank { record?.manifest?.primaryEntryPage() ?: "pages/index.html" }
        pagePolicy.pageUrl(resolvedPage)
    }
    val isImmersive = record?.manifest?.miniApp?.displayMode == "immersive"

    val colorScheme = MiuixTheme.colorScheme
    val liveTheme = rememberLivePluginThemeState(
        isImmersive = isImmersive,
        accentHex = record?.manifest?.miniApp?.accentColor,
    )
    val pluginThemeTokens = liveTheme.tokens
    val immersiveBgColor = remember(record, colorScheme) {
        parseHexColorOrNull(record?.manifest?.miniApp?.themeColor) ?: colorScheme.background
    }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var blockedExternalNotice by remember(pluginId) { mutableStateOf<BlockedExternalResourceNotice?>(null) }
    var pendingBridgeLocationPerm by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var pendingBridgeMediaReadPerm by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var pendingFileChooser by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingImagePick by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var showMenuSheet by remember { mutableStateOf(false) }
    var showLogsDialog by remember { mutableStateOf(false) }
    var pendingLogin by remember { mutableStateOf<Plugin2PendingLogin?>(null) }
    var pendingToolApproval by remember { mutableStateOf<PendingToolApproval?>(null) }
    var pendingSafExport by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var pendingSafImport by remember { mutableStateOf<CompletableDeferred<Uri?>?>(null) }
    var pendingWebPermission by remember { mutableStateOf<PendingWebPermission?>(null) }
    var mediaLauncherBusy by rememberSaveable { mutableStateOf(false) }
    var launchedMediaRequest by remember { mutableStateOf<PendingWebPermission?>(null) }
    var issuedMediaGrants by remember(pluginId) { mutableStateOf(emptyMap<String, Long>()) }
    var mediaPageGeneration by remember(pluginId) { mutableLongStateOf(0L) }
    var webPermissionAwaitingConsent by remember { mutableStateOf(false) }
    var documentGeneration by remember { mutableLongStateOf(0L) }
    var lastStartedPage by remember { mutableStateOf<String?>(null) }
    var requestSequence by remember { mutableStateOf(Plugin2PageRequestSequence()) }

    LaunchedEffect(pluginId, permRev, issuedMediaGrants) {
        if (issuedMediaGrants.any { (cap, version) -> manager.permissionStore.grantVersion(pluginId, cap) != version }) {
            issuedMediaGrants = emptyMap()
            mediaPageGeneration++
        }
    }

    LaunchedEffect(webViewRef, pluginThemeTokens, liveTheme.safeTopPx, liveTheme.safeBottomPx, liveTheme.accentHex) {
        webViewRef?.evaluateJavascript(liveTheme.liveUpdateScript(), null)
    }

    LaunchedEffect(record?.id, targetPageUrl) {
        val current = record ?: return@LaunchedEffect
        val resolvedPage = pagePath.ifBlank { current.manifest.primaryEntryPage() ?: "pages/index.html" }
        ArtifactBusEndpointBridges.registerPluginPage(
            bus = NexoArtifactBus.shared,
            pluginId = current.id,
            pageRoute = resolvedPage,
            title = title.ifBlank { current.manifest.name.resolve() },
        )
    }

    fun isCurrentLoginDocument(document: Plugin2LoginDocument): Boolean =
        webViewRef === document.view && documentGeneration == document.generation &&
            document.view.url?.let(pagePolicy::pluginFile) != null

    fun isCurrentLoginRecord(requester: Plugin2Record): Boolean {
        val current = store.findRecord(requester.id) ?: return false
        return current.approved && current.isOperational(store.isSafeMode()) &&
            current.version == requester.version && current.installDir == requester.installDir &&
            current.installedAt == requester.installedAt && current.updatedAt == requester.updatedAt &&
            current.manifest.login == requester.manifest.login
    }

    fun dismissPendingWebPermission(deny: Boolean = true) {
        val pending = pendingWebPermission
        pendingWebPermission = null
        webPermissionAwaitingConsent = false
        if (deny && pending != null) {
            runCatching { pending.target.deny() }
        }
    }

    fun isCurrentMediaRequest(pending: PendingWebPermission): Boolean =
        pendingWebPermission === pending && isCurrentLoginRecord(pending.record) &&
            isCurrentLoginDocument(pending.document) &&
            pending.target.originUrl == pagePolicy.origin

    fun finalizePendingWebPermission(pending: PendingWebPermission) {
        if (pendingWebPermission !== pending) return
        if (!isCurrentMediaRequest(pending) || !pending.allAndroidPermissionsGranted(appContext)) {
            dismissPendingWebPermission(deny = true)
            return
        }
        val granted = manager.permissionStore.useCurrentGrants(pending.record, pending.versions) {
            pendingWebPermission = null
            webPermissionAwaitingConsent = false
            runCatching { pending.target.grant() }
                .onSuccess {
                    // Keep the first grant for this WebView, even if a revoked permission is granted again.
                    issuedMediaGrants = pending.versions + issuedMediaGrants
                }
                .onFailure {
                    manager.appendLog(pluginId, "WEBVIEW_ERR", "权限授权失败：${it.message ?: it.javaClass.simpleName}")
                }
        }
        if (!granted) dismissPendingWebPermission(deny = true)
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        val launched = launchedMediaRequest
        launchedMediaRequest = null
        mediaLauncherBusy = false
        if (launched != null) finalizePendingWebPermission(launched)
        pendingBridgeLocationPerm?.let { deferred ->
            pendingBridgeLocationPerm = null
            deferred.complete(MiniAppLocationProvider.hasForegroundLocationPermission(appContext))
        }
        pendingBridgeMediaReadPerm?.let { deferred ->
            pendingBridgeMediaReadPerm = null
            deferred.complete(MiniAppMediaCapabilities.hasMediaReadPermission(appContext))
        }
    }

    fun cancelPendingFileChooser() {
        val cb = pendingFileChooser
        pendingFileChooser = null
        if (cb != null) runCatching { cb.onReceiveValue(null) }
    }

    val fileChooserSingleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val cb = pendingFileChooser ?: return@rememberLauncherForActivityResult
        pendingFileChooser = null
        runCatching { cb.onReceiveValue(if (uri != null) arrayOf(uri) else null) }
    }

    val fileChooserMultiLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val cb = pendingFileChooser ?: return@rememberLauncherForActivityResult
        pendingFileChooser = null
        val selected = uris.takeIf { it.isNotEmpty() }?.toTypedArray()
        runCatching { cb.onReceiveValue(selected) }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val deferred = pendingImagePick ?: return@rememberLauncherForActivityResult
        pendingImagePick = null
        deferred.complete(uri)
    }

    fun requestAndroidMediaPermissions(pending: PendingWebPermission) {
        val missing = pending.missingAndroidPermissions(appContext)
        if (missing.isEmpty()) {
            finalizePendingWebPermission(pending)
        } else {
            launchedMediaRequest = pending
            mediaLauncherBusy = true
            try {
                mediaPermissionLauncher.launch(missing.toTypedArray())
            } catch (_: IllegalStateException) {
                launchedMediaRequest = null
                mediaLauncherBusy = false
                dismissPendingWebPermission()
            }
        }
    }

    val loginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val session = pendingLogin ?: return@rememberLauncherForActivityResult
        val data = res.data
        val returnedSessionId = data?.getStringExtra(Plugin2LoginWebViewActivity.EXTRA_SESSION_ID)
        if (returnedSessionId != null && returnedSessionId != session.sessionId) {
            return@rememberLauncherForActivityResult
        }
        val result = runCatching {
            check(res.resultCode == android.app.Activity.RESULT_OK)
            check(returnedSessionId == session.sessionId)
            check(isCurrentLoginDocument(session.document) && isCurrentLoginRecord(session.record))
            requireNotNull(data)
            session.policy.validateResult(
                data.getStringExtra(Plugin2LoginWebViewActivity.RESULT_FINAL_URL).orEmpty(),
                data.getStringExtra(Plugin2LoginWebViewActivity.RESULT_COOKIES_JSON).orEmpty(),
            )
        }.getOrElse { cancelledPluginLogin() }
        session.result.complete(result)
    }

    val fileExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val pending = pendingSafExport ?: return@rememberLauncherForActivityResult
        pendingSafExport = null
        pending.complete(uri)
    }

    val fileImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val pending = pendingSafImport ?: return@rememberLauncherForActivityResult
        pendingSafImport = null
        pending.complete(uri)
    }

    val nexusAppExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val current = record ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val dataJson = manager.storageEngine.exportDataJson(current.id)
                appContext.contentResolver.openOutputStream(uri)?.use { out ->
                    NexusAppPackager.exportToZip(current, out, includeDataJson = dataJson)
                } ?: error("无法创建 .nexusapp 导出文件")
            }.onFailure {
                withContext(Dispatchers.Main) { errorMessage = "导出失败：${it.message}" }
            }
        }
    }

    val bridge = remember(pluginId, record, targetPageUrl) {
        object {
            fun call(request: Plugin2PageRequest, document: Plugin2LoginDocument, proxy: JavaScriptReplyProxy) {
                val method = request.method
                val params = request.params
                scope.launch {
                    if (!isCurrentLoginDocument(document) || record == null || !isCurrentLoginRecord(record)) return@launch
                    suspend fun requireCurrentFileDocument() = withContext(Dispatchers.Main.immediate) {
                        if (!isCurrentLoginDocument(document)) {
                            throw Plugin2InvocationDenied("发起请求的插件页面已变化", "PLUGIN2_FILE_DOCUMENT_CHANGED")
                        }
                    }
                    var returnToChat = false
                    val reply = try {
                        val resObj: Any = when (method) {
                            "plugin.invoke" -> {
                                val handler = params.getString("handler")
                                val args = params.optJSONObject("args") ?: JSONObject()
                                manager.invokeHandler(pluginId, handler, args, expectedRecord = record)
                            }
                            "plugin.callTool" -> {
                                val toolId = params.getString("toolId")
                                val args = params.optJSONObject("args") ?: JSONObject()
                                val toolRef = record.manifest.contributes.tools.firstOrNull { it.id == toolId }
                                    ?: error("未找到工具：$toolId")
                                manager.invokeHandler(pluginId, toolRef.handler, args, expectedRecord = record)
                            }
                            "ui.close" -> {
                                withContext(Dispatchers.Main) { onBack() }
                                JSONObject().put("closed", true)
                            }
                            "ui.showMenu" -> {
                                withContext(Dispatchers.Main) { showMenuSheet = true }
                                JSONObject().put("opened", true)
                            }
                            "ui.openUrl" -> {
                                val targetUrl = params.optString("url").trim()
                                val verifiedUri = Plugin2RuntimeFenceEnforcer.enforceExternalOpenUrl(
                                    record = record,
                                    rawUrl = targetUrl,
                                    permissions = manager.permissionStore,
                                )
                                withContext(Dispatchers.Main) {
                                    openExternalUriSafely(context, verifiedUri)
                                }
                            }
                            "location.get" -> {
                                if (manager.permissionStore.isGranted(record, MiniAppPermissions.LOCATION) &&
                                    !MiniAppLocationProvider.hasForegroundLocationPermission(appContext)
                                ) {
                                    withContext(Dispatchers.Main) {
                                        if (!mediaLauncherBusy && pendingBridgeLocationPerm == null) {
                                            val waitPerm = CompletableDeferred<Boolean>()
                                            pendingBridgeLocationPerm = waitPerm
                                            mediaLauncherBusy = true
                                            try {
                                                mediaPermissionLauncher.launch(
                                                    arrayOf(
                                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                                    ),
                                                )
                                                waitPerm.await()
                                            } catch (_: Throwable) {
                                                if (pendingBridgeLocationPerm === waitPerm) pendingBridgeLocationPerm = null
                                                mediaLauncherBusy = false
                                            }
                                        }
                                    }
                                }
                                val hostOut = manager.invokeHostBridge(
                                    pluginId = pluginId,
                                    method = method,
                                    params = params,
                                    expectedRecord = record,
                                    fromPage = true,
                                )
                                if (!hostOut.optBoolean("ok", false)) error(hostOut.optString("error", "BRIDGE_ERROR"))
                                hostOut.opt("result") ?: JSONObject.NULL
                            }
                            "media.readLatestScreenshot" -> {
                                if (manager.permissionStore.isGranted(record, MiniAppPermissions.MEDIA_READ) &&
                                    !MiniAppMediaCapabilities.hasMediaReadPermission(appContext)
                                ) {
                                    withContext(Dispatchers.Main) {
                                        if (!mediaLauncherBusy && pendingBridgeMediaReadPerm == null) {
                                            val waitPerm = CompletableDeferred<Boolean>()
                                            pendingBridgeMediaReadPerm = waitPerm
                                            mediaLauncherBusy = true
                                            try {
                                                mediaPermissionLauncher.launch(
                                                    MiniAppMediaCapabilities.requiredMediaReadPermissions(),
                                                )
                                                waitPerm.await()
                                            } catch (_: Throwable) {
                                                if (pendingBridgeMediaReadPerm === waitPerm) pendingBridgeMediaReadPerm = null
                                                mediaLauncherBusy = false
                                            }
                                        }
                                    }
                                }
                                val hostOut = manager.invokeHostBridge(
                                    pluginId = pluginId,
                                    method = method,
                                    params = params,
                                    expectedRecord = record,
                                    fromPage = true,
                                )
                                if (!hostOut.optBoolean("ok", false)) error(hostOut.optString("error", "BRIDGE_ERROR"))
                                hostOut.opt("result") ?: JSONObject.NULL
                            }
                            "ui.openPreferences" -> {
                                withContext(Dispatchers.Main) { onOpenPreferences?.invoke(pluginId) }
                                JSONObject().put("opened", onOpenPreferences != null)
                            }
                            "ui.getContext" -> {
                                val currentTheme = liveTheme.tokens
                                JSONObject()
                                    .put("pluginId", pluginId)
                                    .put("version", record.version)
                                    .put("name", record.manifest.name.resolve())
                                    .put("dark", currentTheme.isDark)
                                    .put("skin", currentTheme.skin.wireValue)
                                    .put("displayMode", record.manifest.miniApp?.displayMode ?: "standard")
                                    .put("safeTop", liveTheme.safeTopPx)
                                    .put("safeBottom", liveTheme.safeBottomPx)
                                    .put("origin", pagePolicy.origin)
                            }
                            "ui.openLogin" -> {
                                val requester = record
                                check(isCurrentLoginRecord(requester)) { "PLUGIN2_LOGIN_APPROVAL_REQUIRED" }
                                check(isCurrentLoginDocument(document)) { "PLUGIN2_LOGIN_DOCUMENT_CHANGED" }
                                check(pendingLogin == null) { "PLUGIN2_LOGIN_IN_PROGRESS" }
                                val policy = Plugin2LoginPolicy.create(requester.manifest.login, params)
                                val session = Plugin2PendingLogin(UUID.randomUUID().toString(), requester, document, policy)
                                pendingLogin = session
                                try {
                                    val intent = Intent(context, Plugin2LoginWebViewActivity::class.java).apply {
                                        putExtra(Plugin2LoginWebViewActivity.EXTRA_SESSION_ID, session.sessionId)
                                        putExtra(Plugin2LoginWebViewActivity.EXTRA_LOGIN_POLICY, policy.toJson().toString())
                                        putExtra(Plugin2LoginWebViewActivity.EXTRA_TITLE, params.optString("title").take(256))
                                    }
                                    loginLauncher.launch(intent)
                                    session.result.await()
                                } finally {
                                    if (pendingLogin === session) pendingLogin = null
                                }
                            }
                            "files.export" -> {
                                val grant = manager.capabilityBroker.authorizeDocumentTransfer(
                                    record, Plugin2DocumentTransfer.Operation.EXPORT,
                                )
                                requireCurrentFileDocument()
                                check(pendingSafExport == null) { "已有文件导出操作正在进行中" }
                                val filename = params.optString("filename", "export.txt").ifBlank { "export.txt" }
                                val content = params.optString("content", "")
                                val isBase64 = params.optBoolean("isBase64", false)
                                val session = CompletableDeferred<Uri?>()
                                pendingSafExport = session
                                try {
                                    fileExportLauncher.launch(filename)
                                } catch (failure: Exception) {
                                    if (pendingSafExport === session) pendingSafExport = null
                                    throw failure
                                }
                                val uri = manager.capabilityBroker.awaitDocumentSelection(grant, session)
                                if (uri == null) JSONObject().put("cancelled", true)
                                else withContext(Dispatchers.IO) {
                                    grant.exportDocument(appContext.contentResolver, uri, content, isBase64, ::requireCurrentFileDocument)
                                }
                            }
                            "files.import" -> {
                                val grant = manager.capabilityBroker.authorizeDocumentTransfer(
                                    record, Plugin2DocumentTransfer.Operation.IMPORT,
                                )
                                requireCurrentFileDocument()
                                check(pendingSafImport == null) { "已有文件导入操作正在进行中" }
                                val mimeArr = params.optJSONArray("mimeTypes")
                                val mimeTypes = if (mimeArr != null && mimeArr.length() > 0) {
                                    Array(mimeArr.length()) { i -> mimeArr.optString(i, "*/*") }
                                } else {
                                    arrayOf("*/*")
                                }
                                val session = CompletableDeferred<Uri?>()
                                pendingSafImport = session
                                try {
                                    fileImportLauncher.launch(mimeTypes)
                                } catch (failure: Exception) {
                                    if (pendingSafImport === session) pendingSafImport = null
                                    throw failure
                                }
                                val uri = manager.capabilityBroker.awaitDocumentSelection(grant, session)
                                if (uri == null) JSONObject().put("cancelled", true)
                                else withContext(Dispatchers.IO) {
                                    grant.importDocument(appContext.contentResolver, uri, ::requireCurrentFileDocument)
                                }
                            }
                            "agent.chat" -> {
                                val msg = params.optString("message").trim()
                                if (msg.isNotEmpty() && onAgentPrompt != null) {
                                    val requestId = withContext(Dispatchers.IO) {
                                        PluginChatAudit.begin(appContext, record.id, record.version)
                                    }
                                    try {
                                        returnToChat = withContext(Dispatchers.Main.immediate) {
                                            onAgentPrompt(msg, requestId) {
                                                isCurrentLoginDocument(document) && isCurrentLoginRecord(record)
                                            }
                                        }
                                    } catch (failure: Exception) {
                                        if (failure !is CancellationException) withContext(Dispatchers.IO) {
                                            PluginChatAudit.draftResult(appContext, requestId, "draft_failed")
                                        }
                                        throw failure
                                    }
                                    withContext(Dispatchers.IO) {
                                        PluginChatAudit.draftResult(appContext, requestId,
                                            if (returnToChat) "draft_saved" else "draft_not_admitted")
                                    }
                                    JSONObject().put("dispatched", returnToChat)
                                } else {
                                    val hostOut = manager.invokeHostBridge(pluginId, method, params, expectedRecord = record)
                                    if (!hostOut.optBoolean("ok", false)) error(hostOut.optString("error", "BRIDGE_ERROR"))
                                    hostOut.opt("result") ?: JSONObject.NULL
                                }
                            }
                            else -> {
                                val hostOut = manager.invokeHostBridge(
                                    pluginId = pluginId,
                                    method = method,
                                    params = params,
                                    expectedRecord = record,
                                    fromPage = true,
                                    approveToolCall = { toolRequest ->
                                        withContext(Dispatchers.Main.immediate) {
                                            if (!isCurrentLoginDocument(document) || !isCurrentLoginRecord(record) ||
                                                pendingToolApproval != null) return@withContext false
                                            val pending = PendingToolApproval(toolRequest, document)
                                            pendingToolApproval = pending
                                            try {
                                                pending.result.await() && isCurrentLoginDocument(document) && isCurrentLoginRecord(record)
                                            } finally {
                                                if (pendingToolApproval === pending) pendingToolApproval = null
                                            }
                                        }
                                    },
                                    pickImage = { pickOpts ->
                                        requireCurrentFileDocument()
                                        val pickedUri = withContext(Dispatchers.Main.immediate) {
                                            check(pendingImagePick == null) { "已有图片选择操作正在进行中" }
                                            val waitUri = CompletableDeferred<Uri?>()
                                            pendingImagePick = waitUri
                                            try {
                                                imagePickerLauncher.launch(arrayOf("image/*"))
                                                waitUri.await()
                                            } finally {
                                                if (pendingImagePick === waitUri) pendingImagePick = null
                                            }
                                        }
                                        requireCurrentFileDocument()
                                        if (pickedUri == null) {
                                            JSONObject().put("ok", false).put("cancelled", true)
                                        } else {
                                            withContext(Dispatchers.IO) {
                                                MiniAppMediaCapabilities.encodeImageUri(appContext, pickedUri, pickOpts)
                                            }
                                        }
                                    },
                                    captureWindow = { capOpts ->
                                        capturePluginWindowBounded(context, webViewRef, capOpts)
                                    },
                                    launchShare = { shareIntent, chooserTitle ->
                                        withContext(Dispatchers.Main) {
                                            runCatching { context.startActivity(Intent.createChooser(shareIntent, chooserTitle)); true }.getOrDefault(false)
                                        }
                                    },
                                    onStreamChunk = { chunk ->
                                        runCatching {
                                            proxy.postMessage(
                                                JSONObject()
                                                    .put("id", request.id)
                                                    .put("streamChunk", chunk)
                                                    .toString(),
                                            )
                                        }
                                    },
                                )
                                if (!hostOut.optBoolean("ok", false)) error(hostOut.optString("error", "BRIDGE_ERROR"))
                                hostOut.opt("result") ?: JSONObject.NULL
                            }
                        }
                        Result.success(
                            when (resObj) {
                                is JSONObject -> resObj.toString()
                                is JSONArray -> resObj.toString()
                                JSONObject.NULL -> "null"
                                is Boolean, is Number -> resObj.toString()
                                else -> JSONObject.quote(resObj.toString())
                            },
                        )
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        if (method == "ui.openLogin") {
                            val code = t.message?.takeIf { it.matches(Regex("PLUGIN2_LOGIN_[A-Z_]+")) }
                            Result.failure(IllegalStateException(code ?: "PLUGIN2_LOGIN_FAILED"))
                        } else Result.failure(t)
                    }

                    if (!isCurrentLoginDocument(document) || !isCurrentLoginRecord(record)) return@launch
                    val envelope = JSONObject().put("id", request.id).put("ok", reply.isSuccess)
                    if (reply.isSuccess) {
                        envelope.put("payloadJson", reply.getOrThrow())
                    } else {
                        val failure = reply.exceptionOrNull()
                        envelope.put("error", failure?.message ?: "PLUGIN2_BRIDGE_ERROR")
                        (failure as? Plugin2InvocationDenied)?.let { envelope.put("code", it.code) }
                    }
                    runCatching { proxy.postMessage(envelope.toString()) }
                    if (returnToChat && reply.isSuccess) onBack()
                }
            }
        }
    }

    DisposableEffect(pluginId) {
        onDispose {
            pendingLogin?.result?.cancel()
            pendingLogin = null
            pendingSafExport?.cancel()
            pendingSafExport = null
            pendingSafImport?.cancel()
            pendingSafImport = null
            pendingImagePick?.cancel()
            pendingImagePick = null
            cancelPendingFileChooser()
            pendingBridgeLocationPerm?.complete(false)
            pendingBridgeLocationPerm = null
            pendingBridgeMediaReadPerm?.complete(false)
            pendingBridgeMediaReadPerm = null
            dismissPendingWebPermission(deny = true)
            manager.capabilityBroker.clearPluginSessionState(pluginId)
        }
    }

    val resolvedTitle = title.ifBlank { record?.manifest?.name?.resolve() ?: pluginId }

    @Composable
    fun WebViewContent(modifier: Modifier) {
        if (record == null) {
            Box(modifier, contentAlignment = Alignment.Center) {
                Text("应用未安装或已卸载：$pluginId", color = MiuixTheme.colorScheme.error)
            }
            return
        }
        if (pageBlock != null) {
            Box(modifier, contentAlignment = Alignment.Center) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(pageBlock.message, color = MiuixTheme.colorScheme.onSurface)
                    if (pageBlock == Plugin2PageBlock.APPROVAL && onOpenApproval != null) {
                        NexoCompactAction("去批准", onClick = { onOpenApproval(pluginId) })
                    }
                }
            }
            return
        }
        Column(modifier) {
            errorMessage?.let { err ->
                Text(
                    err,
                    color = MiuixTheme.colorScheme.error,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                key(record.installDir, targetPageUrl, mediaPageGeneration) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    onReset = null,
                    onRelease = { view ->
                        pendingToolApproval?.takeIf { it.document.view === view }?.result?.complete(false)
                        if (webViewRef === view) {
                            issuedMediaGrants = emptyMap()
                            dismissPendingWebPermission(deny = true)
                            pendingLogin?.result?.cancel()
                            pendingLogin = null
                            // The launcher must drain its previous result before admitting a new document request.
                            pendingSafExport?.cancel()
                            pendingSafImport?.cancel()
                            pendingImagePick?.cancel()
                            cancelPendingFileChooser()
                            webViewRef = null
                            lastStartedPage = null
                        }
                        view.stopLoading()
                        view.destroy()
                    },
                    factory = { ctx ->
                        WebView(ctx).apply {
                            loading = true
                            errorMessage = null
                            setBackgroundColor(
                                runCatching { android.graphics.Color.parseColor(liveTheme.tokens.bgHex) }
                                    .getOrDefault(android.graphics.Color.TRANSPARENT),
                            )
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                setGeolocationEnabled(true)
                                allowFileAccess = false
                                allowContentAccess = false
                                javaScriptCanOpenWindowsAutomatically = false
                                setSupportMultipleWindows(false)
                                mediaPlaybackRequiresUserGesture = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            }
                            runCatching {
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                            }
                            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                                WebViewCompat.addWebMessageListener(
                                    this,
                                    BRIDGE_NAME,
                                    setOf(pagePolicy.origin),
                                ) { view, message, origin, mainFrame, proxy ->
                                    val activeUrl = view.url
                                    if (view !== webViewRef || lastStartedPage == null ||
                                        !pagePolicy.acceptsSender(origin.toString(), mainFrame, activeUrl)
                                    ) return@addWebMessageListener
                                    val raw = runCatching { message.data }.getOrNull() ?: return@addWebMessageListener
                                    val request = Plugin2PageRequest.parse(raw) ?: return@addWebMessageListener
                                    if (!requestSequence.accept(request)) return@addWebMessageListener
                                    bridge.call(request, Plugin2LoginDocument(view, documentGeneration), proxy)
                                }
                            }
                            webChromeClient = Plugin2PagePermissionChromeClient(
                                webView = this@apply,
                                record = record,
                                pagePolicy = pagePolicy,
                                permissions = manager.permissionStore,
                                currentRecord = { store.findRecord(pluginId) },
                                isCurrentView = { this@apply === webViewRef },
                                isCurrentLogin = { isCurrentLoginRecord(record) },
                                canAdmitPermission = { pendingWebPermission == null && !mediaLauncherBusy },
                                documentGeneration = { documentGeneration },
                                onEnqueuePermission = { pending, allAppGranted ->
                                    pendingWebPermission = pending
                                    if (!allAppGranted) webPermissionAwaitingConsent = true
                                    else requestAndroidMediaPermissions(pending)
                                },
                                onCancelMedia = { req ->
                                    val cur = pendingWebPermission?.target as? Plugin2WebPermissionTarget.Media
                                    if (cur?.request === req) dismissPendingWebPermission(deny = false)
                                },
                                onCancelGeolocation = {
                                    if (pendingWebPermission?.target is Plugin2WebPermissionTarget.Geolocation) {
                                        dismissPendingWebPermission(deny = false)
                                    }
                                },
                                appendLog = { level, message -> manager.appendLog(pluginId, level, message) },
                                onShowFileChooserCallback = { callback, acceptTypes, allowMultiple ->
                                    cancelPendingFileChooser()
                                    pendingFileChooser = callback
                                    try {
                                        if (allowMultiple) {
                                            fileChooserMultiLauncher.launch(acceptTypes)
                                        } else {
                                            fileChooserSingleLauncher.launch(acceptTypes)
                                        }
                                        true
                                    } catch (_: Throwable) {
                                        cancelPendingFileChooser()
                                        false
                                    }
                                },
                            )
                            webViewClient = Plugin2HostWebViewClient(
                                context = context,
                                appContext = appContext,
                                record = record,
                                permissions = manager.permissionStore,
                                pagePolicy = pagePolicy,
                                liveTheme = liveTheme,
                                isCurrentView = { it === webViewRef },
                                onBlockedExternal = { host, code ->
                                    val prev = blockedExternalNotice
                                    blockedExternalNotice = if (prev != null && prev.host == host && prev.reasonCode == code) {
                                        prev.copy(count = prev.count + 1)
                                    } else {
                                        BlockedExternalResourceNotice(host, code, 1)
                                    }
                                },
                                onPageNavigationStarted = { view, url ->
                                    pendingToolApproval?.result?.complete(false)
                                    cancelPendingFileChooser()
                                    errorMessage = null
                                    loading = true
                                    dismissPendingWebPermission(deny = true)
                                    documentGeneration++
                                    requestSequence = Plugin2PageRequestSequence()
                                    lastStartedPage = url?.takeIf { pagePolicy.pluginFile(it) != null }
                                    if (lastStartedPage == null) view?.stopLoading()
                                },
                                onPageLoaded = { loading = false },
                                onMainFrameError = { msg ->
                                    loading = false
                                    errorMessage = msg
                                },
                                onRenderGone = { view, _ ->
                                    if (view === webViewRef) {
                                        pendingToolApproval?.result?.complete(false)
                                        dismissPendingWebPermission(deny = true)
                                        cancelPendingFileChooser()
                                        loading = false
                                        errorMessage = "应用渲染进程异常中断，请点击刷新重试"
                                    }
                                },
                                appendLog = { level, message -> manager.appendLog(pluginId, level, message) },
                            )
                            webViewRef = this
                            issuedMediaGrants = emptyMap()
                            if (isCurrentLoginRecord(record)) loadUrl(targetPageUrl) else loading = false
                        }
                    },
                )
                }
                if (loading) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        InfiniteProgressIndicator(size = 24.dp)
                    }
                }
                blockedExternalNotice?.let { notice ->
                    Plugin2BlockedDomainPill(
                        notice = notice,
                        onOpenPermissions = { showMenuSheet = true },
                        onDismiss = { blockedExternalNotice = null },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }

    if (isImmersive) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(immersiveBgColor)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            WebViewContent(Modifier.fillMaxSize())
            Plugin2ImmersiveCapsulePill(
                immersiveBgColor = immersiveBgColor,
                onShowMenu = { showMenuSheet = true },
                onClose = onBack,
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }
    } else {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MiuixTheme.colorScheme.background,
            topBar = {
                SmallTopAppBar(
                    title = resolvedTitle,
                    navigationIcon = { MiuixBackButton(onClick = onBack) },
                    actions = {
                        IconButton(onClick = { showMenuSheet = true }) {
                            Icon(Icons.Rounded.MoreHoriz, contentDescription = "应用菜单")
                        }
                    },
                )
            },
        ) { innerPadding ->
            WebViewContent(Modifier.fillMaxSize().padding(innerPadding))
        }
    }

    if (showMenuSheet && record != null) {
        val permStates = remember(record, permRev) { manager.permissionStore.listStates(record) }
        val storageSummary = remember(record, rev) { manager.storageEngine.summary(record.id) }
        Plugin2PageMenuDialog(
            record = record,
            originHost = pagePolicy.origin.removePrefix("https://"),
            storageSummary = storageSummary,
            permStates = permStates,
            hasPreferencesAction = record.manifest.contributes.preferences.isNotEmpty() && onOpenPreferences != null,
            onTogglePermission = { cap, next ->
                manager.permissionStore.setGrant(record.id, cap, next)
                if (cap == MiniAppPermissions.NETWORK_FETCH && next) blockedExternalNotice = null
            },
            onReload = { showMenuSheet = false; webViewRef?.reload() },
            onExport = { showMenuSheet = false; nexusAppExportLauncher.launch("${record.id}-v${record.version}.nexusapp") },
            onShowLogs = { showMenuSheet = false; showLogsDialog = true },
            onOpenPreferences = { showMenuSheet = false; onOpenPreferences?.invoke(record.id) },
            onCloseApp = { showMenuSheet = false; onBack() },
            onDismiss = { showMenuSheet = false },
        )
    }

    pendingToolApproval?.let { pending ->
        Plugin2PageToolApprovalDialog(
            request = pending.request,
            onReject = { pending.result.complete(false) },
            onApprove = { pending.result.complete(isCurrentLoginDocument(pending.document)) },
        )
    }

    if (webPermissionAwaitingConsent && pendingWebPermission != null && record != null) {
        val pending = pendingWebPermission!!
        Plugin2PageMediaConsentDialog(
            appName = record.manifest.name.resolve(),
            capabilities = pending.versions.keys,
            onReject = { dismissPendingWebPermission(deny = true) },
            onApprove = {
                if (pendingWebPermission === pending) {
                    val approved = if (isCurrentMediaRequest(pending))
                        manager.permissionStore.approveMediaRequest(pending.record, pending.versions) else null
                    if (approved == null) {
                        dismissPendingWebPermission()
                    } else {
                        val updated = pending.copy(versions = approved)
                        pendingWebPermission = updated
                        webPermissionAwaitingConsent = false
                        requestAndroidMediaPermissions(updated)
                    }
                }
            },
        )
    }

    if (showLogsDialog && record != null) {
        Plugin2PageLogsDialog(
            appName = record.manifest.name.resolve(),
            logs = manager.logsFor(record.id),
            onClear = { manager.clearLogs(record.id); showLogsDialog = false },
            onDismiss = { showLogsDialog = false },
        )
    }
}
