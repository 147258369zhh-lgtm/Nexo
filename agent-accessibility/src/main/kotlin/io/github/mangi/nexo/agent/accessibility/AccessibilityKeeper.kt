package io.github.mangi.nexo.agent.accessibility

import android.content.Context
import android.os.SystemClock
import io.github.mangi.nexo.core.AgentLogger

private const val SERVICE_BIND_ATTEMPTS = 60
private const val SERVICE_BIND_POLL_MS = 100L

/**
 * 在 GUI 工具执行前确认 Nexo 无障碍服务已经真实连接。
 *
 * 优先使用用户开启的独立 Root 恢复；已有系统保护后端保留兼容。
 * 读取与普通操作不会申请 Root，恢复失败时不执行屏幕动作。
 */
class AccessibilityKeeper(
    private val connection: AccessibilityConnection,
    private val canRecover: (Context) -> Boolean,
    private val recover: (Context) -> AccessibilityEnableResult,
    private val protectionAvailable: () -> Boolean,
    private val protectionEnabled: (Context) -> Boolean,
    private val requestProtectionRecovery: (Context) -> Boolean,
    private val logger: AgentLogger,
) {
    fun ensureEnabledForGuiOperation(context: Context): AccessibilityEnableResult {
        val startedAt = SystemClock.elapsedRealtime()
        val result = if (!connection.isAvailable(context) && canRecover(context) &&
            !(protectionAvailable() && protectionEnabled(context))
        ) {
            recover(context)
        } else ensureAvailable(
            serviceAvailable = { connection.isAvailable(context) },
            protectionEnabled = { protectionEnabled(context) },
            requestRecovery = { requestProtectionRecovery(context) },
            awaitServiceBinding = { awaitServiceBinding(context) },
            protectionAvailable = protectionAvailable,
            serviceConfigured = { connection.health.configured(context) == true },
        )
        val elapsedMs = SystemClock.elapsedRealtime() - startedAt
        if (result.available) {
            logger.info(
                "Agent accessibility action=ensure_for_gui outcome=completed " +
                    "recoveryRequested=${result.recoveryRequested} " +
                    "elapsed_ms=$elapsedMs"
            )
        } else {
            logger.warn(
                "Agent accessibility action=ensure_for_gui outcome=failed " +
                    "code=${result.code} recoveryRequested=${result.recoveryRequested} " +
                    "elapsed_ms=$elapsedMs"
            )
        }
        return result
    }

    private fun awaitServiceBinding(context: Context): Boolean {
        repeat(SERVICE_BIND_ATTEMPTS) {
            if (Thread.currentThread().isInterrupted) return false
            if (connection.isAvailable(context)) return true
            SystemClock.sleep(SERVICE_BIND_POLL_MS)
        }
        return connection.isAvailable(context)
    }
}

data class AccessibilityEnableResult(
    val available: Boolean,
    val code: String = "",
    val message: String = "",
    val recoveryRequested: Boolean,
) {
    companion object {
        fun available(
            recoveryRequested: Boolean,
        ): AccessibilityEnableResult = AccessibilityEnableResult(
            available = true,
            recoveryRequested = recoveryRequested,
        )

        fun failure(
            code: String,
            message: String,
            recoveryRequested: Boolean,
        ): AccessibilityEnableResult = AccessibilityEnableResult(
            available = false,
            code = code,
            message = message,
            recoveryRequested = recoveryRequested,
        )
    }
}

internal fun ensureAvailable(
    serviceAvailable: () -> Boolean,
    protectionEnabled: () -> Boolean,
    requestRecovery: () -> Boolean,
    awaitServiceBinding: () -> Boolean,
    protectionAvailable: () -> Boolean = { true },
    serviceConfigured: () -> Boolean = { false },
): AccessibilityEnableResult {
    if (serviceAvailable()) {
        return AccessibilityEnableResult.available(recoveryRequested = false)
    }
    if (!protectionAvailable() || !protectionEnabled()) {
        val disconnected = serviceConfigured()
        return AccessibilityEnableResult.failure(
            code = if (disconnected) "ACCESSIBILITY_DISCONNECTED" else "ACCESSIBILITY_UNAVAILABLE",
            message = if (disconnected) {
                "Nexo 无障碍已启用但服务未连接；请在系统无障碍设置中重新开启，本次 GUI 操作未执行"
            } else {
                "Nexo 无障碍服务未连接；请在系统设置中开启 Nexo 无障碍服务"
            },
            recoveryRequested = false,
        )
    }
    if (!requestRecovery()) {
        return AccessibilityEnableResult.failure(
            code = "ACCESSIBILITY_PROTECTION_UNAVAILABLE",
            message = "无障碍保护后端不可用；本次 GUI 操作未执行",
            recoveryRequested = true,
        )
    }
    if (!awaitServiceBinding()) {
        return AccessibilityEnableResult.failure(
            code = "ACCESSIBILITY_REPAIR_TIMEOUT",
            message = "Nexo 无障碍服务未在恢复时限内连接；本次 GUI 操作未执行",
            recoveryRequested = true,
        )
    }
    return AccessibilityEnableResult.available(recoveryRequested = true)
}
