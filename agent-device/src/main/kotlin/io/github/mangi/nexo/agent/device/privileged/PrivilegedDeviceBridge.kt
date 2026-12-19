package io.github.mangi.nexo.agent.device.privileged

import android.content.Context
import android.os.Build
import android.view.Display
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.zhh_lgtm.nexo.kernel.api.ChannelRoutePlan
import io.github.zhh_lgtm.nexo.kernel.api.DeviceChannelArbiter
import io.github.zhh_lgtm.nexo.kernel.api.DeviceChannelSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.DeviceOperationKind
import io.github.zhh_lgtm.nexo.kernel.api.DeviceRouteChannel
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedOpResult
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcOp
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcResponse
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerHealth
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import org.json.JSONObject

/**
 * Coordinates [DeviceChannelArbiter] routing with [NexoPrivilegedServerClient] for
 * [io.github.mangi.nexo.agent.device.RootShellDeviceController] while preserving
 * strict Accessibility complementarity and rootless safety contracts.
 */
class PrivilegedDeviceBridge(
    private val context: Context?,
    private val rootAvailable: () -> Boolean,
    private val injectedClient: NexoPrivilegedServerClient? = null,
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
) {
    private fun activeClient(): NexoPrivilegedServerClient? {
        if (injectedClient != null) return injectedClient
        if (!rootAvailable() && !wirelessAdbCanAttempt()) return null
        return NexoPrivilegedServerClient.default()
    }

    private fun wirelessAdbCanAttempt(): Boolean =
        context?.let(WirelessAdbRuntime::canAttemptConnection) == true

    fun currentHealth(): PrivilegedServerHealth =
        activeClient()?.currentHealth() ?: PrivilegedServerHealth()

    fun snapshot(
        displayId: Int = Display.DEFAULT_DISPLAY,
        accessibilityConnected: Boolean,
        excludedOverlaysPresent: Boolean = false,
        allowRootGestureFallback: Boolean = false,
    ): DeviceChannelSnapshot {
        val client = activeClient()
        val health = client?.currentHealth() ?: PrivilegedServerHealth()
        val root = rootAvailable()
        val adb = displayId == Display.DEFAULT_DISPLAY && (
            wirelessAdbCanAttempt() ||
                (injectedClient != null && injectedClient.isTierAvailableForRouting(PrivilegedTier.TIER_2_WIRELESS_ADB, context))
            )
        val rootRevoked = client?.isTierRevoked(PrivilegedTier.TIER_1_ROOT) == true
        val adbRevoked = client?.isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB) == true
        val effectiveTier = when {
            health.isConnected && !health.isTierRevoked(health.tier) -> health.tier
            root && !rootRevoked -> PrivilegedTier.TIER_1_ROOT
            adb && !adbRevoked -> PrivilegedTier.TIER_2_WIRELESS_ADB
            else -> PrivilegedTier.TIER_3_ACCESSIBILITY
        }
        val effectiveState = when {
            client == null -> PrivilegedServerState.STOPPED
            !root && !adb && injectedClient == null -> PrivilegedServerState.STOPPED
            health.isConnected && !health.isTierRevoked(health.tier) -> PrivilegedServerState.CONNECTED
            effectiveTier == PrivilegedTier.TIER_3_ACCESSIBILITY -> {
                if ((root && rootRevoked) || (adb && adbRevoked) || health.state == PrivilegedServerState.REVOKED) {
                    PrivilegedServerState.REVOKED
                } else {
                    PrivilegedServerState.STOPPED
                }
            }
            health.state == PrivilegedServerState.DEGRADED_SHELL_FALLBACK &&
                health.tier == effectiveTier &&
                client.isInRetryCooldown(effectiveTier) -> PrivilegedServerState.DEGRADED_SHELL_FALLBACK
            health.state == PrivilegedServerState.FAILED -> PrivilegedServerState.FAILED
            else -> PrivilegedServerState.STOPPED
        }
        return DeviceChannelSnapshot(
            rootAvailable = root,
            wirelessAdbConnected = adb,
            accessibilityConnected = accessibilityConnected,
            privilegedServerState = effectiveState,
            privilegedServerTier = effectiveTier,
            targetDisplayId = displayId,
            apiLevel = apiLevelProvider(),
            excludedOverlaysPresent = excludedOverlaysPresent,
            allowRootGestureFallback = allowRootGestureFallback,
            rootPrivilegedRevoked = rootRevoked,
            wirelessAdbPrivilegedRevoked = adbRevoked,
        )
    }

    fun canAttemptPrivileged(displayId: Int = Display.DEFAULT_DISPLAY): Boolean {
        val snap = snapshot(displayId = displayId, accessibilityConnected = false)
        return snap.isPrivilegedServerEligible
    }

    fun route(
        operation: DeviceOperationKind,
        displayId: Int = Display.DEFAULT_DISPLAY,
        accessibilityConnected: Boolean,
        excludedOverlaysPresent: Boolean = false,
        allowRootGestureFallback: Boolean = false,
    ): ChannelRoutePlan = DeviceChannelArbiter.route(
        operation = operation,
        snapshot = snapshot(
            displayId = displayId,
            accessibilityConnected = accessibilityConnected,
            excludedOverlaysPresent = excludedOverlaysPresent,
            allowRootGestureFallback = allowRootGestureFallback,
        ),
    )

    fun isServerPreferred(plan: ChannelRoutePlan): Boolean {
        val first = plan.primaryChannel
        return first == DeviceRouteChannel.PRIVILEGED_SERVER_ROOT ||
            first == DeviceRouteChannel.PRIVILEGED_SERVER_ADB
    }

    fun hasPrivilegedChannel(plan: ChannelRoutePlan): Boolean =
        plan.orderedChannels.any {
            it == DeviceRouteChannel.PRIVILEGED_SERVER_ROOT || it == DeviceRouteChannel.PRIVILEGED_SERVER_ADB
        }

    fun ensureLazyConnectedIfEligible(): Boolean {
        val client = activeClient() ?: return false
        val health = client.currentHealth()
        if (health.isConnected && !client.isTierRevoked(health.tier)) return true
        if (!client.canAttemptConnection(context)) return false
        if (injectedClient == null && context == null) return false
        return client.ensureConnected(context).isConnected
    }

    fun tryCaptureScreenshotPng(displayId: Int): Pair<ByteArray, String>? {
        val client = connectedClientOrNull() ?: return null
        val resp = client.execute(
            context,
            PrivilegedRpcOp.SCREENSHOT,
            mapOf("display_id" to displayId.toString()),
        )
        val encoded = resp.binaryBase64?.takeIf { resp.ok && it.isNotBlank() } ?: return null
        val bytes = runCatching { PrivilegedRpcFraming.decodeBase64(encoded) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val tierTag = client.currentHealth().tier.wireName.ifBlank { "privileged_server" }
        return bytes to "privileged_server:$tierTag"
    }

    fun tryTap(displayId: Int, x: Int, y: Int): PrivilegedOpResult? {
        val client = connectedClientOrNull() ?: return null
        return client.execute(
            context,
            PrivilegedRpcOp.INPUT_TAP,
            mapOf("display_id" to displayId.toString(), "x" to x.toString(), "y" to y.toString()),
        ).toBridgeResult(client)
    }

    fun tryLongPress(displayId: Int, x: Int, y: Int, durationMs: Int): PrivilegedOpResult? {
        val client = connectedClientOrNull() ?: return null
        return client.execute(
            context,
            PrivilegedRpcOp.INPUT_LONG_PRESS,
            mapOf(
                "display_id" to displayId.toString(),
                "x" to x.toString(),
                "y" to y.toString(),
                "duration_ms" to durationMs.toString(),
            ),
        ).toBridgeResult(client)
    }

    fun trySwipe(
        displayId: Int,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ): PrivilegedOpResult? {
        val client = connectedClientOrNull() ?: return null
        return client.execute(
            context,
            PrivilegedRpcOp.INPUT_SWIPE,
            mapOf(
                "display_id" to displayId.toString(),
                "x1" to x1.toString(),
                "y1" to y1.toString(),
                "x2" to x2.toString(),
                "y2" to y2.toString(),
                "duration_ms" to durationMs.toString(),
            ),
        ).toBridgeResult(client)
    }

    fun tryKey(displayId: Int, keyCode: Int, metaState: Int = 0): PrivilegedOpResult? {
        val client = connectedClientOrNull() ?: return null
        return client.execute(
            context,
            PrivilegedRpcOp.INPUT_KEY,
            mapOf(
                "display_id" to displayId.toString(),
                "key_code" to keyCode.toString(),
                "meta_state" to metaState.toString(),
            ),
        ).toBridgeResult(client)
    }

    fun tryInputText(displayId: Int, text: String): PrivilegedOpResult? {
        val client = connectedClientOrNull() ?: return null
        return client.execute(
            context,
            PrivilegedRpcOp.INPUT_TEXT,
            mapOf("display_id" to displayId.toString(), "text" to text),
        ).toBridgeResult(client)
    }

    fun tryQueryTopWindow(displayId: Int): JSONObject? {
        val client = connectedClientOrNull() ?: return null
        val resp = client.execute(
            context,
            PrivilegedRpcOp.QUERY_TOP_ACTIVITY,
            mapOf("display_id" to displayId.toString()),
        )
        if (!resp.ok) return null
        val pkg = resp.payload["package"].orEmpty()
        if (pkg.isBlank()) return null
        return JSONObject()
            .put("source", "privileged_server")
            .put("package", pkg)
            .put("component", resp.payload["component"].orEmpty().ifBlank { pkg })
    }

    fun tryExecShell(command: String, timeoutMs: Long = 8_000L): PrivilegedOpResult? {
        val client = connectedClientOrNull() ?: return null
        return client.execute(
            context,
            PrivilegedRpcOp.EXEC_SHELL,
            mapOf("command" to command, "timeout_ms" to timeoutMs.toString()),
            timeoutMs = timeoutMs,
        ).toBridgeResult(client)
    }

    private fun connectedClientOrNull(): NexoPrivilegedServerClient? {
        val client = activeClient() ?: return null
        if (client.currentHealth().isConnected) return client
        if (ensureLazyConnectedIfEligible() && client.currentHealth().isConnected) return client
        return null
    }

    private fun PrivilegedRpcResponse.toBridgeResult(client: NexoPrivilegedServerClient): PrivilegedOpResult {
        val executorName = payload["executor"].orEmpty()
            .ifBlank { "privileged_server_${client.currentHealth().tier.wireName}" }
        return PrivilegedOpResult(
            ok = ok,
            code = code,
            message = message,
            outcomeUnknown = outcomeUnknown,
            executor = executorName,
            extra = payload,
        )
    }
}
