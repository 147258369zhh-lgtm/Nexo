package io.github.mangi.nexo.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.RootAccessState
import io.github.mangi.nexo.core.AgentLogger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

enum class RootAccessibilityRecoveryStatus {
    OFF, READY, ROOT_REQUIRED, NOT_CONFIGURED, MANUAL_REQUIRED, RECOVERING, WAITING, EXHAUSTED, FAILED, UNCONFIRMED, SAVE_FAILED,
}

data class RootAccessibilityRecoveryState(
    val enabled: Boolean = false,
    val status: RootAccessibilityRecoveryStatus = RootAccessibilityRecoveryStatus.OFF,
)

/** 应用进程存活期间的可选恢复。读取状态不执行 su，不替代 Root 授权或系统无障碍授权。 */
class RootAccessibilityRecoveryCoordinator(
    private val connection: AccessibilityConnection,
    private val rootState: () -> StateFlow<RootAccessState>,
    private val protectionActive: (Context) -> Boolean,
    private val registerScreenReceiver: (Context, () -> Unit) -> Unit,
    private val scheduleWatchdog: (Context) -> Unit,
    private val logger: AgentLogger,
    serviceClass: Class<out AccessibilityService>,
) {
    private val storage = AccessibilityRecoveryStorage()
    internal val helper = AccessibilityRecoveryHelper(serviceClass, storage, ::rootGranted, ::isEnabled, logger)
    private fun rootGranted(): Boolean = rootState().value.isGranted

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(RootAccessibilityRecoveryState())
    val state = mutableState.asStateFlow()
    private val running = AtomicBoolean()
    private val executionLock = ReentrantLock()
    @Volatile private var appContext: Context? = null

    @Synchronized
    fun initialize(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        storage.budget(app)
        mutableState.value = RootAccessibilityRecoveryState(isEnabled(app))
        registerScreenReceiver(app) { onScreenUnlock(app) }
        scheduleWatchdog(app)
        scope.launch {
            rootState().collect {
                maybeAutoEnable(app)
                schedule(app)
            }
        }
        scope.launch {
            connection.health.observeChanges(app).collect {
                if (connection.isAvailable(app)) markUserAuthorized(app)
                maybeAutoEnable(app)
                schedule(app)
            }
        }
    }

    fun markUserAuthorized(context: Context) {
        val app = context.applicationContext
        storage.markUserAuthorized(app)
        maybeAutoEnable(app)
    }

    fun isUserAuthorized(context: Context) = storage.isUserAuthorized(context)

    private fun maybeAutoEnable(context: Context): Boolean {
        storage.enabled(context)?.let { return it }
        if (rootGranted() && (isUserAuthorized(context) || connection.health.configured(context) == true)) {
            storage.setEnabled(context, true)
            mutableState.value = mutableState.value.copy(enabled = true)
            return true
        }
        return false
    }

    fun isEnabled(context: Context): Boolean =
        storage.enabled(context) ?: maybeAutoEnable(context)

    fun canRecover(context: Context): Boolean = rootGranted() && isEnabled(context) &&
        (connection.health.configured(context) == true || isUserAuthorized(context)) && !storage.pending(context)

    /** 保留开关允许 Root 丢失时关闭；开启不会触发 Root 弹窗或擅自开启系统服务。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        initialize(context)
        val saved = storage.setEnabled(context, enabled)
        if (!saved) {
            mutableState.value = mutableState.value.copy(status = RootAccessibilityRecoveryStatus.SAVE_FAILED)
            return
        }
        mutableState.value = RootAccessibilityRecoveryState(enabled)
        if (enabled && !storage.budget(context).reset()) {
            mutableState.value = RootAccessibilityRecoveryState(enabled, RootAccessibilityRecoveryStatus.SAVE_FAILED)
            return
        }
        schedule(context.applicationContext)
    }

    fun retry(context: Context): Boolean {
        initialize(context)
        if (!isEnabled(context)) {
            mutableState.value = RootAccessibilityRecoveryState(false, RootAccessibilityRecoveryStatus.OFF)
            return false
        }
        if (!resetRecoveryBudget(context)) {
            mutableState.value = mutableState.value.copy(status = RootAccessibilityRecoveryStatus.SAVE_FAILED)
            return false
        }
        schedule(context.applicationContext)
        return true
    }

    /** 亮屏/解锁或回到前台时若无障碍已断开，重置冷却退避并立即触发恢复。 */
    fun onScreenUnlock(context: Context) {
        val app = context.applicationContext
        if (!isEnabled(app) || !rootGranted()) return
        scope.launch {
            if (!connection.isAvailable(app) && canRecover(app)) {
                storage.budget(app).reset()
                schedule(app)
            }
        }
    }

    fun onUserForeground(context: Context) {
        onScreenUnlock(context)
    }

    /** GUI 工具调用前自动重置冷却退避，避免后台退避阻塞前台用户任务。 */
    fun onPreGuiRecovery(context: Context) {
        val app = context.applicationContext
        if (isEnabled(app) && rootGranted()) {
            storage.budget(app).reset()
        }
    }

    /** Resets the bounded recovery cooldown backoff. */
    private fun resetRecoveryBudget(context: Context): Boolean = storage.budget(context).reset()

    fun watchdogTick(app: Context) {
        initialize(app)
        if (connection.isAvailable(app)) {
            markUserAuthorized(app)
            return
        }
        if (!canRecover(app)) return
        ensureRiskCloseExemptionBlocking(app)
        val outcome = recoverBlocking(app)
        logger.info(
            "Agent accessibility watchdog_tick available=${outcome.available} code=${outcome.code}",
        )
    }

    private fun schedule(context: Context) {
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            try {
                delay(1_500L) // 给系统正常绑定留出时间，合并同批设置/生命周期事件。
                var consecutiveWaits = 0
                while (true) {
                    // ColorOS 的解锁后风控会先于 Android 无障碍绑定执行；在每个恢复周期先做
                    // 包级、可逆、幂等豁免。
                    val exemption = runInterruptible { ensureRiskCloseExemptionBlocking(context) }
                    val result = runInterruptible { recoverBlocking(context) }
                    if (exemption == VendorRiskCloseExemptionOutcome.FAILED && result.available) {
                        update(context, RootAccessibilityRecoveryStatus.MANUAL_REQUIRED)
                        break
                    }
                    val currentStatus = state.value.status
                    if (result.available || currentStatus !in setOf(
                            RootAccessibilityRecoveryStatus.FAILED, RootAccessibilityRecoveryStatus.WAITING,
                        )) break
                    consecutiveWaits++
                    // 较长冷却交给 WorkManager 看门狗、亮屏解锁、前台或 GUI 入口唤醒，不长期空转协程。
                    if (consecutiveWaits >= 5) break
                    delay(5_000L)
                }
            } finally {
                running.set(false)
            }
        }
    }

    fun recoverBlocking(context: Context): AccessibilityEnableResult {
        if (Looper.myLooper() == Looper.getMainLooper()) return failure("ACCESSIBILITY_RECOVERY_BACKGROUND_REQUIRED")
        if (Thread.currentThread().isInterrupted) return failure("ACCESSIBILITY_RECOVERY_CANCELLED")
        if (!executionLock.tryLock()) return failure("ACCESSIBILITY_RECOVERY_BUSY")
        try {
            val connected = connection.isAvailable(context)
            val history = connection.healthHistory(context) ?: connection.health.history.value
            val bootCount = storage.bootCount(context)
            val sameBoot = history.connectionBootCount != null && history.connectionBootCount == bootCount
            storage.budget(context).recordConnection(
                history.lastConnectedAtMs.takeIf { sameBoot },
                history.lastDisconnectedAtMs.takeIf { sameBoot },
                SystemClock.elapsedRealtime(),
                connected,
                bootCount,
            )
            if (connected) {
                markUserAuthorized(context)
                clearPendingAfterUserConnection(context)
                update(context, if (isEnabled(context)) RootAccessibilityRecoveryStatus.READY else RootAccessibilityRecoveryStatus.OFF)
                return AccessibilityEnableResult.available(false)
            }
            if (!isEnabled(context)) { update(context, RootAccessibilityRecoveryStatus.OFF); return failure("ACCESSIBILITY_UNAVAILABLE") }
            if (!rootGranted()) { update(context, RootAccessibilityRecoveryStatus.ROOT_REQUIRED); return failure("ROOT_REQUIRED") }
            // 上次中断留下不确定状态时不自动重放，交给系统设置恢复。
            if (storage.pending(context)) { update(context, RootAccessibilityRecoveryStatus.UNCONFIRMED); return failure("ACCESSIBILITY_REPAIR_UNCONFIRMED") }
            val configured = connection.health.configured(context) == true
            val authorized = isUserAuthorized(context)
            if (!configured && !authorized) {
                update(context, RootAccessibilityRecoveryStatus.NOT_CONFIGURED)
                return failure("ACCESSIBILITY_UNAVAILABLE")
            }
            if (protectionActive(context)) {
                update(context, RootAccessibilityRecoveryStatus.READY)
                return failure("ACCESSIBILITY_PROTECTION_ACTIVE") // 两种恢复后端不同时写入。
            }
            val wait = storage.budget(context).acquire(System.currentTimeMillis(), bootCount)
            if (wait == null) { update(context, RootAccessibilityRecoveryStatus.SAVE_FAILED); return failure("ACCESSIBILITY_RECOVERY_SAVE_FAILED") }
            if (wait > 0L) { update(context, RootAccessibilityRecoveryStatus.WAITING); return failure("ACCESSIBILITY_RECOVERY_COOLDOWN") }
            update(context, RootAccessibilityRecoveryStatus.RECOVERING)
            val outcome = helper.rebind(context)
            if (outcome != AccessibilityRebindOutcome.REQUESTED) {
                val status = when {
                    storage.pending(context) -> RootAccessibilityRecoveryStatus.UNCONFIRMED
                    !rootGranted() -> RootAccessibilityRecoveryStatus.ROOT_REQUIRED
                    !isEnabled(context) -> RootAccessibilityRecoveryStatus.OFF
                    connection.health.configured(context) != true && !isUserAuthorized(context) ->
                        RootAccessibilityRecoveryStatus.NOT_CONFIGURED
                    outcome == AccessibilityRebindOutcome.MANUAL_REQUIRED -> RootAccessibilityRecoveryStatus.MANUAL_REQUIRED
                    else -> RootAccessibilityRecoveryStatus.FAILED
                }
                update(context, status)
                return failure(when (status) {
                    RootAccessibilityRecoveryStatus.UNCONFIRMED -> "ACCESSIBILITY_REPAIR_UNCONFIRMED"
                    RootAccessibilityRecoveryStatus.MANUAL_REQUIRED -> "ACCESSIBILITY_ROOT_RECOVERY_MANUAL_REQUIRED"
                    else -> "ACCESSIBILITY_ROOT_RECOVERY_FAILED"
                }, true)
            }
            repeat(60) {
                if (connection.isAvailable(context)) {
                    markUserAuthorized(context)
                    update(context, if (isEnabled(context)) RootAccessibilityRecoveryStatus.READY else RootAccessibilityRecoveryStatus.OFF)
                    return AccessibilityEnableResult.available(true)
                }
                if (Thread.currentThread().isInterrupted || !isEnabled(context) || !rootGranted()) {
                    update(context, if (isEnabled(context)) RootAccessibilityRecoveryStatus.ROOT_REQUIRED else RootAccessibilityRecoveryStatus.OFF)
                    return failure("ACCESSIBILITY_RECOVERY_CANCELLED", true)
                }
                SystemClock.sleep(100L)
            }
            update(context, RootAccessibilityRecoveryStatus.FAILED)
            return failure("ACCESSIBILITY_REPAIR_TIMEOUT", true)
        } finally {
            executionLock.unlock()
            // GUI 入口可能先于自动检查取得锁，失败后仍需接回有界后台重试。
            if (!running.get() && state.value.status == RootAccessibilityRecoveryStatus.FAILED) schedule(context.applicationContext)
        }
    }

    /**
     * 在用户已经开启 Nexo Root 恢复的前提下，幂等登记 ColorOS 的包级风险关闭豁免。
     * 不修改无障碍总开关，也不影响其他无障碍服务；非 ColorOS 缺少该键时保持原状。
     */
    private fun ensureRiskCloseExemptionBlocking(context: Context): VendorRiskCloseExemptionOutcome {
        if (Looper.myLooper() == Looper.getMainLooper()) return VendorRiskCloseExemptionOutcome.FAILED
        if (!isEnabled(context) || !rootGranted()) return VendorRiskCloseExemptionOutcome.UNSUPPORTED
        if (Thread.currentThread().isInterrupted) return VendorRiskCloseExemptionOutcome.FAILED
        if (!executionLock.tryLock()) return VendorRiskCloseExemptionOutcome.FAILED
        try {
            val outcome = helper.exempt(context)
            when (outcome) {
                VendorRiskCloseExemptionOutcome.APPLIED,
                VendorRiskCloseExemptionOutcome.ALREADY_EXEMPT,
                VendorRiskCloseExemptionOutcome.UNSUPPORTED,
                null -> if (connection.isAvailable(context)) {
                    update(context, RootAccessibilityRecoveryStatus.READY)
                }
                VendorRiskCloseExemptionOutcome.FAILED -> update(context, RootAccessibilityRecoveryStatus.MANUAL_REQUIRED)
            }
            return outcome ?: VendorRiskCloseExemptionOutcome.FAILED
        } finally {
            executionLock.unlock()
        }
    }

    fun clearPendingAfterUserConnection(context: Context) {
        if (connection.isAvailable(context)) storage.clearPending(context)
    }

    private fun update(context: Context, status: RootAccessibilityRecoveryStatus) {
        mutableState.value = RootAccessibilityRecoveryState(isEnabled(context), status)
        logger.info("Agent accessibility root_recovery state=$status")
    }

    private fun failure(code: String, requested: Boolean = false) = AccessibilityEnableResult.failure(
        code, "无障碍恢复未完成（$code）；请检查权限健康页或在系统设置中重新开启 Nexo。本次屏幕操作未执行。", requested,
    )
}
