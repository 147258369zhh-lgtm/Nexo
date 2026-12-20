package io.github.mangi.nexo.agent.browser

import android.content.Context
import android.webkit.WebView
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * Focused action & smart-wait execution helpers extracted from [AgentBrowserSession] to keep
 * the session coordinator lean and under oversize gates.
 */
internal object BrowserSessionActionHelper {
    private const val DEFAULT_TEXT_CHARS = 8_000
    private const val MAX_TEXT_CHARS = 18_000
    val REGISTRY_ACTIONS = setOf("tab_list", "tab_new", "tab_switch", "tab_close", "open_for_user")
    val SUPPORTED_ACTIONS = setOf(
        "navigate", "preview_file", "open_for_user", "get_readable", "get_text",
        "find_elements", "click", "type", "select_option", "hover", "press_key", "drag_and_drop",
        "scroll", "screenshot", "get_page_info", "get_console", "get_network", "capture_network",
        "get_dom_tree", "get_storage", "inspect", "list_frames", "switch_frame", "eval_js",
        "handle_dialog", "tab_list", "tab_new", "tab_switch", "tab_close", "upload_file",
        "get_downloads", "save_archive", "set_viewport", "set_user_agent",
        "go_back", "go_forward", "reload", "wait_for_selector",
        "wait_for_network_idle", "wait_for_text", "wait_for_url", "wait_for_response",
        "macro_record_start", "macro_record_stop", "macro_list", "macro_run", "macro_delete",
        "profile_save", "profile_switch", "profile_list", "profile_delete", "export_cookies",
    )

    interface Host {
        val appContext: Context?
        val workspaceRootDir: File? get() = null
        val defaultUserAgent: String
        val fileTransferBridge: BrowserFileTransferBridge
        fun isAttachedActiveTab(tab: BrowserTabState): Boolean
        fun tabSummariesJson(): JSONArray
        fun navigate(args: JSONObject, tab: BrowserTabState): BrowserToolResult
        fun previewFile(args: JSONObject, resolver: BrowserLocalPreviewResolver?, tab: BrowserTabState): BrowserToolResult
        fun clickOnTab(args: JSONObject, tab: BrowserTabState): BrowserToolResult
        fun typeOnTab(args: JSONObject, tab: BrowserTabState): BrowserToolResult
        fun historyOrReload(action: String, delta: Int, tab: BrowserTabState): BrowserToolResult
        fun dispatchBlobDownload(view: WebView, blobUrl: String, fileName: String, mimeType: String?)
        fun requirePage(tab: BrowserTabState): WebView
        fun ensureWebView(tab: BrowserTabState): WebView
        fun evaluate(tab: BrowserTabState, view: WebView, script: String): JSONObject
        fun captureViewport(view: WebView, preview: Boolean = false): BrowserImage
        fun waitForVisualState(tab: BrowserTabState, view: WebView)
        fun waitForPostAction(tab: BrowserTabState)
        fun throwIfInterrupted(tab: BrowserTabState)
        fun baseEnvelope(action: String, ok: Boolean, status: String, tab: BrowserTabState): JSONObject
        fun mergeValue(target: JSONObject, value: JSONObject): JSONObject
        fun toolResult(envelope: JSONObject, images: List<BrowserImage> = emptyList()): BrowserToolResult
        fun <T> callOnMain(block: () -> T): T
        fun bootstrapDevToolsOnMain(tab: BrowserTabState, view: WebView)
        fun publishSnapshotOnMain()
    }

    fun dispatch(
        host: Host,
        action: String,
        args: JSONObject,
        tab: BrowserTabState,
        previewResolver: BrowserLocalPreviewResolver?,
    ): BrowserToolResult {
        val result = when (action) {
            "navigate" -> host.navigate(args, tab)
            "preview_file" -> host.previewFile(args, previewResolver, tab)
            "get_readable" -> readPage(host, args, tab, true)
            "get_text" -> readPage(host, args, tab, false)
            "find_elements" -> host.requirePage(tab).let { view ->
                val offset = args.optInt("offset", 0).coerceAtLeast(0)
                val maxItems = args.optInt("max_items", args.optInt("limit", 25)).coerceIn(1, BrowserSomScripts.MAX_SOM_REFS)
                host.toolResult(host.mergeValue(host.baseEnvelope(action, true, "ok", tab), host.evaluate(tab, view, BrowserDomScripts.findElements(BrowserDomInspectScripts.parseSelector(args, false), offset, maxItems))))
            }
            "click" -> host.clickOnTab(args, tab)
            "type" -> host.typeOnTab(args, tab)
            "select_option" -> selectOption(host, args, tab)
            "hover" -> hover(host, args, tab)
            "press_key" -> pressKey(host, args, tab)
            "drag_and_drop" -> dragAndDrop(host, args, tab)
            "scroll" -> scroll(host, args, tab)
            "screenshot" -> screenshot(host, args, tab)
            "get_page_info" -> host.requirePage(tab).let { view -> host.toolResult(host.mergeValue(host.baseEnvelope(action, true, "ok", tab), host.evaluate(tab, view, BrowserDomScripts.pageInfo()))) }
            "get_console" -> devToolsList(host, action, args, tab, isNetwork = false)
            "get_network" -> devToolsList(host, action, args, tab, isNetwork = true)
            "capture_network" -> captureNetwork(host, args, tab)
            "get_dom_tree" -> host.requirePage(tab).let { view ->
                val offset = args.optInt("offset", 0).coerceAtLeast(0)
                host.toolResult(host.mergeValue(host.baseEnvelope(action, true, "ok", tab), host.evaluate(tab, view, BrowserDomInspectScripts.domTree(BrowserDomInspectScripts.parseSelector(args, false), args.optInt("max_depth", 5), args.optInt("max_nodes", 120), offset))))
            }
            "get_storage" -> host.requirePage(tab).let { view -> host.toolResult(host.mergeValue(host.baseEnvelope(action, true, "ok", tab), host.evaluate(tab, view, BrowserDomInspectScripts.storageSnapshot())).put("cookies", BrowserCookieIsolation.extractCookieSummary(tab.url).toJson())) }
            "inspect" -> host.requirePage(tab).let { view ->
                host.toolResult(BrowserDomInspectScripts.buildInspectEnvelope(host.baseEnvelope("inspect", true, "ok", tab), args, tab, host.tabSummariesJson()) { host.evaluate(tab, view, it) })
            }
            "list_frames" -> host.requirePage(tab).let { view -> host.toolResult(host.mergeValue(host.baseEnvelope(action, true, "ok", tab), host.evaluate(tab, view, BrowserSomScripts.listFrames()))) }
            "switch_frame" -> switchFrame(host, args, tab)
            "eval_js" -> evalJs(host, args, tab)
            "handle_dialog" -> handleDialog(host, args, tab)
            "upload_file" -> host.requirePage(tab).let { view ->
                val res = host.fileTransferBridge.executeUpload(args, { host.evaluate(tab, view, it) }, { host.waitForPostAction(tab) })
                host.toolResult(host.mergeValue(host.baseEnvelope("upload_file", true, "ok", tab), res))
            }
            "get_downloads" -> host.fileTransferBridge.downloadsToJson(args.optInt("limit", 50).coerceIn(1, 100)).let { arr ->
                host.toolResult(host.baseEnvelope(action, true, "ok", tab).put("total", arr.length()).put("downloads", arr))
            }
            "save_archive" -> saveArchive(host, args, tab)
            "set_viewport" -> setViewport(host, args, tab)
            "set_user_agent" -> setUserAgent(host, args, tab)
            "go_back" -> host.historyOrReload(action, -1, tab)
            "go_forward" -> host.historyOrReload(action, 1, tab)
            "reload" -> host.historyOrReload(action, 0, tab)
            "wait_for_selector" -> waitForSelector(host, args, tab)
            "wait_for_network_idle" -> waitForNetworkIdle(host, args, tab)
            "wait_for_text" -> waitForText(host, args, tab)
            "wait_for_url" -> waitForUrl(host, args, tab)
            "wait_for_response" -> waitForResponse(host, args, tab)
            "macro_record_start" -> macroRecordStart(host, args, tab)
            "macro_record_stop" -> macroRecordStop(host, args, tab)
            "macro_list" -> macroList(host, tab)
            "macro_run" -> macroRun(host, args, tab)
            "macro_delete" -> macroDelete(host, args, tab)
            "profile_save" -> profileSave(host, args, tab)
            "profile_switch" -> profileSwitch(host, args, tab)
            "profile_list" -> profileList(host, tab)
            "profile_delete" -> profileDelete(host, args, tab)
            "export_cookies" -> exportCookies(host, args, tab)
            else -> throw BrowserSessionFailure("INVALID_ACTION", "浏览器 action 无效")
        }
        maybeRecordMacroStep(host, action, args, result)
        return result
    }

    fun drainDevTools(host: Host, tab: BrowserTabState, view: WebView) {
        val drained = runCatching { host.evaluate(tab, view, BrowserDomInspectScripts.drainDevTools()) }.getOrNull() ?: return
        runCatching { tab.devTools.drainJsEvents(drained) }
        val blobs = drained.optJSONArray("pendingBlobs") ?: return
        for (i in 0 until blobs.length()) {
            val item = blobs.optJSONObject(i) ?: continue
            val href = item.optString("url").trim()
            val fileName = item.optString("fileName").trim().ifEmpty { "download" }
            if (href.startsWith("blob:", ignoreCase = true)) {
                host.dispatchBlobDownload(view, href, fileName, null)
            } else if (href.startsWith("data:", ignoreCase = true)) {
                host.fileTransferBridge.enqueueDownload(
                    href,
                    contentDisposition = "attachment; filename=\"$fileName\"",
                    fallbackRootDir = host.appContext?.let { File(it.filesDir, "browser-downloads") },
                )
            }
        }
    }

    fun readPage(host: Host, args: JSONObject, tab: BrowserTabState, readable: Boolean): BrowserToolResult {
        val view = host.requirePage(tab)
        val offset = args.optInt("offset", 0).coerceIn(0, 200_000)
        val maxChars = args.optInt("max_chars", DEFAULT_TEXT_CHARS).coerceIn(256, MAX_TEXT_CHARS)
        val script = if (readable) BrowserDomScripts.readable(offset, maxChars)
        else BrowserDomScripts.text(BrowserDomInspectScripts.parseSelector(args, false), offset, maxChars, ref = BrowserDomInspectScripts.parseRef(args))
        return host.toolResult(
            host.mergeValue(host.baseEnvelope(if (readable) "get_readable" else "get_text", true, "ok", tab), host.evaluate(tab, view, script))
                .put("content_format", if (readable) "markdown" else "text"),
        )
    }

    fun devToolsList(host: Host, action: String, args: JSONObject, tab: BrowserTabState, isNetwork: Boolean): BrowserToolResult {
        val view = host.requirePage(tab)
        drainDevTools(host, tab, view)
        val errorsOnly = args.optBoolean("errors_only", false)
        val limit = args.optInt("limit", 50).coerceIn(1, BrowserDevToolsCollector.MAX_ENTRIES)
        val includeBodies = isNetwork && args.optBoolean("include_bodies", tab.devTools.captureBodiesEnabled)
        val urlPattern = if (isNetwork) args.optString("url_pattern").trim().takeIf(String::isNotBlank) else null
        val arr = if (isNetwork) tab.devTools.networkToJson(errorsOnly, limit, includeBodies, urlPattern) else tab.devTools.consoleToJson(errorsOnly, limit)
        val errCount = if (isNetwork) tab.devTools.networkErrorCount else tab.devTools.consoleErrorCount
        return host.toolResult(host.baseEnvelope(action, true, "ok", tab).put("total", arr.length()).put("error_count", errCount).put("entries", arr))
    }

    fun screenshot(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val annotate = args.optBoolean("annotate", false)
        val fullPage = args.optBoolean("full_page", false)
        var overlayInfo: JSONObject? = null
        if (annotate) {
            overlayInfo = host.evaluate(tab, view, BrowserSomScripts.showSomOverlays())
            host.waitForVisualState(tab, view)
        }
        val (captured, extraMeta) = try {
            if (fullPage) {
                BrowserCaptureHelper.captureFullPage(
                    view = view, appContext = host.appContext,
                    evaluate = { host.evaluate(tab, view, it) },
                    callOnMain = { block -> host.callOnMain(block) },
                    checkInterrupted = { host.throwIfInterrupted(tab) },
                    waitForVisualState = { host.waitForVisualState(tab, view) },
                )
            } else {
                host.captureViewport(view, false) to JSONObject().put("full_page", false)
            }
        } finally {
            if (annotate) runCatching { host.evaluate(tab, view, BrowserSomScripts.hideSomOverlays()) }
        }
        val env = host.mergeValue(host.baseEnvelope("screenshot", true, "ok", tab), extraMeta)
            .put("image_width", captured.width).put("image_height", captured.height).put("image_bytes", captured.bytes)
            .put("annotated", annotate)
        overlayInfo?.let { env.put("annotated_count", it.optInt("annotated_count", 0)) }
        return host.toolResult(env, listOfNotNull(captured.takeIf { args.optBoolean("read_image", true) }))
    }

    fun saveArchive(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val format = args.optString("format", "mhtml")
        val fileName = args.optString("file_name").trim().takeIf(String::isNotBlank)
        val res = BrowserCaptureHelper.saveArchive(
            format = format, requestedName = fileName, tab = tab, view = view, appContext = host.appContext,
            fileTransferBridge = host.fileTransferBridge, evaluate = { host.evaluate(tab, view, it) },
            callOnMainUnit = { block -> host.callOnMain { block() } },
            waitForVisualState = { host.waitForVisualState(tab, view) },
        )
        return host.toolResult(host.mergeValue(host.baseEnvelope("save_archive", true, "ok", tab), res))
    }

    fun setViewport(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.ensureWebView(tab)
        val preset = args.optString("preset").trim().takeIf(String::isNotBlank)
        val width = if (args.has("width") && !args.isNull("width")) args.optInt("width") else null
        val height = if (args.has("height") && !args.isNull("height")) args.optInt("height") else null
        val res = host.callOnMain {
            BrowserCaptureHelper.applyViewportOnMain(
                view = view, tab = tab, appContext = host.appContext,
                attachedToWindow = host.isAttachedActiveTab(tab),
                preset = preset, width = width, height = height, defaultUserAgent = host.defaultUserAgent,
            ).also { host.publishSnapshotOnMain() }
        }
        return host.toolResult(host.mergeValue(host.baseEnvelope("set_viewport", true, "ok", tab), res))
    }

    fun setUserAgent(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.ensureWebView(tab)
        val ua = args.optString("user_agent").trim().takeIf(String::isNotBlank)
        val preset = args.optString("preset").trim().takeIf(String::isNotBlank)
        val stealth = args.optBoolean("stealth", false)
        val res = host.callOnMain {
            BrowserCaptureHelper.applyUserAgentOnMain(view, tab, host.defaultUserAgent, ua, preset, stealth)
                .also { host.publishSnapshotOnMain() }
        }
        return host.toolResult(host.mergeValue(host.baseEnvelope("set_user_agent", true, "ok", tab), res))
    }

    fun selectOption(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val target = BrowserDomInspectScripts.parseTarget(args)
        val valueArg = if (args.has("value") && !args.isNull("value")) args.optString("value") else null
        val labelArg = if (args.has("label") && !args.isNull("label")) args.optString("label") else null
        val indexArg = if (args.has("index") && !args.isNull("index")) args.optInt("index") else null
        val checkedArg = if (args.has("checked") && !args.isNull("checked")) args.optBoolean("checked") else null
        val view = host.requirePage(tab)
        val res = host.evaluate(
            tab, view,
            BrowserInteractionScripts.selectOption(target.ref, target.selector, target.x, target.y, valueArg, labelArg, indexArg, checkedArg),
        )
        host.waitForPostAction(tab)
        return host.toolResult(host.mergeValue(host.baseEnvelope("select_option", true, "ok", tab), res))
    }

    fun hover(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val target = BrowserDomInspectScripts.parseTarget(args)
        val view = host.requirePage(tab)
        val res = host.evaluate(tab, view, BrowserInteractionScripts.hover(target.ref, target.selector, target.x, target.y))
        return host.toolResult(host.mergeValue(host.baseEnvelope("hover", true, "ok", tab), res))
    }

    fun pressKey(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val key = args.optString("key").trim().ifEmpty { throw BrowserSessionFailure("INVALID_ARGUMENT", "press_key 缺少 key") }
        val target = BrowserDomInspectScripts.parseTarget(args, required = false)
        val view = host.requirePage(tab)
        val res = host.evaluate(
            tab, view,
            BrowserInteractionScripts.pressKey(
                key = key, ref = target.ref, selector = target.selector, x = target.x, y = target.y,
                ctrl = args.optBoolean("ctrl", false), meta = args.optBoolean("meta", false),
                shift = args.optBoolean("shift", false), alt = args.optBoolean("alt", false),
            ),
        )
        host.waitForPostAction(tab)
        return host.toolResult(host.mergeValue(host.baseEnvelope("press_key", true, "ok", tab), res))
    }

    fun dragAndDrop(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val src = BrowserDomInspectScripts.parseTarget(args)
        val dst = BrowserDomInspectScripts.parseTarget(
            args, refKey = "target_ref", selectorKey = "target_selector", xKey = "target_coordinate_x", yKey = "target_coordinate_y",
        )
        val view = host.requirePage(tab)
        val res = host.evaluate(
            tab, view,
            BrowserInteractionScripts.dragAndDrop(src.ref, src.selector, src.x, src.y, dst.ref, dst.selector, dst.x, dst.y),
        )
        host.waitForPostAction(tab)
        return host.toolResult(host.mergeValue(host.baseEnvelope("drag_and_drop", true, "ok", tab), res))
    }

    fun scroll(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val direction = args.optString("direction", "down").lowercase(Locale.ROOT)
            .takeIf { it in setOf("up", "down", "left", "right") }
            ?: throw BrowserSessionFailure("INVALID_ARGUMENT", "direction 仅支持 up、down、left 或 right")
        val ref = BrowserDomInspectScripts.parseRef(args)
        val selector = BrowserDomInspectScripts.parseSelector(args, false)
        val value = host.evaluate(tab, view, BrowserDomScripts.scroll(selector, direction, args.optInt("amount", 600).coerceIn(1, 5_000), ref = ref))
        host.waitForVisualState(tab, view)
        return host.toolResult(host.mergeValue(host.baseEnvelope("scroll", true, "ok", tab), value))
    }

    fun switchFrame(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val rawFrame = args.opt("frame")?.takeUnless { it === JSONObject.NULL }?.toString()?.trim().orEmpty().ifEmpty { "top" }
        val res = host.evaluate(tab, view, BrowserSomScripts.switchFrame(rawFrame))
        tab.activeFrameDescriptor = res.optString("active_frame", "top")
        return host.toolResult(host.mergeValue(host.baseEnvelope("switch_frame", true, "ok", tab), res))
    }

    fun evalJs(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val code = args.optString("script").trim().ifEmpty { args.optString("expression").trim() }
        if (code.isEmpty()) throw BrowserSessionFailure("INVALID_ARGUMENT", "eval_js 缺少 script")
        val view = host.requirePage(tab)
        val res = host.evaluate(tab, view, BrowserInteractionScripts.evalJs(code))
        return host.toolResult(host.mergeValue(host.baseEnvelope("eval_js", true, "ok", tab), res))
    }

    fun handleDialog(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val accept = args.optBoolean("accept", true)
        val promptText = if (args.has("prompt_text") && !args.isNull("prompt_text")) args.optString("prompt_text") else null
        val dialogId = args.optString("dialog_id").trim().takeIf(String::isNotBlank)
        val handled = host.callOnMain { tab.dialogs.handle(accept = accept, promptText = promptText, dialogId = dialogId) }
        val remaining = tab.dialogs.pendingToJson()
        val env = host.baseEnvelope("handle_dialog", handled != null, if (handled != null) "ok" else "no_dialog", tab)
            .put("handled", handled != null)
            .put("accept", accept)
            .put("remaining_dialogs", remaining)
        if (handled != null) env.put("dialog", handled.toJson()) else env.put("message", "当前没有待处理的网页弹窗")
        return host.toolResult(env)
    }

    fun captureNetwork(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val enabled = args.optBoolean("enabled", true)
        val pattern = args.optString("url_pattern").trim().takeIf(String::isNotBlank)
        val maxBody = args.optInt("max_body_chars", BrowserDevToolsCollector.MAX_BODY_CHARS).coerceIn(512, BrowserDevToolsCollector.MAX_BODY_CHARS)
        tab.devTools.configureBodyCapture(enabled, pattern, maxBody)
        val view = tab.webView
        val pageStatus = if (view != null && tab.url.isNotBlank()) {
            runCatching {
                host.bootstrapDevToolsOnMain(tab, view)
                host.evaluate(tab, view, BrowserInteractionScripts.configureNetworkCapture(enabled, pattern, maxBody))
            }.getOrElse { JSONObject().put("configured", true) }
        } else JSONObject().put("configured", true)
        return host.toolResult(
            host.mergeValue(host.baseEnvelope("capture_network", true, "ok", tab), pageStatus)
                .put("enabled", enabled)
                .put("url_pattern", pattern ?: JSONObject.NULL)
                .put("max_body_chars", maxBody),
        )
    }

    fun waitForSelector(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val selector = BrowserDomInspectScripts.parseSelector(args, required = true)!!
        val state = args.optString("state", "visible").trim().lowercase(Locale.ROOT)
            .takeIf { it in setOf("visible", "attached", "hidden") }
            ?: throw BrowserSessionFailure("INVALID_ARGUMENT", "state 仅支持 visible、attached 或 hidden")
        val deadline = System.currentTimeMillis() + args.optLong("timeout_ms", 5_000L).coerceIn(500L, 30_000L)
        var last = JSONObject().put("found", false).put("visible", false).put("state", state)
        while (System.currentTimeMillis() < deadline) {
            val revision = tab.queue.revision
            host.throwIfInterrupted(tab)
            last = host.evaluate(tab, view, BrowserDomScripts.selectorState(selector, state))
            if (last.optBoolean("found")) {
                return host.toolResult(host.mergeValue(host.baseEnvelope("wait_for_selector", true, "ok", tab), last).put("selector", selector.take(240)))
            }
            tab.queue.awaitChange(revision, minOf(200L, deadline - System.currentTimeMillis())) { host.throwIfInterrupted(tab) }
        }
        return host.toolResult(host.mergeValue(host.baseEnvelope("wait_for_selector", false, "not_found", tab), last).put("code", "ELEMENT_NOT_FOUND").put("message", "等待的网页元素未达到预期状态($state)"))
    }

    fun waitForNetworkIdle(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val idleMs = args.optLong("idle_ms", 500L).coerceIn(100L, 10_000L)
        val deadline = System.currentTimeMillis() + args.optLong("timeout_ms", 8_000L).coerceIn(500L, 30_000L)
        var last = JSONObject().put("idle", false)
        while (System.currentTimeMillis() < deadline) {
            val revision = tab.queue.revision
            host.throwIfInterrupted(tab)
            last = host.evaluate(tab, view, BrowserInteractionScripts.waitNetworkIdleState(idleMs))
            if (!tab.isLoading && last.optBoolean("idle")) {
                drainDevTools(host, tab, view)
                return host.toolResult(host.mergeValue(host.baseEnvelope("wait_for_network_idle", true, "ok", tab), last))
            }
            tab.queue.awaitChange(revision, minOf(150L, deadline - System.currentTimeMillis())) { host.throwIfInterrupted(tab) }
        }
        return host.toolResult(host.mergeValue(host.baseEnvelope("wait_for_network_idle", false, "timeout", tab), last).put("code", "NETWORK_IDLE_TIMEOUT").put("message", "等待网络空闲超时"))
    }

    fun waitForText(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val needle = args.optString("text").trim().ifEmpty { throw BrowserSessionFailure("INVALID_ARGUMENT", "wait_for_text 缺少 text") }
        val caseSensitive = args.optBoolean("case_sensitive", false)
        val deadline = System.currentTimeMillis() + args.optLong("timeout_ms", 5_000L).coerceIn(500L, 30_000L)
        var last = JSONObject().put("found", false)
        while (System.currentTimeMillis() < deadline) {
            val revision = tab.queue.revision
            host.throwIfInterrupted(tab)
            last = host.evaluate(tab, view, BrowserInteractionScripts.waitTextState(needle, caseSensitive))
            if (last.optBoolean("found")) {
                return host.toolResult(host.mergeValue(host.baseEnvelope("wait_for_text", true, "ok", tab), last).put("text_query", needle.take(160)))
            }
            tab.queue.awaitChange(revision, minOf(200L, deadline - System.currentTimeMillis())) { host.throwIfInterrupted(tab) }
        }
        return host.toolResult(host.mergeValue(host.baseEnvelope("wait_for_text", false, "not_found", tab), last).put("code", "TEXT_NOT_FOUND").put("message", "等待的网页文本未出现"))
    }

    fun waitForUrl(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val pattern = args.optString("url_pattern").trim().ifEmpty { args.optString("url").trim() }
        if (pattern.isEmpty()) throw BrowserSessionFailure("INVALID_ARGUMENT", "wait_for_url 缺少 url_pattern")
        val matcher = BrowserDevToolsCollector.buildUrlMatcher(pattern)!!
        val deadline = System.currentTimeMillis() + args.optLong("timeout_ms", 5_000L).coerceIn(500L, 30_000L)
        while (System.currentTimeMillis() < deadline) {
            val revision = tab.queue.revision
            host.throwIfInterrupted(tab)
            val liveUrl = tab.url.takeIf(matcher)
                ?: try {
                    host.evaluate(tab, view, "return { url: location.href };").optString("url")
                } catch (failure: BrowserSessionFailure) {
                    if (failure.code != "SCRIPT_FAILED") throw failure
                    ""
                }
            if (matcher(liveUrl)) {
                return host.toolResult(host.baseEnvelope("wait_for_url", true, "ok", tab).put("matched", true).put("matched_url", liveUrl).put("url_pattern", pattern.take(240)))
            }
            tab.queue.awaitChange(revision, minOf(150L, deadline - System.currentTimeMillis())) { host.throwIfInterrupted(tab) }
        }
        return host.toolResult(host.baseEnvelope("wait_for_url", false, "timeout", tab).put("matched", false).put("url_pattern", pattern.take(240)).put("code", "URL_WAIT_TIMEOUT").put("message", "等待网页 URL 匹配超时"))
    }

    fun waitForResponse(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val view = host.requirePage(tab)
        val pattern = args.optString("url_pattern").trim().ifEmpty { throw BrowserSessionFailure("INVALID_ARGUMENT", "wait_for_response 缺少 url_pattern") }
        val includeBodies = args.optBoolean("include_bodies", true)
        val sinceId = if (args.optBoolean("from_now", false)) tab.devTools.latestNetworkId else 0L
        val deadline = System.currentTimeMillis() + args.optLong("timeout_ms", 8_000L).coerceIn(500L, 30_000L)
        while (System.currentTimeMillis() < deadline) {
            val revision = tab.queue.revision
            host.throwIfInterrupted(tab)
            drainDevTools(host, tab, view)
            tab.devTools.findMatchingResponse(pattern, sinceId)?.let { entry ->
                return host.toolResult(host.baseEnvelope("wait_for_response", true, "ok", tab).put("matched", true).put("response", entry.toJson(includeBody = includeBodies)))
            }
            tab.queue.awaitChange(revision, minOf(150L, deadline - System.currentTimeMillis())) { host.throwIfInterrupted(tab) }
        }
        return host.toolResult(host.baseEnvelope("wait_for_response", false, "timeout", tab).put("matched", false).put("url_pattern", pattern.take(240)).put("code", "RESPONSE_WAIT_TIMEOUT").put("message", "等待匹配的网络响应超时"))
    }

    private class SessionExtensions(
        val macroEngine: BrowserMacroEngine,
        val profileVault: BrowserProfileVault,
        val cookieBridge: BrowserPlaywrightCookieBridge,
    )

    private val sessionExtensions = Collections.synchronizedMap(WeakHashMap<Host, SessionExtensions>())

    private fun extensionsFor(host: Host): SessionExtensions = synchronized(sessionExtensions) {
        sessionExtensions.getOrPut(host) {
            val filesDir = host.appContext?.filesDir
                ?: File(System.getProperty("java.io.tmpdir"), "nexo-browser-ext")
            SessionExtensions(
                macroEngine = BrowserMacroEngine(BrowserMacroStore(File(filesDir, BrowserMacroStore.DEFAULT_FILE_NAME))),
                profileVault = BrowserProfileVault(File(filesDir, BrowserProfileVault.VAULT_DIR_NAME)),
                cookieBridge = BrowserPlaywrightCookieBridge(
                    workspaceRootProvider = {
                        host.workspaceRootDir
                            ?: host.fileTransferBridge.getDownloadRootDir()?.parentFile
                            ?: host.appContext?.let { File(it.filesDir, "terminal-user/workspace") }
                    },
                ),
            )
        }
    }

    private fun maybeRecordMacroStep(host: Host, action: String, args: JSONObject, result: BrowserToolResult) {
        if (action.startsWith("macro_") || action.startsWith("profile_") || action == "export_cookies") return
        val ext = synchronized(sessionExtensions) { sessionExtensions[host] } ?: return
        if (!ext.macroEngine.isRecording()) return
        val json = runCatching { JSONObject(result.content) }.getOrNull() ?: return
        runCatching { ext.macroEngine.recordStepFromAction(action, args, json) }
    }

    private fun macroRecordStart(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val name = args.optString("macro_name").trim().ifEmpty { args.optString("name").trim() }
        val desc = args.optString("description").trim()
        val payload = extensionsFor(host).macroEngine.startRecording(name, desc)
        return host.toolResult(host.mergeValue(host.baseEnvelope("macro_record_start", true, "ok", tab), payload))
    }

    private fun macroRecordStop(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val save = args.optBoolean("save", true)
        val payload = extensionsFor(host).macroEngine.stopRecording(save)
        return host.toolResult(host.mergeValue(host.baseEnvelope("macro_record_stop", true, "ok", tab), payload))
    }

    private fun macroList(host: Host, tab: BrowserTabState): BrowserToolResult {
        val engine = extensionsFor(host).macroEngine
        val macros = engine.listMacros()
        val arr = JSONArray().apply { macros.forEach { put(it.summaryJson()) } }
        val env = host.baseEnvelope("macro_list", true, "ok", tab)
            .put("total", macros.size)
            .put("recording", engine.isRecording())
            .put("macros", arr)
        engine.activeRecordingName()?.let { env.put("active_recording", it) }
        return host.toolResult(env)
    }

    private fun macroDelete(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val name = args.optString("macro_name").trim().ifEmpty { args.optString("name").trim() }
        val deleted = extensionsFor(host).macroEngine.deleteMacro(name)
        val env = host.baseEnvelope("macro_delete", deleted, if (deleted) "ok" else "not_found", tab)
            .put("macro_name", name)
            .put("deleted", deleted)
        if (!deleted) env.put("code", "MACRO_NOT_FOUND").put("message", "未找到浏览器宏：$name")
        return host.toolResult(env)
    }

    private fun macroRun(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val name = args.optString("macro_name").trim().ifEmpty { args.optString("name").trim() }
        val maxSteps = args.optInt("max_steps", BrowserMacroEngine.MAX_STEPS_PER_MACRO)
        val executor = object : BrowserMacroStepExecutor {
            override fun navigate(url: String, timeoutMs: Long?): JSONObject {
                val navArgs = JSONObject().put("url", url).apply { timeoutMs?.let { put("timeout_ms", it) } }
                return JSONObject(host.navigate(navArgs, tab).content)
            }

            override fun runStep(step: BrowserMacroStep, resolvedSelector: String?): JSONObject {
                val stepArgs = JSONObject().apply {
                    resolvedSelector?.let { put("selector", it) }
                    step.text?.let { put("text", it) }
                    put("clear", step.clear)
                    put("submit", step.submit)
                    step.value?.let { put("value", it) }
                    step.label?.let { put("label", it) }
                    step.index?.let { put("index", it) }
                    step.checked?.let { put("checked", it) }
                    step.key?.let { put("key", it) }
                    put("ctrl", step.ctrl)
                    put("meta", step.meta)
                    put("shift", step.shift)
                    put("alt", step.alt)
                    step.direction?.let { put("direction", it) }
                    step.amount?.let { put("amount", it) }
                    step.state?.let { put("state", it) }
                    step.timeoutMs?.let { put("timeout_ms", it) }
                }
                val toolRes = when (step.action) {
                    "click" -> host.clickOnTab(stepArgs, tab)
                    "type" -> host.typeOnTab(stepArgs, tab)
                    "select_option" -> selectOption(host, stepArgs, tab)
                    "press_key" -> pressKey(host, stepArgs, tab)
                    "scroll" -> scroll(host, stepArgs, tab)
                    "wait_for_selector" -> waitForSelector(host, stepArgs, tab)
                    "extract" -> readPage(host, stepArgs, tab, readable = step.readable)
                    else -> throw BrowserSessionFailure("INVALID_MACRO_STEP", "不支持的宏步骤：${step.action}")
                }
                return JSONObject(toolRes.content)
            }

            override fun findFallbackSelector(signature: BrowserElementSignature): String? {
                val view = host.requirePage(tab)
                val res = host.evaluate(tab, view, BrowserMacroEngine.buildSelfHealingSelectorScript(signature))
                return if (res.optBoolean("found")) res.optString("selector").trim().takeIf(String::isNotEmpty) else null
            }

            override fun checkInterrupted() = host.throwIfInterrupted(tab)
        }
        val outcome = extensionsFor(host).macroEngine.replay(name, executor, maxSteps)
        val env = host.mergeValue(
            host.baseEnvelope("macro_run", outcome.ok, if (outcome.ok) "ok" else "error", tab),
            outcome.toJson(),
        )
        return host.toolResult(env)
    }

    private fun profileSave(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val name = args.optString("profile_name").trim().ifEmpty { args.optString("name").trim() }
        val domains = parseStringList(args, "domains")
        val saved = extensionsFor(host).profileVault.saveProfile(name, domains, tab.url)
        return host.toolResult(host.baseEnvelope("profile_save", true, "ok", tab).put("profile", saved.toJson()))
    }

    private fun profileSwitch(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val name = args.optString("profile_name").trim().ifEmpty { args.optString("name").trim() }
        val autoSaveDomains = parseStringList(args, "domains")
        val restored = extensionsFor(host).profileVault.switchProfile(name, autoSaveDomains, tab.url)
        return host.toolResult(host.baseEnvelope("profile_switch", true, "ok", tab).put("profile", restored.toJson()))
    }

    private fun profileList(host: Host, tab: BrowserTabState): BrowserToolResult {
        val vault = extensionsFor(host).profileVault
        val profiles = vault.listProfiles()
        val arr = JSONArray().apply { profiles.forEach { put(it.toJson()) } }
        return host.toolResult(
            host.baseEnvelope("profile_list", true, "ok", tab)
                .put("active_profile", vault.activeProfileName())
                .put("total", profiles.size)
                .put("profiles", arr),
        )
    }

    private fun profileDelete(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val name = args.optString("profile_name").trim().ifEmpty { args.optString("name").trim() }
        val deleted = extensionsFor(host).profileVault.deleteProfile(name)
        val env = host.baseEnvelope("profile_delete", deleted, if (deleted) "ok" else "not_found", tab)
            .put("profile_name", name)
            .put("deleted", deleted)
        if (!deleted) env.put("code", "PROFILE_NOT_FOUND").put("message", "未找到浏览器配置档：$name")
        return host.toolResult(env)
    }

    private fun exportCookies(host: Host, args: JSONObject, tab: BrowserTabState): BrowserToolResult {
        val domains = parseStringList(args, "domains")
        val format = args.optString("format", BrowserPlaywrightCookieBridge.FORMAT_PLAYWRIGHT)
        val ttl = args.optLong("ttl_seconds", BrowserPlaywrightCookieBridge.DEFAULT_TTL_SECONDS)
        val receipt = extensionsFor(host).cookieBridge.exportCookies(domains, format, ttl)
        return host.toolResult(host.mergeValue(host.baseEnvelope("export_cookies", true, "ok", tab), receipt.toJson()))
    }

    private fun parseStringList(args: JSONObject, key: String): List<String> {
        val raw = args.opt(key) ?: return emptyList()
        return when (raw) {
            is JSONArray -> (0 until raw.length()).mapNotNull { i -> raw.optString(i).trim().takeIf(String::isNotEmpty) }
            is String -> raw.split(',').map(String::trim).filter(String::isNotEmpty)
            else -> emptyList()
        }
    }
}
