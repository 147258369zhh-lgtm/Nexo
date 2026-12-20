package io.github.mangi.nexo.agent.device

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.Display
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityClient
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDeviceBridge
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.DeviceOperationKind
import io.github.zhh_lgtm.nexo.kernel.api.DeviceRouteChannel
import org.json.JSONArray
import org.json.JSONObject

internal data class ScreenCapture(
    val image: AgentToolProtocol.ModelImage?,
    val source: String,
    val complete: Boolean,
    val partial: Boolean,
    val expectedWindows: Int,
    val capturedWindows: Int,
    val missingWindowIds: List<Int> = emptyList(),
    val failureCodes: Map<Int, Int> = emptyMap(),
    val timedOut: Boolean = false,
    val criticalWindowMissing: Boolean = false,
    val requested: Boolean = true,
    val code: String? = null,
) {
    fun toJson(): JSONObject {
        val failures = JSONArray()
        failureCodes.forEach { (windowId, errorCode) ->
            failures.put(
                JSONObject()
                    .put("window_id", windowId)
                    .put("error_code", errorCode),
            )
        }
        return JSONObject()
            .put("requested", requested)
            .put("source", source)
            .put(
                "quality",
                ScreenshotOutcomePolicy.classify(
                    requested = requested,
                    hasImage = image != null,
                    complete = complete,
                ).wireName,
            )
            .put("complete", complete)
            .put("partial", partial)
            .put("expected_windows", expectedWindows)
            .put("captured_windows", capturedWindows)
            .put("missing_window_ids", JSONArray(missingWindowIds))
            .put("failures", failures)
            .put("timed_out", timedOut)
            .put("critical_window_missing", criticalWindowMissing)
            .also { result -> code?.let { result.put("code", it) } }
    }

    companion object {
        fun notRequested(): ScreenCapture = ScreenCapture(
            image = null,
            source = "none",
            complete = false,
            partial = false,
            expectedWindows = 0,
            capturedWindows = 0,
            requested = false,
        )

        fun failed(source: String, code: String? = null): ScreenCapture = ScreenCapture(
            image = null,
            source = source,
            complete = false,
            partial = false,
            expectedWindows = 0,
            capturedWindows = 0,
            code = code,
        )
    }
}

/**
 * Coordinates screenshot capture across VirtualDisplay leases, Accessibility API 34+
 * overlay-excluding capture, `NexoPrivilegedServer` in-memory capture, and Root/Wireless ADB fallbacks.
 */
internal class DeviceScreenCaptureCoordinator(
    private val logger: AgentLogger,
    private val context: Context?,
    private val rootAvailable: () -> Boolean,
    private val shellTransport: DeviceRootShellTransport,
    private val privilegedBridge: PrivilegedDeviceBridge,
) {

    fun captureScreenshot(
        displayId: Int = Display.DEFAULT_DISPLAY,
        guiLease: VirtualDisplayLease?,
        displayOwnedByGuiRun: (Int) -> Boolean,
        accessibility: AgentAccessibilityClient?,
        excludedPackages: Set<String>,
    ): ScreenCapture {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            return captureVirtualDisplay(displayId, guiLease, displayOwnedByGuiRun, accessibility)
        }
        val windowScreenshotSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val plan = privilegedBridge.route(
            operation = DeviceOperationKind.CAPTURE_SCREENSHOT,
            displayId = displayId,
            accessibilityConnected = accessibility != null,
            excludedOverlaysPresent = excludedPackages.isNotEmpty(),
        )
        val allowPrivilegedFallback = ScreenshotOutcomePolicy.mayFallbackToRoot(
            excludedPackagesPresent = excludedPackages.isNotEmpty(),
            criticalWindowMissing = false,
        )
        var lastFailed: ScreenCapture? = null
        for (channel in plan.orderedChannels) {
            when (channel) {
                DeviceRouteChannel.ACCESSIBILITY -> {
                    if (accessibility != null && windowScreenshotSupported) {
                        val a11yCapture = captureViaAccessibility(accessibility, excludedPackages)
                        if (a11yCapture != null) return a11yCapture
                    }
                }
                DeviceRouteChannel.PRIVILEGED_SERVER_ROOT,
                DeviceRouteChannel.PRIVILEGED_SERVER_ADB,
                -> {
                    if (allowPrivilegedFallback) {
                        val priv = captureViaPrivilegedServer(displayId)
                        if (priv != null) return priv
                    }
                }
                DeviceRouteChannel.ROOT_SHELL_FALLBACK -> {
                    if (allowPrivilegedFallback && rootAvailable()) {
                        val rootShot = captureViaRootShell()
                        if (rootShot.image != null) return rootShot
                        lastFailed = rootShot
                    }
                }
                DeviceRouteChannel.WIRELESS_ADB_SHELL_FALLBACK -> {
                    if (allowPrivilegedFallback && context?.let(WirelessAdbRuntime::canAttemptConnection) == true) {
                        val adbShot = captureViaWirelessAdb()
                        if (adbShot.image != null) return adbShot
                        lastFailed = adbShot
                    }
                }
            }
        }
        if (lastFailed != null) return lastFailed
        val code = if (!windowScreenshotSupported) "WINDOW_SCREENSHOT_UNSUPPORTED" else "SCREENSHOT_UNAVAILABLE"
        logger.debug {
            "Agent device action=capture_screenshot outcome=unavailable code=$code excludedPackages=${excludedPackages.size}"
        }
        return ScreenCapture.failed(source = "accessibility", code = code)
    }

    private fun captureVirtualDisplay(
        displayId: Int,
        guiLease: VirtualDisplayLease?,
        displayOwnedByGuiRun: (Int) -> Boolean,
        accessibility: AgentAccessibilityClient?,
    ): ScreenCapture {
        if (!displayOwnedByGuiRun(displayId)) {
            return ScreenCapture.failed(source = "virtual_display", code = "DISPLAY_OWNED_BY_ANOTHER_RUN")
        }
        val lease = guiLease ?: return ScreenCapture.failed(source = "virtual_display", code = "DISPLAY_LEASE_EXPIRED")
        val virtualSnapshot = VirtualDisplayController.snapshotFor(lease)
            ?: return ScreenCapture.failed(source = "virtual_display", code = "DISPLAY_LEASE_EXPIRED")
        if (virtualSnapshot.materializingToMain || virtualSnapshot.failureReason == "HANDOFF_UNCONFIRMED" ||
            virtualSnapshot.surfacePaused
        ) {
            return ScreenCapture.failed(source = "virtual_display", code = "DISPLAY_NOT_READY")
        }
        val vdBitmap = VirtualDisplayController.captureScreenshotBitmap(
            expectedDisplayId = lease.displayId,
            expectedSessionId = lease.sessionId,
            lease = lease,
        )
        if (vdBitmap != null) {
            val image = try {
                runCatching { AgentImageCodec.fromScreenBitmap(vdBitmap, source = "screen") }.getOrNull()
            } finally {
                vdBitmap.recycle()
            }
            if (image != null && image.bytes > 0) {
                return ScreenCapture(image, "virtual_display", complete = true, partial = false, 1, 1)
            }
        }
        if (!VirtualDisplayController.validate(lease)) {
            return ScreenCapture.failed(source = "virtual_display", code = "DISPLAY_LEASE_EXPIRED")
        }
        val a11yResult = accessibility?.captureDisplayScreenshot(displayId)
        val a11yBitmap = a11yResult?.bitmap
        if (a11yBitmap != null) {
            if (!VirtualDisplayController.validate(lease)) {
                a11yBitmap.recycle()
                return ScreenCapture.failed(source = "virtual_display", code = "DISPLAY_LEASE_EXPIRED")
            }
            val image = try {
                runCatching { AgentImageCodec.fromScreenBitmap(a11yBitmap, source = "screen") }.getOrNull()
            } finally {
                a11yBitmap.recycle()
            }
            if (image != null && image.bytes > 0) {
                return ScreenCapture(image, "accessibility", a11yResult.complete, a11yResult.partial, 1, 1)
            }
        }
        val code = if (virtualSnapshot.failureReason == "NO_FIRST_FRAME") "NO_FIRST_FRAME" else "SCREENSHOT_UNAVAILABLE"
        return ScreenCapture.failed(source = "virtual_display", code = code)
    }

    private fun captureViaAccessibility(
        service: AgentAccessibilityClient,
        excludedPackages: Set<String>,
    ): ScreenCapture? {
        val started = SystemClock.elapsedRealtime()
        val result = runCatching { service.captureScreenshotExcludingOverlays(excludedPackages) }.getOrNull()
        val bitmap = result?.bitmap
        if (bitmap != null) {
            val capturedAt = SystemClock.elapsedRealtime()
            val image = try {
                runCatching { AgentImageCodec.fromScreenBitmap(bitmap, source = "screen") }.onFailure { t ->
                    logger.warn("Agent device action=encode_screenshot outcome=failed source=accessibility type=${t.javaClass.simpleName}")
                }.getOrNull()
            } finally {
                bitmap.recycle()
            }
            if (image != null && image.bytes > 0) {
                logger.debug {
                    "Agent device action=capture_screenshot outcome=completed source=accessibility " +
                        "capture_ms=${capturedAt - started} encode_ms=${SystemClock.elapsedRealtime() - capturedAt} " +
                        "image=${image.width}x${image.height} bytes=${image.bytes}"
                }
                return ScreenCapture(
                    image = image,
                    source = "accessibility",
                    complete = result.complete,
                    partial = result.partial,
                    expectedWindows = result.expectedWindows,
                    capturedWindows = result.capturedWindows,
                    missingWindowIds = result.missingWindowIds,
                    failureCodes = result.failureCodes,
                    timedOut = result.timedOut,
                    criticalWindowMissing = result.criticalWindowMissing,
                )
            }
        }
        if (result?.criticalWindowMissing == true) {
            logger.warn("Agent device action=capture_screenshot outcome=failed reason=critical_window_missing failures=${result.failureCodes.size}")
            return ScreenCapture(
                image = null,
                source = "accessibility",
                complete = false,
                partial = false,
                expectedWindows = result.expectedWindows,
                capturedWindows = result.capturedWindows,
                missingWindowIds = result.missingWindowIds,
                failureCodes = result.failureCodes,
                timedOut = result.timedOut,
                criticalWindowMissing = true,
            )
        }
        return null
    }

    private fun captureViaPrivilegedServer(displayId: Int): ScreenCapture? {
        val (png, sourceTag) = privilegedBridge.tryCaptureScreenshotPng(displayId) ?: return null
        val image = runCatching { AgentImageCodec.fromScreenBytes(png, source = "screen") }.getOrNull()
            ?: return null
        return ScreenCapture(
            image = image,
            source = sourceTag,
            complete = true,
            partial = false,
            expectedWindows = 1,
            capturedWindows = 1,
        )
    }

    private fun captureViaRootShell(): ScreenCapture {
        logger.debug { "Agent device action=capture_screenshot outcome=fallback source=root" }
        val result = shellTransport.runSuBytes("screencap -p", timeoutSeconds = 8)
        if (result.exitCode != 0 || result.output.isEmpty()) {
            logger.warn("Agent device action=capture_screenshot outcome=failed source=root exitCode=${result.exitCode}")
            return ScreenCapture.failed(source = "root")
        }
        return encodeBytes(result.output, source = "root")
    }

    private fun captureViaWirelessAdb(): ScreenCapture {
        logger.debug { "Agent device action=capture_screenshot outcome=fallback source=wireless_adb" }
        val result = WirelessAdbRuntime.captureScreenshot(requireNotNull(context))
        if (!result.ok || result.stdout.isEmpty()) {
            return ScreenCapture.failed(source = "wireless_adb", code = result.readFailureCode())
        }
        return encodeBytes(result.stdout, source = "wireless_adb")
    }

    private fun encodeBytes(screenBytes: ByteArray, source: String): ScreenCapture {
        val started = SystemClock.elapsedRealtime()
        val image = runCatching { AgentImageCodec.fromScreenBytes(screenBytes, source = "screen") }.onFailure { t ->
            logger.warn("Agent device action=encode_screenshot outcome=failed source=$source type=${t.javaClass.simpleName}")
        }.getOrNull() ?: return ScreenCapture.failed(source = source, code = "SCREENSHOT_DECODE_FAILED")
        logger.debug {
            "Agent device action=capture_screenshot outcome=completed source=$source " +
                "encode_ms=${SystemClock.elapsedRealtime() - started} image=${image.width}x${image.height} bytes=${image.bytes}"
        }
        return ScreenCapture(image, source, complete = true, partial = false, 1, 1)
    }
}

internal object ScreenCapturePolicy {
    fun shouldCapture(
        requested: Boolean,
        treeRequested: Boolean,
        virtual: Boolean,
        nodes: List<RootShellDeviceController.UiNode>,
    ): Boolean = requested || (virtual && nodes.size < 3) || (treeRequested && nodes.none {
        it.text.isNotBlank() || it.desc.isNotBlank() || it.hint.isNotBlank() ||
            it.enabled && (it.clickable || it.editable || it.scrollable || it.longClickable)
    })
}
