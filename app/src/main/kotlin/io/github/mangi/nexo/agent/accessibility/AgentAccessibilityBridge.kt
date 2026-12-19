package io.github.mangi.nexo.agent.accessibility

import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import io.github.mangi.nexo.agent.device.ScrollAmount
import io.github.mangi.nexo.agent.device.ScrollDirection
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayFocusObservation
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** Both local actions and Binder calls must hold the same lease through dispatch. */
internal fun accessibilityDispatchGuard(
    expectedLease: VirtualDisplayLease?,
    verifyLeaseInProcess: Boolean,
    manualTarget: VirtualDisplayGestureTarget? = null,
): AccessibilityDispatchGuard = AccessibilityDispatchGuard { displayId, dispatch ->
    when {
        // The Binder client holds the lease through the synchronous remote call.
        !verifyLeaseInProcess -> { dispatch(); true }
        manualTarget != null -> manualTarget.lease.displayId == displayId && manualTarget.lease == expectedLease &&
            VirtualDisplayController.dispatchIfManualTargetCurrent(manualTarget, dispatch)
        CanvasRoutingPolicy.isVirtualDisplay(displayId) -> expectedLease?.displayId == displayId &&
            VirtualDisplayController.dispatchIfLeaseCurrent(expectedLease, dispatch)
        else -> { dispatch(); true }
    }
}

internal class LocalAccessibilityClient(
    private val service: AgentAccessibilityService,
) : AgentAccessibilityClient {
    private inline fun <T> trace(action: () -> T): T {
        RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.SERVICE_ENTERED)
        return action().also {
            RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.REPLY_RECEIVED)
        }
    }

    override fun currentPackageName(displayId: Int): String? = trace { service.currentPackageName(displayId) }
    override fun displaySize(displayId: Int): Pair<Int, Int>? = trace { service.displaySize(displayId) }
    override fun observeApplicationWindowFocus(displayId: Int): VirtualDisplayFocusObservation =
        trace { service.observeApplicationWindowFocus(displayId) }

    override fun packageWindowVisibility(packageName: String): PackageWindowVisibility =
        trace { service.packageWindowVisibility(packageName) }

    override fun awaitPackageWindowGone(
        packageName: String,
        timeoutMillis: Long,
        minimumWaitMillis: Long,
        stableMillis: Long,
    ): Boolean = trace { service.awaitPackageWindowGone(packageName, timeoutMillis, minimumWaitMillis, stableMillis) }

    override fun captureNodeSnapshot(maxNodes: Int, displayId: Int): NodeSnapshot? =
        trace { service.captureNodeSnapshot(maxNodes, displayId) }

    override fun queryNodes(maxNodes: Int, displayId: Int): List<UiNode> =
        trace { service.queryNodes(maxNodes, displayId) }

    override fun queryMainText(query: TextWaitQuery, previous: Long?, waitMs: Long): TextWaitSample? =
        trace { service.queryMainText(query, previous, waitMs) }

    override fun displayChangeRevision(displayId: Int, previous: Long?, waitMs: Long): Long? =
        trace { service.displayChangeRevision(displayId, previous, waitMs) }

    override fun clickNode(
        snapshot: NodeSnapshot,
        index: Int,
        expectedLease: VirtualDisplayLease?,
    ): NodeActionResult = trace { service.clickNode(snapshot, index, expectedLease) }

    override fun longClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        durationMs: Long,
        expectedLease: VirtualDisplayLease?,
    ): NodeActionResult = trace { service.longClickNode(snapshot, index, durationMs, expectedLease) }

    override fun scrollNode(
        snapshot: NodeSnapshot,
        index: Int,
        direction: ScrollDirection,
        amount: ScrollAmount,
        expectedLease: VirtualDisplayLease?,
    ): ScrollActionResult = trace { service.scrollNode(snapshot, index, direction, amount, expectedLease) }

    override fun scrollCurrent(
        direction: ScrollDirection,
        amount: ScrollAmount,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
    ): ScrollActionResult = trace { service.scrollCurrent(direction, amount, displayId, expectedLease) }

    override fun inputTextFocused(text: String, displayId: Int): NodeActionResult =
        trace { service.inputTextFocused(text, displayId) }

    override fun setTextNode(
        snapshot: NodeSnapshot?,
        index: Int?,
        text: String,
        displayId: Int,
    ): NodeActionResult = trace { service.setTextNode(snapshot, index, text, displayId) }

    override fun pasteText(text: String, displayId: Int): NodeActionResult =
        trace { service.pasteText(text, displayId) }

    override fun imeEnter(displayId: Int): NodeActionResult =
        trace { service.imeEnter(displayId) }

    override fun gestureTap(
        x: Float,
        y: Float,
        durationMs: Long,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
        manualTarget: VirtualDisplayGestureTarget?,
    ): NodeActionResult =
        trace { service.gestureTap(x, y, durationMs, displayId, expectedLease, manualTarget) }

    override fun gestureSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
        manualTarget: VirtualDisplayGestureTarget?,
    ): NodeActionResult =
        trace { service.gestureSwipe(x1, y1, x2, y2, durationMs, displayId, expectedLease, manualTarget) }

    override fun globalActionResult(name: String): NodeActionResult =
        trace { service.globalActionResult(name) }

    override fun copyToClipboard(text: String): NodeActionResult =
        trace { service.copyToClipboard(text) }

    override fun readClipboard(): ClipboardReadResult = trace { service.readClipboard() }

    override fun captureDisplayScreenshot(displayId: Int): ScreenshotCaptureResult =
        trace { service.captureDisplayScreenshot(displayId) }

    override fun captureScreenshotExcludingOverlays(
        excludedPackages: Set<String>,
        onWindowsSubmitted: (() -> Unit)?,
    ): ScreenshotCaptureResult =
        trace { service.captureScreenshotExcludingOverlays(excludedPackages, onWindowsSubmitted) }

    override fun showGestureTap(x: Int, y: Int, longPress: Boolean, durationMs: Int) {
        service.showGestureOverlayTap(x, y, longPress, durationMs)
    }

    override fun showGestureSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        service.showGestureOverlaySwipe(x1, y1, x2, y2, durationMs)
    }
}

internal fun AgentAccessibilityBridgeCodec.encodeHistory(h: AccessibilityConnectionHistory): JSONObject = JSONObject()
    .put("connected", h.connected)
    .put("disconnectCount", h.disconnectCount)
    .apply {
        h.lastConnectedAtMs?.let { put("lastConnectedAtMs", it) }
        h.lastDisconnectedAtMs?.let { put("lastDisconnectedAtMs", it) }
        h.connectionBootCount?.let { put("connectionBootCount", it) }
        h.lastDisconnectReason?.let { put("lastDisconnectReason", it.name) }
    }

private fun AgentAccessibilityBridgeCodec.decodeHistory(o: JSONObject): AccessibilityConnectionHistory = AccessibilityConnectionHistory(
    connected = o.optBoolean("connected", false),
    lastConnectedAtMs = if (o.has("lastConnectedAtMs") && !o.isNull("lastConnectedAtMs")) o.optLong("lastConnectedAtMs") else null,
    lastDisconnectedAtMs = if (o.has("lastDisconnectedAtMs") && !o.isNull("lastDisconnectedAtMs")) o.optLong("lastDisconnectedAtMs") else null,
    connectionBootCount = if (o.has("connectionBootCount") && !o.isNull("connectionBootCount")) o.optInt("connectionBootCount") else null,
    disconnectCount = o.optInt("disconnectCount", 0),
    lastDisconnectReason = o.optString("lastDisconnectReason").takeIf { it.isNotBlank() }
        ?.let { runCatching { AccessibilityDisconnectReason.valueOf(it) }.getOrNull() },
)

/**
 * Coordinates cross-process access to [AgentAccessibilityService] (which lives in `:accessibility`).
 * Calls remain zero-overhead in-process whenever [AgentAccessibilityService.current] is non-null.
 */
internal object AgentAccessibilityBridge {

    const val METHOD_GET_BINDER = "get_binder"
    const val KEY_BINDER = "binder"
    const val DESCRIPTOR = "io.github.mangi.nexo.agent.accessibility.Bridge"
    const val TRANSACT_CALL = IBinder.FIRST_CALL_TRANSACTION

    @Volatile
    private var hostContext: Context? = null

    @Volatile
    private var cachedBinder: IBinder? = null

    private val lock = Any()

    fun authority(context: Context): String = "${context.packageName}.accessibility.bridge"

    fun bridgeUri(context: Context): Uri = Uri.parse("content://${authority(context)}")

    // Fixed notification URI shared across processes for ContentObserver registration.
    val STATE_URI: Uri = Uri.parse("content://io.github.zhh_lgtm.nexo.accessibility.bridge/state/changed")

    fun stateUri(context: Context): Uri = Uri.parse("content://${authority(context)}/state/changed")

    fun initHostContext(context: Context) {
        hostContext = context.applicationContext
    }

    fun hostContextOrNull(): Context? = hostContext

    fun isAvailable(context: Context? = hostContext): Boolean {
        if (AgentAccessibilityService.isAvailable()) return true
        val ctx = context?.applicationContext ?: hostContext ?: return false
        if (AgentAccessibilityHealth.configured(ctx) == false) return false
        val reply = transactRaw(ctx, JSONObject().put("op", "ping"))?.reply ?: return false
        return reply.optBoolean("available", false)
    }

    fun client(context: Context? = hostContext): AgentAccessibilityClient? {
        AgentAccessibilityService.current()?.let { return LocalAccessibilityClient(it) }
        val ctx = context?.applicationContext ?: hostContext ?: return null
        if (!isAvailable(ctx)) return null
        return RemoteAccessibilityClient(ctx)
    }

    fun healthHistory(context: Context? = hostContext): AccessibilityConnectionHistory? {
        if (AgentAccessibilityService.current() != null) return AgentAccessibilityHealth.history.value
        val ctx = context?.applicationContext ?: hostContext ?: return null
        if (AgentAccessibilityHealth.configured(ctx) == false) return null
        val reply = transactRaw(ctx, JSONObject().put("op", "health_history"))?.reply ?: return null
        val obj = reply.optJSONObject("history") ?: return null
        return AgentAccessibilityBridgeCodec.decodeHistory(obj)
    }

    internal fun clearCachedBinder() {
        synchronized(lock) { cachedBinder = null }
    }

    // Only a null attempt proves no transaction was issued. Never infer that from a remote error.
    internal class Attempt(val reply: JSONObject?) {
        fun actionResult(): JSONObject? = reply?.takeIf { it.opt("ok") == true && !it.has("error") }?.optJSONObject("result")
    }

    internal fun transact(context: Context, payload: JSONObject, action: Boolean = false): Attempt? =
        transactRaw(context, payload, observeDeviceExecution = true, action = action)

    private fun checkActionActive() {
        RunExecutionScope.current()?.throwIfStopped()
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun transactRaw(
        context: Context,
        payload: JSONObject,
        observeDeviceExecution: Boolean = false,
        action: Boolean = false,
    ): Attempt? {
        if (action) checkActionActive()
        val binder = resolveBinder(context)
        if (action) checkActionActive()
        binder ?: return null
        val input = Parcel.obtain()
        val output = Parcel.obtain()
        try {
            input.writeInterfaceToken(DESCRIPTOR)
            input.writeString(payload.toString())
            if (observeDeviceExecution) {
                RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.REQUEST_STARTED)
            }
            // A run may have stopped during binder lookup, marshalling or tracing.
            if (action) checkActionActive()
            return Attempt(send(binder, input, output, observeDeviceExecution))
        } finally {
            input.recycle()
            output.recycle()
        }
    }

    private fun send(binder: IBinder, input: Parcel, output: Parcel, observeDeviceExecution: Boolean): JSONObject? {
        return try {
            if (!binder.transact(TRANSACT_CALL, input, output, 0)) {
                clearCachedBinder()
                return null
            }
            output.readException()
            val raw = output.readString() ?: return null
            val parser = JSONTokener(raw)
            val result = parser.nextValue() as? JSONObject ?: return null
            if (parser.nextClean() != '\u0000') return null
            if (observeDeviceExecution) {
                RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.REPLY_RECEIVED)
            }
            result
        } catch (failure: Exception) {
            if (failure is RunStopSignal || failure is CancellationException || failure is InterruptedException) throw failure
            clearCachedBinder()
            null
        }
    }

    private fun resolveBinder(context: Context): IBinder? {
        synchronized(lock) {
            cachedBinder?.takeIf { it.isBinderAlive }?.let { return it }
        }
        val bundle = runCatching {
            context.contentResolver.call(bridgeUri(context), METHOD_GET_BINDER, null, null)
        }.getOrElse { failure ->
            if (failure is RunStopSignal || failure is CancellationException || failure is InterruptedException || failure is Error) throw failure
            return null
        } ?: return null
        val binder = bundle.getBinder(KEY_BINDER) ?: return null
        synchronized(lock) {
            cachedBinder = binder
            runCatching {
                binder.linkToDeath({ synchronized(lock) { if (cachedBinder === binder) cachedBinder = null } }, 0)
            }
        }
        return binder
    }
}

internal class RemoteAccessibilityClient(
    private val context: Context,
) : AgentAccessibilityClient {
    private fun call(op: String, build: JSONObject.() -> Unit = {}): JSONObject =
        AgentAccessibilityBridge.transact(context, JSONObject().put("op", op).apply(build))?.reply
            ?: JSONObject().put("ok", false).put("error", "ACCESSIBILITY_BRIDGE_UNAVAILABLE")

    private fun nodeAction(
        op: String,
        notSentCode: String = "ACCESSIBILITY_DISCONNECTED",
        build: JSONObject.() -> Unit,
    ): NodeActionResult {
        val attempt = AgentAccessibilityBridge.transact(context, JSONObject().put("op", op).apply(build), action = true)
            ?: return NodeActionResult.failure(notSentCode, "无障碍连接已断开")
        return attempt.actionResult()?.let(AgentAccessibilityBridgeCodec::decodeNodeActionResult)
            ?: NodeActionResult.outcomeUnknown()
    }

    private fun scrollAction(
        op: String,
        direction: ScrollDirection,
        index: Int? = null,
        build: JSONObject.() -> Unit,
    ): ScrollActionResult {
        val attempt = AgentAccessibilityBridge.transact(context, JSONObject().put("op", op).apply(build), action = true)
            ?: return ScrollActionResult.failure(direction, "ACCESSIBILITY_DISCONNECTED", "无障碍连接已断开", targetIndex = index)
        val result = attempt.actionResult()?.let(AgentAccessibilityBridgeCodec::decodeScrollActionResult)
        if (result != null && result.direction == direction && result.targetIndex == index) return result
        val unknown = NodeActionResult.outcomeUnknown()
        return ScrollActionResult.failure(direction, unknown.code, unknown.message, targetIndex = index)
    }

    private inline fun <T> withLeaseGuard(
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
        manualTarget: VirtualDisplayGestureTarget? = null,
        staleResult: () -> T,
        noinline rpc: () -> T,
    ): T {
        var out: T? = null
        val guard = accessibilityDispatchGuard(expectedLease, verifyLeaseInProcess = true, manualTarget = manualTarget)
        val current = guard.dispatch(displayId) { out = rpc() }
        return if (current) out ?: staleResult() else staleResult()
    }

    override fun currentPackageName(displayId: Int): String? {
        val res = call("currentPackageName") { put("displayId", displayId) }
        return res.optString("value").takeIf { it.isNotBlank() && !res.isNull("value") }
    }

    override fun displaySize(displayId: Int): Pair<Int, Int>? {
        val res = call("displaySize") { put("displayId", displayId) }
        if (!res.optBoolean("present", false)) return null
        return res.getInt("width") to res.getInt("height")
    }

    override fun observeApplicationWindowFocus(displayId: Int): VirtualDisplayFocusObservation {
        val res = call("observeApplicationWindowFocus") { put("displayId", displayId) }
        return runCatching { VirtualDisplayFocusObservation.valueOf(res.optString("value")) }
            .getOrDefault(VirtualDisplayFocusObservation.UNAVAILABLE)
    }

    override fun packageWindowVisibility(packageName: String): PackageWindowVisibility {
        val res = call("packageWindowVisibility") { put("packageName", packageName) }
        return runCatching { PackageWindowVisibility.valueOf(res.optString("value")) }
            .getOrDefault(PackageWindowVisibility.UNKNOWN)
    }

    override fun awaitPackageWindowGone(
        packageName: String,
        timeoutMillis: Long,
        minimumWaitMillis: Long,
        stableMillis: Long,
    ): Boolean {
        val res = call("awaitPackageWindowGone") {
            put("packageName", packageName)
            put("timeoutMillis", timeoutMillis)
            put("minimumWaitMillis", minimumWaitMillis)
            put("stableMillis", stableMillis)
        }
        return res.optBoolean("value", false)
    }

    override fun captureNodeSnapshot(maxNodes: Int, displayId: Int): NodeSnapshot? {
        val res = call("captureNodeSnapshot") {
            put("maxNodes", maxNodes)
            put("displayId", displayId)
        }
        val snap = res.optJSONObject("snapshot") ?: return null
        return AgentAccessibilityBridgeCodec.decodeSnapshot(snap)
    }

    override fun queryNodes(maxNodes: Int, displayId: Int): List<UiNode> {
        val res = call("captureNodeSnapshot") {
            put("maxNodes", maxNodes)
            put("displayId", displayId)
            put("cacheSnapshot", false)
        }
        val snap = res.optJSONObject("snapshot") ?: return emptyList()
        return AgentAccessibilityBridgeCodec.decodeSnapshot(snap).nodes
    }

    override fun queryMainText(query: TextWaitQuery, previous: Long?, waitMs: Long): TextWaitSample? {
        val res = call("queryMainText") {
            put("text", query.text)
            put("includeDesc", query.includeDesc)
            put("matchMode", query.matchMode)
            previous?.let { put("previous", it) }
            put("waitMs", waitMs)
        }
        if (!res.has("revision")) return null
        return TextWaitSample(res.getLong("revision"), res.getBoolean("allowShellFallback"),
            res.optJSONObject("match")?.let(AgentAccessibilityBridgeCodec::decodeUiNode))
    }

    override fun displayChangeRevision(displayId: Int, previous: Long?, waitMs: Long): Long? {
        val res = call("displayChangeRevision") {
            put("displayId", displayId)
            previous?.let { put("previous", it) }
            put("waitMs", waitMs)
        }
        return if (res.has("revision")) res.getLong("revision") else null
    }

    override fun clickNode(
        snapshot: NodeSnapshot,
        index: Int,
        expectedLease: VirtualDisplayLease?,
    ): NodeActionResult = withLeaseGuard(
        displayId = snapshot.displayId,
        expectedLease = expectedLease,
        staleResult = ::leaseExpiredNodeResult,
        rpc = {
            nodeAction("clickNode") {
                put("snapshotId", snapshot.id)
                put("index", index)
            }
        },
    )

    override fun longClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        durationMs: Long,
        expectedLease: VirtualDisplayLease?,
    ): NodeActionResult = withLeaseGuard(
        displayId = snapshot.displayId,
        expectedLease = expectedLease,
        staleResult = ::leaseExpiredNodeResult,
        rpc = {
            nodeAction("longClickNode") {
                put("snapshotId", snapshot.id)
                put("index", index)
                put("durationMs", durationMs)
            }
        },
    )

    override fun scrollNode(
        snapshot: NodeSnapshot,
        index: Int,
        direction: ScrollDirection,
        amount: ScrollAmount,
        expectedLease: VirtualDisplayLease?,
    ): ScrollActionResult = withLeaseGuard(
        displayId = snapshot.displayId,
        expectedLease = expectedLease,
        staleResult = { leaseExpiredScrollResult(direction, index) },
        rpc = {
            scrollAction("scrollNode", direction, index) {
                put("snapshotId", snapshot.id)
                put("index", index)
                put("direction", direction.name)
                put("amount", amount.name)
            }
        },
    )

    override fun scrollCurrent(
        direction: ScrollDirection,
        amount: ScrollAmount,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
    ): ScrollActionResult = withLeaseGuard(
        displayId = displayId,
        expectedLease = expectedLease,
        staleResult = { leaseExpiredScrollResult(direction, null) },
        rpc = {
            scrollAction("scrollCurrent", direction) {
                put("direction", direction.name)
                put("amount", amount.name)
                put("displayId", displayId)
            }
        },
    )

    override fun inputTextFocused(text: String, displayId: Int): NodeActionResult {
        return nodeAction("inputTextFocused") {
            put("text", text)
            put("displayId", displayId)
        }
    }

    override fun setTextNode(
        snapshot: NodeSnapshot?,
        index: Int?,
        text: String,
        displayId: Int,
    ): NodeActionResult {
        return nodeAction("setTextNode") {
            if (snapshot != null) put("snapshotId", snapshot.id)
            if (index != null) put("index", index)
            put("text", text)
            put("displayId", snapshot?.displayId ?: displayId)
        }
    }

    override fun pasteText(text: String, displayId: Int): NodeActionResult {
        return nodeAction("pasteText") {
            put("text", text)
            put("displayId", displayId)
        }
    }

    override fun imeEnter(displayId: Int): NodeActionResult {
        return nodeAction("imeEnter") { put("displayId", displayId) }
    }

    override fun gestureTap(
        x: Float,
        y: Float,
        durationMs: Long,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
        manualTarget: VirtualDisplayGestureTarget?,
    ): NodeActionResult = withLeaseGuard(
        displayId = displayId,
        expectedLease = expectedLease,
        manualTarget = manualTarget,
        staleResult = ::leaseExpiredNodeResult,
        rpc = {
            nodeAction("gestureTap", "GESTURE_NOT_DISPATCHED") {
                put("x", x.toDouble())
                put("y", y.toDouble())
                put("durationMs", durationMs)
                put("displayId", displayId)
            }
        },
    )

    override fun gestureSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
        manualTarget: VirtualDisplayGestureTarget?,
    ): NodeActionResult = withLeaseGuard(
        displayId = displayId,
        expectedLease = expectedLease,
        manualTarget = manualTarget,
        staleResult = ::leaseExpiredNodeResult,
        rpc = {
            nodeAction("gestureSwipe", "GESTURE_NOT_DISPATCHED") {
                put("x1", x1.toDouble())
                put("y1", y1.toDouble())
                put("x2", x2.toDouble())
                put("y2", y2.toDouble())
                put("durationMs", durationMs)
                put("displayId", displayId)
            }
        },
    )

    override fun globalActionResult(name: String): NodeActionResult {
        return nodeAction("globalActionResult") { put("name", name) }
    }

    override fun copyToClipboard(text: String): NodeActionResult {
        return nodeAction("copyToClipboard") { put("text", text) }
    }

    override fun readClipboard(): ClipboardReadResult {
        val res = call("readClipboard")
        return res.optJSONObject("result")?.let(AgentAccessibilityBridgeCodec::decodeClipboardResult)
            ?: ClipboardReadResult.failure()
    }

    override fun captureDisplayScreenshot(displayId: Int): ScreenshotCaptureResult {
        val res = call("captureDisplayScreenshot") { put("displayId", displayId) }
        return decodeScreenshotWithTempFile(res.optJSONObject("result"))
    }

    override fun captureScreenshotExcludingOverlays(
        excludedPackages: Set<String>,
        onWindowsSubmitted: (() -> Unit)?,
    ): ScreenshotCaptureResult {
        val res = call("captureScreenshotExcludingOverlays") {
            put("excludedPackages", JSONArray(excludedPackages.toList()))
        }
        onWindowsSubmitted?.invoke()
        return decodeScreenshotWithTempFile(res.optJSONObject("result"))
    }

    override fun showGestureTap(x: Int, y: Int, longPress: Boolean, durationMs: Int) {
        call("showGestureTap") {
            put("x", x)
            put("y", y)
            put("longPress", longPress)
            put("durationMs", durationMs)
        }
    }

    override fun showGestureSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) {
        call("showGestureSwipe") {
            put("x1", x1)
            put("y1", y1)
            put("x2", x2)
            put("y2", y2)
            put("durationMs", durationMs)
        }
    }

    private fun decodeScreenshotWithTempFile(meta: JSONObject?): ScreenshotCaptureResult {
        if (meta == null) return ScreenshotCaptureResult.unavailable()
        val path = meta.optString("pngPath").trim()
        val bitmap = path.takeIf(String::isNotEmpty)?.let {
            val appContext = io.github.mangi.nexo.data.datastore.SettingsDataStore.applicationContext()
            AccessibilityScreenshotTempStore(appContext.cacheDir)
                .consume(it) { file -> BitmapFactory.decodeFile(file.absolutePath) }
        }
        return AgentAccessibilityBridgeCodec.decodeScreenshotResult(meta, bitmap)
    }

    private fun leaseExpiredNodeResult() = NodeActionResult.failure(
        "DISPLAY_LEASE_EXPIRED",
        "虚拟屏操作所属会话已变化；本次操作未发送，请重新观察后再操作。",
    )

    private fun leaseExpiredScrollResult(direction: ScrollDirection, targetIndex: Int?) =
        ScrollActionResult.failure(
            direction = direction,
            code = "DISPLAY_LEASE_EXPIRED",
            message = "虚拟屏操作所属会话已变化；本次操作未发送，请重新观察后再操作。",
            targetIndex = targetIndex,
        )
}
