package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.File

fun interceptPluginPageRequest(
    appContext: Context,
    record: Plugin2Record,
    permissions: MiniAppPermissionStore,
    pagePolicy: Plugin2PageBridgePolicy,
    request: WebResourceRequest?,
    rootCss: String,
    onBlockedExternal: (host: String, code: String) -> Unit,
): WebResourceResponse = servePageRequest(
    appContext, record, permissions, pagePolicy, request, rootCss,
    fallbackEntry = record.manifest.miniApp?.takeIf { it.spaFallback }?.entry,
    onBlockedExternal = onBlockedExternal,
    rootDirectory = { File(record.installDir).canonicalFile },
)

// Inspection may be reading a validated draft, even when an installed record also exists.
internal fun interceptPluginPageRequest(
    appContext: Context,
    target: Plugin2InspectTarget,
    permissions: MiniAppPermissionStore,
    pagePolicy: Plugin2PageBridgePolicy,
    request: WebResourceRequest?,
    rootCss: String,
): WebResourceResponse = servePageRequest(
    appContext, target.record, permissions, pagePolicy, request, rootCss,
    fallbackEntry = target.fallbackEntry.takeIf { target.spaFallback },
    onBlockedExternal = null,
    rootDirectory = { target.rootDir },
)

private fun servePageRequest(
    appContext: Context,
    record: Plugin2Record?,
    permissions: MiniAppPermissionStore,
    pagePolicy: Plugin2PageBridgePolicy,
    request: WebResourceRequest?,
    rootCss: String,
    fallbackEntry: String?,
    onBlockedExternal: ((String, String) -> Unit)?,
    rootDirectory: () -> File,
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
        val root = rootDirectory()
        var file = File(root, relativePath).canonicalFile
        if ((!file.isFile || file == root) &&
            fallbackEntry != null &&
            request.isForMainFrame &&
            !relativePath.substringAfterLast('/').contains('.')
        ) {
            file = File(root, fallbackEntry).canonicalFile
        }
        if (file == root || !file.toPath().startsWith(root.toPath())) {
            return Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_NOT_ALLOWED)
        }
        val allowedOrigins = Plugin2PageAssetServer.allowedOriginsForRecord(record, permissions)
        Plugin2PageAssetServer.servePluginFile(file, allowedOrigins)
    }.getOrElse { Plugin2PageAssetServer.blockedPageRequest(Plugin2PageAssetServer.RequestFailure.RESOURCE_UNAVAILABLE) }
}
