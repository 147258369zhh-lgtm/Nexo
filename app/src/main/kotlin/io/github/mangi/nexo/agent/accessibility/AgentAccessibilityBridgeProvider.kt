package io.github.mangi.nexo.agent.accessibility

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.Process
import android.view.Display
import io.github.mangi.nexo.agent.device.ScrollAmount
import io.github.mangi.nexo.agent.device.ScrollDirection
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Runs inside the dedicated `:accessibility` process alongside [AgentAccessibilityService].
 * Exposes an authenticated same-UID Binder to the main app process so UI task-swipe termination
 * on ColorOS does not drop Accessibility permissions.
 */
open class AgentAccessibilityBridgeProvider : ContentProvider() {
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(AgentAccessibilityBridge.DESCRIPTOR)
                return true
            }
            if (code != AgentAccessibilityBridge.TRANSACT_CALL) {
                return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(AgentAccessibilityBridge.DESCRIPTOR)
            require(getCallingUid() == Process.myUid()) { "ACCESSIBILITY_BRIDGE_CALLER_DENIED" }
            val raw = data.readString().orEmpty()
            val response = handleRpc(raw)
            reply?.writeNoException()
            reply?.writeString(response.toString())
            return true
        }
    }

    override fun onCreate(): Boolean {
        context?.applicationContext?.cacheDir?.let { AccessibilityScreenshotTempStore(it).cleanup() }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        require(Binder.getCallingUid() == Process.myUid()) { "ACCESSIBILITY_BRIDGE_CALLER_DENIED" }
        if (method != AgentAccessibilityBridge.METHOD_GET_BINDER) return Bundle.EMPTY
        return Bundle().apply {
            putBinder(AgentAccessibilityBridge.KEY_BINDER, binder)
        }
    }

    private fun handleRpc(raw: String): JSONObject {
        val req = runCatching { JSONObject(raw) }.getOrElse {
            return JSONObject().put("ok", false).put("error", "INVALID_JSON")
        }
        val op = req.optString("op")
        val service = AgentAccessibilityService.current()

        if (op == "ping") {
            return JSONObject().put("ok", true).put("available", service != null)
        }
        if (op == "health_history") {
            val ctx = context?.applicationContext
            val local = if (ctx != null) AgentAccessibilityHealth.localHistory(ctx) else null
            return JSONObject().put("ok", true).apply {
                if (local != null) put("history", AgentAccessibilityBridgeCodec.encodeHistory(local))
            }
        }
        if (service == null) {
            return JSONObject().put("ok", false).put("error", "ACCESSIBILITY_DISCONNECTED")
        }

        return try {
            when (op) {
                "currentPackageName" -> {
                    val pkg = service.currentPackageName(req.optInt("displayId", Display.DEFAULT_DISPLAY))
                    JSONObject().put("ok", true).put("value", pkg ?: JSONObject.NULL)
                }
                "displaySize" -> {
                    val size = service.displaySize(req.optInt("displayId", Display.DEFAULT_DISPLAY))
                    if (size == null) JSONObject().put("ok", true).put("present", false)
                    else JSONObject().put("ok", true).put("present", true).put("width", size.first).put("height", size.second)
                }
                "observeApplicationWindowFocus" -> {
                    val obs = service.observeApplicationWindowFocus(req.optInt("displayId", Display.DEFAULT_DISPLAY))
                    JSONObject().put("ok", true).put("value", obs.name)
                }
                "packageWindowVisibility" -> {
                    val v = service.packageWindowVisibility(req.getString("packageName"))
                    JSONObject().put("ok", true).put("value", v.name)
                }
                "awaitPackageWindowGone" -> {
                    val gone = service.awaitPackageWindowGone(
                        packageName = req.getString("packageName"),
                        timeoutMillis = req.optLong("timeoutMillis", 1_000L),
                        minimumWaitMillis = req.optLong("minimumWaitMillis", 160L),
                        stableMillis = req.optLong("stableMillis", 80L),
                    )
                    JSONObject().put("ok", true).put("value", gone)
                }
                "queryMainText" -> {
                    val sample = service.queryMainText(
                        TextWaitQuery(req.getString("text"), req.getBoolean("includeDesc"), req.getString("matchMode")),
                        if (req.has("previous")) req.getLong("previous") else null, req.getLong("waitMs"),
                    )
                    JSONObject().put("ok", sample != null).apply {
                        sample?.let {
                            put("revision", it.revision)
                            put("allowShellFallback", it.allowShellFallback)
                            it.match?.let { node -> put("match", AgentAccessibilityBridgeCodec.encodeUiNode(node)) }
                        }
                    }
                }
                "displayChangeRevision" -> {
                    val revision = service.displayChangeRevision(
                        req.getInt("displayId"),
                        if (req.has("previous")) req.getLong("previous") else null,
                        req.optLong("waitMs"),
                    )
                    JSONObject().put("ok", revision != null).apply { revision?.let { put("revision", it) } }
                }
                "captureNodeSnapshot" -> {
                    val snap = service.captureNodeSnapshot(
                        maxNodes = req.optInt("maxNodes", 80),
                        displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY),
                        cacheSnapshot = req.optBoolean("cacheSnapshot", true),
                    )
                    JSONObject().put("ok", true).apply {
                        if (snap != null) put("snapshot", AgentAccessibilityBridgeCodec.encodeSnapshot(snap))
                    }
                }
                "clickNode" -> {
                    val snap = service.findCachedSnapshot(req.optString("snapshotId"))
                    val res = if (snap == null) {
                        NodeActionResult.failure("STALE_OBSERVATION", "屏幕观察已过期，请重新观察")
                    } else {
                        service.clickNode(snap, req.getInt("index"), expectedLease = null, verifyLeaseInProcess = false)
                    }
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "longClickNode" -> {
                    val snap = service.findCachedSnapshot(req.optString("snapshotId"))
                    val res = if (snap == null) {
                        NodeActionResult.failure("STALE_OBSERVATION", "屏幕观察已过期，请重新观察")
                    } else {
                        service.longClickNode(
                            snap,
                            req.getInt("index"),
                            req.optLong("durationMs", 600L),
                            expectedLease = null,
                            verifyLeaseInProcess = false,
                        )
                    }
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "scrollNode" -> {
                    val direction = runCatching { ScrollDirection.valueOf(req.optString("direction")) }
                        .getOrDefault(ScrollDirection.DOWN)
                    val amount = runCatching { ScrollAmount.valueOf(req.optString("amount")) }
                        .getOrDefault(ScrollAmount.PAGE)
                    val idx = req.getInt("index")
                    val snap = service.findCachedSnapshot(req.optString("snapshotId"))
                    val res = if (snap == null) {
                        ScrollActionResult.failure(direction, "STALE_OBSERVATION", "屏幕观察已过期，请重新观察", targetIndex = idx)
                    } else {
                        service.scrollNode(snap, idx, direction, amount, expectedLease = null, verifyLeaseInProcess = false)
                    }
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeScrollActionResult(res))
                }
                "scrollCurrent" -> {
                    val direction = runCatching { ScrollDirection.valueOf(req.optString("direction")) }
                        .getOrDefault(ScrollDirection.DOWN)
                    val amount = runCatching { ScrollAmount.valueOf(req.optString("amount")) }
                        .getOrDefault(ScrollAmount.PAGE)
                    val res = service.scrollCurrent(
                        direction = direction,
                        amount = amount,
                        displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY),
                        expectedLease = null,
                        verifyLeaseInProcess = false,
                    )
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeScrollActionResult(res))
                }
                "inputTextFocused" -> {
                    val res = service.inputTextFocused(
                        text = req.optString("text"),
                        displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY),
                    )
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "setTextNode" -> {
                    val snapId = req.optString("snapshotId").takeIf { it.isNotBlank() }
                    val idx = if (req.has("index") && !req.isNull("index")) req.optInt("index") else null
                    val snap = if (idx != null && snapId != null) service.findCachedSnapshot(snapId) else null
                    val res = if (idx != null && snap == null) {
                        NodeActionResult.failure("STALE_OBSERVATION", "屏幕观察已过期，请重新观察")
                    } else {
                        service.setTextNode(
                            snapshot = snap,
                            index = idx,
                            text = req.optString("text"),
                            displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY),
                        )
                    }
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "pasteText" -> {
                    val res = service.pasteText(req.optString("text"), req.optInt("displayId", Display.DEFAULT_DISPLAY))
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "imeEnter" -> {
                    val res = service.imeEnter(req.optInt("displayId", Display.DEFAULT_DISPLAY))
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "gestureTap" -> {
                    val res = service.gestureTap(
                        x = req.getDouble("x").toFloat(),
                        y = req.getDouble("y").toFloat(),
                        durationMs = req.optLong("durationMs", 50L),
                        displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY),
                        expectedLease = null,
                        manualTarget = null,
                        verifyLeaseInProcess = false,
                    )
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "gestureSwipe" -> {
                    val res = service.gestureSwipe(
                        x1 = req.getDouble("x1").toFloat(),
                        y1 = req.getDouble("y1").toFloat(),
                        x2 = req.getDouble("x2").toFloat(),
                        y2 = req.getDouble("y2").toFloat(),
                        durationMs = req.optLong("durationMs", 300L),
                        displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY),
                        expectedLease = null,
                        manualTarget = null,
                        verifyLeaseInProcess = false,
                    )
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "globalActionResult" -> {
                    val res = service.globalActionResult(req.getString("name"))
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "copyToClipboard" -> {
                    val res = service.copyToClipboard(req.optString("text"))
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(res))
                }
                "readClipboard" -> {
                    val res = service.readClipboard()
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeClipboardResult(res))
                }
                "captureDisplayScreenshot" -> {
                    val res = service.captureDisplayScreenshot(req.optInt("displayId", Display.DEFAULT_DISPLAY))
                    val pngPath = writeScreenshotTempPng(res.bitmap)
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeScreenshotMeta(res, pngPath))
                }
                "captureScreenshotExcludingOverlays" -> {
                    val arr = req.optJSONArray("excludedPackages") ?: JSONArray()
                    val excluded = buildSet(arr.length()) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                    val res = service.captureScreenshotExcludingOverlays(excluded)
                    val pngPath = writeScreenshotTempPng(res.bitmap)
                    JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeScreenshotMeta(res, pngPath))
                }
                "showGestureTap" -> {
                    service.showGestureOverlayTap(
                        x = req.getInt("x"),
                        y = req.getInt("y"),
                        longPress = req.optBoolean("longPress", false),
                        durationMs = req.optInt("durationMs", 500),
                    )
                    JSONObject().put("ok", true)
                }
                "showGestureSwipe" -> {
                    service.showGestureOverlaySwipe(
                        x1 = req.getInt("x1"),
                        y1 = req.getInt("y1"),
                        x2 = req.getInt("x2"),
                        y2 = req.getInt("y2"),
                        durationMs = req.optInt("durationMs", 300),
                    )
                    JSONObject().put("ok", true)
                }
                else -> JSONObject().put("ok", false).put("error", "UNKNOWN_OP:$op")
            }
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName)
        }
    }

    private fun writeScreenshotTempPng(bitmap: Bitmap?): String? {
        if (bitmap == null) return null
        val ctx = context?.applicationContext ?: return null
        return try {
            AccessibilityScreenshotTempStore(ctx.cacheDir).write { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        } finally { runCatching { bitmap.recycle() } }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
