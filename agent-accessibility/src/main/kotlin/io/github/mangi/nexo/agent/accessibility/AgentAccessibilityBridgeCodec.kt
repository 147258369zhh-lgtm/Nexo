package io.github.mangi.nexo.agent.accessibility

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.Display
import io.github.mangi.nexo.agent.device.ScrollDirection
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON serialization helpers shared between the `:accessibility` Binder server and main-process client.
 */
object AgentAccessibilityBridgeCodec {
    internal fun encodeHistory(h: AccessibilityConnectionHistory): JSONObject = JSONObject()
        .put("connected", h.connected)
        .put("disconnectCount", h.disconnectCount)
        .apply {
            h.lastConnectedAtMs?.let { put("lastConnectedAtMs", it) }
            h.lastDisconnectedAtMs?.let { put("lastDisconnectedAtMs", it) }
            h.connectionBootCount?.let { put("connectionBootCount", it) }
            h.lastDisconnectReason?.let { put("lastDisconnectReason", it.name) }
        }

    internal fun decodeHistory(o: JSONObject): AccessibilityConnectionHistory = AccessibilityConnectionHistory(
        connected = o.optBoolean("connected", false),
        lastConnectedAtMs = if (o.has("lastConnectedAtMs") && !o.isNull("lastConnectedAtMs")) o.optLong("lastConnectedAtMs") else null,
        lastDisconnectedAtMs = if (o.has("lastDisconnectedAtMs") && !o.isNull("lastDisconnectedAtMs")) o.optLong("lastDisconnectedAtMs") else null,
        connectionBootCount = if (o.has("connectionBootCount") && !o.isNull("connectionBootCount")) o.optInt("connectionBootCount") else null,
        disconnectCount = o.optInt("disconnectCount", 0),
        lastDisconnectReason = o.optString("lastDisconnectReason").takeIf { it.isNotBlank() }
            ?.let { runCatching { AccessibilityDisconnectReason.valueOf(it) }.getOrNull() },
    )

    fun encodeNodeActionResult(r: NodeActionResult): JSONObject = JSONObject()
        .put("ok", r.ok)
        .put("code", r.code)
        .put("message", r.message)
        .put("method", r.method)
        .put("clipboardWritten", r.clipboardWritten)
        .apply { r.verified?.let { put("verified", it) } }

    // A partial or coerced failure could inadvertently authorize a second physical action.
    private fun JSONObject.validActionStatus(): Boolean {
        val ok = opt("ok") as? Boolean ?: return false
        val code = opt("code") as? String ?: return false
        val message = opt("message") as? String ?: return false
        if (opt("method") !is String) return false
        return if (ok) code.isEmpty() || code == "OK"
        else code.isNotBlank() && code != "OK" && message.isNotBlank()
    }

    fun decodeNodeActionResult(o: JSONObject): NodeActionResult? {
        if (!o.validActionStatus() || o.opt("clipboardWritten") !is Boolean ||
            (o.has("verified") && o.opt("verified") !is Boolean)
        ) return null
        val ok = o.getBoolean("ok")
        val method = o.getString("method")
        if (ok != method.isNotBlank() || (!ok && o.has("verified"))) return null
        return NodeActionResult(
            ok = ok,
            code = o.getString("code"),
            message = o.getString("message"),
            method = method,
            clipboardWritten = o.getBoolean("clipboardWritten"),
            verified = o.opt("verified") as? Boolean,
        )
    }

    fun encodeScrollActionResult(r: ScrollActionResult): JSONObject = JSONObject()
        .put("ok", r.ok)
        .put("direction", r.direction.name)
        .put("moved", r.moved)
        .put("code", r.code)
        .put("message", r.message)
        .put("method", r.method)
        .put("verifiedBy", r.verifiedBy)
        .put("elapsedMs", r.elapsedMs)
        .apply {
            r.atBoundary?.let { put("atBoundary", it) }
            r.deltaX?.let { put("deltaX", it) }
            r.deltaY?.let { put("deltaY", it) }
            r.targetIndex?.let { put("targetIndex", it) }
        }

    fun decodeScrollActionResult(o: JSONObject): ScrollActionResult? {
        if (!o.validActionStatus() || o.opt("moved") !is Boolean || o.opt("verifiedBy") !is String ||
            (o.has("atBoundary") && o.opt("atBoundary") !is Boolean)
        ) return null
        val direction = ScrollDirection.entries.firstOrNull { it.name == o.opt("direction") } ?: return null
        val elapsed = when (val ms = o.opt("elapsedMs")) {
            is Int -> ms.toLong()
            is Long -> ms
            else -> return null
        }
        if (elapsed < 0L) return null
        for (key in listOf("deltaX", "deltaY", "targetIndex")) {
            if (o.has(key) && o.opt(key) !is Int) return null
        }
        val ok = o.getBoolean("ok")
        val moved = o.getBoolean("moved")
        val boundary = o.opt("atBoundary") as? Boolean
        if (ok != (moved || boundary == true)) return null
        return ScrollActionResult(
            ok = ok,
            direction = direction,
            moved = moved,
            atBoundary = boundary,
            code = o.getString("code"),
            message = o.getString("message"),
            method = o.getString("method"),
            deltaX = o.opt("deltaX") as? Int,
            deltaY = o.opt("deltaY") as? Int,
            verifiedBy = o.getString("verifiedBy"),
            elapsedMs = elapsed,
            targetIndex = o.opt("targetIndex") as? Int,
        )
    }

    fun encodeClipboardResult(r: ClipboardReadResult): JSONObject = JSONObject()
        .put("ok", r.ok)
        .put("text", r.text)
        .put("code", r.code)

    fun decodeClipboardResult(o: JSONObject): ClipboardReadResult =
        ClipboardReadResult(
            ok = o.optBoolean("ok", false),
            text = o.optString("text"),
            code = o.optString("code"),
        )

    fun encodeUiNode(n: UiNode): JSONObject = JSONObject()
        .put("index", n.index)
        .put("text", n.text)
        .put("desc", n.desc)
        .put("className", n.className)
        .put("packageName", n.packageName)
        .put("viewId", n.viewId)
        .put("left", n.bounds.left)
        .put("top", n.bounds.top)
        .put("right", n.bounds.right)
        .put("bottom", n.bounds.bottom)
        .put("clickable", n.clickable)
        .put("longClickable", n.longClickable)
        .put("scrollable", n.scrollable)
        .put("focused", n.focused)
        .put("editable", n.editable)
        .put("password", n.password)
        .put("enabled", n.enabled)
        .put("selected", n.selected)
        .put("hint", n.hint)
        .apply { n.checked?.let { put("checked", it) } }

    fun decodeUiNode(o: JSONObject): UiNode =
        UiNode(
            index = o.getInt("index"),
            text = o.optString("text"),
            desc = o.optString("desc"),
            className = o.optString("className"),
            packageName = o.optString("packageName"),
            viewId = o.optString("viewId"),
            bounds = Rect(o.optInt("left"), o.optInt("top"), o.optInt("right"), o.optInt("bottom")),
            clickable = o.optBoolean("clickable"),
            longClickable = o.optBoolean("longClickable"),
            scrollable = o.optBoolean("scrollable"),
            focused = o.optBoolean("focused"),
            editable = o.optBoolean("editable"),
            password = o.optBoolean("password"),
            enabled = o.optBoolean("enabled"),
            checked = if (o.has("checked") && !o.isNull("checked")) o.optBoolean("checked") else null,
            selected = o.optBoolean("selected"),
            hint = o.optString("hint"),
        )

    fun encodeSnapshot(s: NodeSnapshot): JSONObject = JSONObject()
        .put("id", s.id)
        .put("serviceToken", s.serviceToken)
        .put("packageName", s.packageName)
        .put("windowId", s.windowId)
        .put("contentGeneration", s.contentGeneration)
        .put("capturedAtElapsedMs", s.capturedAtElapsedMs)
        .put("truncated", s.truncated)
        .put("displayId", s.displayId)
        .put("nodes", JSONArray().apply { s.nodes.forEach { put(encodeUiNode(it)) } })

    fun decodeSnapshot(o: JSONObject): NodeSnapshot {
        val arr = o.optJSONArray("nodes") ?: JSONArray()
        val nodes = buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { add(decodeUiNode(it)) }
            }
        }
        return NodeSnapshot(
            id = o.getString("id"),
            serviceToken = o.optLong("serviceToken", 0L),
            packageName = o.optString("packageName"),
            windowId = o.optInt("windowId", 0),
            contentGeneration = o.optLong("contentGeneration", 0L),
            capturedAtElapsedMs = o.optLong("capturedAtElapsedMs", 0L),
            truncated = o.optBoolean("truncated", false),
            indexedNodes = emptyList(),
            displayId = o.optInt("displayId", Display.DEFAULT_DISPLAY),
            prebuiltNodes = nodes,
        )
    }

    fun encodeScreenshotMeta(
        r: ScreenshotCaptureResult,
        pngPath: String?,
    ): JSONObject = JSONObject()
        .put("pngPath", pngPath ?: "")
        .put("complete", r.complete)
        .put("expectedWindows", r.expectedWindows)
        .put("capturedWindows", r.capturedWindows)
        .put("missingWindowIds", JSONArray(r.missingWindowIds))
        .put(
            "failureCodes",
            JSONObject().apply { r.failureCodes.forEach { (k, v) -> put(k.toString(), v) } },
        )
        .put("timedOut", r.timedOut)
        .put("criticalWindowMissing", r.criticalWindowMissing)

    fun decodeScreenshotResult(
        o: JSONObject,
        bitmap: Bitmap?,
    ): ScreenshotCaptureResult {
        val missing = buildList {
            val arr = o.optJSONArray("missingWindowIds") ?: JSONArray()
            for (i in 0 until arr.length()) add(arr.optInt(i))
        }
        val codes = linkedMapOf<Int, Int>()
        o.optJSONObject("failureCodes")?.let { fc ->
            val keys = fc.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                k.toIntOrNull()?.let { id -> codes[id] = fc.optInt(k) }
            }
        }
        return ScreenshotCaptureResult(
            bitmap = bitmap,
            complete = o.optBoolean("complete", false) && (bitmap != null || !o.optBoolean("complete")),
            expectedWindows = o.optInt("expectedWindows", 0),
            capturedWindows = o.optInt("capturedWindows", 0),
            missingWindowIds = missing,
            failureCodes = codes,
            timedOut = o.optBoolean("timedOut", false),
            criticalWindowMissing = o.optBoolean("criticalWindowMissing", false),
        )
    }
}
