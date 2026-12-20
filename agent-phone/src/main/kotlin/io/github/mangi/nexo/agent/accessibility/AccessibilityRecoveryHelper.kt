package io.github.mangi.nexo.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.core.AgentLogger
import java.util.UUID
import org.json.JSONObject

internal data class AccessibilityRecoveryLease(val token: String, val createdAt: Long) {
    fun validAt(candidate: String, now: Long): Boolean =
        token == candidate && now - createdAt in 0L until 25_000L
}

internal class AccessibilityRecoveryHelper(
    private val serviceClass: Class<out AccessibilityService>,
    private val storage: AccessibilityRecoveryStorage,
    private val rootGranted: () -> Boolean,
    private val enabled: (Context) -> Boolean,
    private val logger: AgentLogger,
) {
    @Volatile private var lease: AccessibilityRecoveryLease? = null

    fun rebind(context: Context) = parseOutcome(
        execute(context, AccessibilityRecoveryCommandMain.ACTION_REBIND, "ACCESSIBILITY_ROOT_HELPER_UNAVAILABLE"),
    )

    fun exempt(context: Context) = parseRiskExemptionOutcome(
        execute(context, AccessibilityRecoveryCommandMain.ACTION_EXEMPT, "ACCESSIBILITY_ROOT_EXEMPTION_UNAVAILABLE"),
    )

    private fun execute(context: Context, action: String, unavailable: String): BoundedRootCommandExecutor.Result {
        val activeLease = AccessibilityRecoveryLease(UUID.randomUUID().toString(), SystemClock.elapsedRealtime())
        lease = activeLease
        return try {
            BoundedRootCommandExecutor(logger, rootGranted).use { executor ->
                executor.execute(
                    "CLASSPATH=${DeviceToolContract.quote(context.applicationInfo.sourceDir)} " +
                        "app_process /system/bin io.github.mangi.nexo.agent.accessibility.AccessibilityRecoveryCommandMain",
                    timeoutMillis = 15_000L,
                    maxOutputBytes = 8_192,
                    input = JSONObject().put("version", 1).put("token", activeLease.token)
                        .put("user_id", DeviceToolContract.appUserId(context))
                        .put("action", action).toString().toByteArray(Charsets.UTF_8),
                )
            }
        } catch (_: Exception) {
            BoundedRootCommandExecutor.Result.failed(unavailable)
        } finally {
            lease = null
        }
    }

    /** 仅 HealthProvider 在 UID0 + 协议检查后调用。token 只走 stdin，不写日志或磁盘。 */
    fun control(context: Context, token: String, phase: String): android.os.Bundle {
        val active = lease
        val valid = active?.validAt(token, SystemClock.elapsedRealtime()) == true
        if (!valid) return android.os.Bundle.EMPTY
        // 关闭恢复只停止后续尝试；当前事务若刚临时移除了 Nexo，仍允许还原，不将服务遗留关闭。
        val allowed = rootGranted() && if (phase == "restore") storage.pending(context) else enabled(context)
        if (phase == "begin" && allowed && !storage.savePending(context, true)) {
            return android.os.Bundle.EMPTY
        }
        if (phase == "complete" && !storage.savePending(context, false)) return android.os.Bundle.EMPTY
        return android.os.Bundle().apply {
            putBoolean("allowed", allowed)
            putBoolean("completed", phase == "complete")
            putBoolean("user_authorized", storage.isUserAuthorized(context))
            putInt("user_id", DeviceToolContract.appUserId(context))
            putString("component", ComponentName(context, serviceClass).flattenToString())
        }
    }
}

internal fun parseOutcome(result: BoundedRootCommandExecutor.Result): AccessibilityRebindOutcome? {
    if (!result.ok || result.truncated) return null
    return runCatching {
        val line = result.stdout.lineSequence().single { it.startsWith(AccessibilityRecoveryCommandMain.MARKER) }
        val payload = JSONObject(line.removePrefix(AccessibilityRecoveryCommandMain.MARKER))
        require(payload.getInt("version") == 1)
        if (payload.optString("exemption") == VendorRiskCloseExemptionOutcome.FAILED.name) {
            return AccessibilityRebindOutcome.MANUAL_REQUIRED
        }
        AccessibilityRebindOutcome.valueOf(payload.getString("outcome"))
    }.getOrNull()
}

internal fun parseRiskExemptionOutcome(result: BoundedRootCommandExecutor.Result): VendorRiskCloseExemptionOutcome? {
    if (!result.ok || result.truncated) return null
    return runCatching {
        val line = result.stdout.lineSequence().single { it.startsWith(AccessibilityRecoveryCommandMain.MARKER) }
        val payload = JSONObject(line.removePrefix(AccessibilityRecoveryCommandMain.MARKER))
        require(payload.getInt("version") == 1)
        VendorRiskCloseExemptionOutcome.valueOf(payload.getString("exemption"))
    }.getOrNull()
}
