package io.github.mangi.nexo.agent.virtualdisplay

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow

data class VirtualDisplayHealthProbe(
    val sessionId: String,
    val displayId: Int,
    val scheduleGeneration: Long,
)

internal sealed interface VirtualDisplayLaunchSnapshot {
    val packageName: String
    val appName: String
    val intent: Intent

    data class App(
        override val packageName: String,
        override val appName: String,
        override val intent: Intent,
    ) : VirtualDisplayLaunchSnapshot

    data class Uri(
        override val packageName: String,
        override val appName: String,
        override val intent: Intent,
    ) : VirtualDisplayLaunchSnapshot
}

internal enum class VirtualDisplayLaunchOutcome { SENT, REJECTED, UNCONFIRMED }

/**
 * Encapsulates in-process/Root activity launch helpers, periodic health checks,
 * target-window confirmation probes, and bounded recovery orchestration.
 */
internal class VirtualDisplayLaunchAndHealth(
    private val lock: ReentrantLock,
    private val snapshots: MutableStateFlow<VirtualDisplaySnapshot>,
    private val healthScheduleGeneration: AtomicLong,
    private val isDisplayHealthyLocked: (Context) -> Boolean,
    private val contextProvider: () -> Context?,
) {
    private val healthExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { action ->
        Thread(action, "nexo-vd-health").apply { isDaemon = true }
    }
    private var healthCheck: ScheduledFuture<*>? = null
    var recoveryAttempt: Int = 0
    var lastRecoveryAtElapsedMs: Long = Long.MIN_VALUE
    var recoveryInFlight: Boolean = false
    var lastLaunch: VirtualDisplayLaunchSnapshot? = null

    fun executeOnHealthExecutor(task: () -> Unit) {
        runCatching { healthExecutor.execute(task) }
    }

    fun cancelHealthCheckLocked() {
        healthScheduleGeneration.incrementAndGet()
        healthCheck?.cancel(false)
        healthCheck = null
    }

    fun resetRecoveryStateLocked() {
        recoveryInFlight = false
        recoveryAttempt = 0
        lastLaunch = null
    }

    fun shutdown() {
        healthExecutor.shutdownNow()
    }

    fun isHealthProbeCurrentLocked(
        probe: VirtualDisplayHealthProbe,
        snapshot: VirtualDisplaySnapshot,
    ): Boolean = !recoveryInFlight &&
        probe.scheduleGeneration == healthScheduleGeneration.get() &&
        snapshot.active &&
        snapshot.lifecycle == VirtualDisplayLifecycle.ACTIVE &&
        snapshot.sessionId == probe.sessionId &&
        snapshot.displayId == probe.displayId

    fun scheduleHealthCheckLocked(
        context: Context,
        sessionId: String,
        displayId: Int,
        onRecoveryNeeded: (failureReason: String, probe: VirtualDisplayHealthProbe) -> Unit,
    ) {
        healthCheck?.cancel(false)
        val probe = VirtualDisplayHealthProbe(
            sessionId = sessionId,
            displayId = displayId,
            scheduleGeneration = healthScheduleGeneration.incrementAndGet(),
        )
        healthCheck = healthExecutor.scheduleWithFixedDelay(
            {
                val failure = lock.withLock {
                    val snapshot = snapshots.value
                    when {
                        !isHealthProbeCurrentLocked(probe, snapshot) -> null
                        snapshot.materializingToMain || snapshot.failureReason == "HANDOFF_UNCONFIRMED" -> null
                        !isDisplayHealthyLocked(context) -> "DISPLAY_OR_BRIDGE_LOST"
                        !snapshot.surfacePaused && !snapshot.hasPicture &&
                            !snapshot.hasFreshFrame(SystemClock.elapsedRealtime()) -> {
                            if (snapshot.failureReason == null) {
                                snapshots.value = snapshot.copy(failureReason = "NO_FIRST_FRAME")
                            }
                            null
                        }
                        else -> null
                    }
                }
                if (failure != null) onRecoveryNeeded(failure, probe)
                else probeTargetWindow(probe)
            },
            HEALTH_CHECK_INTERVAL_MS,
            HEALTH_CHECK_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    fun probeTargetWindow(probe: VirtualDisplayHealthProbe) {
        val before = snapshots.value
        if (!before.awaitingTargetWindow || before.packageName.isBlank() || before.surfacePaused ||
            before.materializingToMain || before.sessionId != probe.sessionId
        ) return
        val ctx = contextProvider()
        val observed = VirtualDisplayController.host?.currentPackage(ctx, probe.displayId)
            ?: VirtualDisplayPrivilegedOpsBridge.resolve(ctx)?.let { ops ->
                runCatching { ops.queryTopPackageOnDisplay(probe.displayId) }.getOrNull()
            }
        lock.withLock {
            val current = snapshots.value
            if (!isHealthProbeCurrentLocked(probe, current) || current.startedAtElapsedMs != before.startedAtElapsedMs ||
                !current.awaitingTargetWindow || current.packageName != before.packageName
            ) return
            val frameConfirmed = current.hasPicture &&
                current.lastFrameAtElapsedMs > current.startedAtElapsedMs &&
                SystemClock.elapsedRealtime() - current.startedAtElapsedMs >= 1_500L
            if (observed == current.packageName || frameConfirmed) {
                snapshots.value = current.copy(
                    awaitingTargetWindow = false,
                    failureReason = current.failureReason.takeUnless { it == "NO_TARGET_WINDOW" },
                )
            } else if (current.failureReason == null && SystemClock.elapsedRealtime() - current.startedAtElapsedMs >= 8_000L) {
                snapshots.value = current.copy(failureReason = "NO_TARGET_WINDOW")
            }
        }
    }

    fun canRecoverNowLocked(nowElapsedMs: Long): Boolean =
        !(nowElapsedMs - lastRecoveryAtElapsedMs < RECOVERY_WINDOW_MS && recoveryAttempt >= MAX_RECOVERY_ATTEMPTS)

    fun launchInProcess(context: Context, displayId: Int, intent: Intent): VirtualDisplayLaunchOutcome {
        val allowed = runCatching {
            context.getSystemService(ActivityManager::class.java)?.isActivityStartAllowedOnDisplay(context, displayId, intent)
        }.getOrNull() == true
        if (!allowed) return VirtualDisplayLaunchOutcome.REJECTED
        return try {
            context.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
            VirtualDisplayLaunchOutcome.SENT
        } catch (_: android.content.ActivityNotFoundException) {
            VirtualDisplayLaunchOutcome.REJECTED
        } catch (_: SecurityException) {
            VirtualDisplayLaunchOutcome.REJECTED
        } catch (_: Exception) {
            VirtualDisplayLaunchOutcome.UNCONFIRMED
        }
    }

    fun launchFromRoot(command: String, rootAvailable: () -> Boolean): VirtualDisplayLaunchOutcome {
        val result = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable).use {
            it.execute(command, timeoutMillis = 6_000L)
        }
        return when {
            !result.timedOut && hasVirtualActivityLaunchError(result.stdout, result.stderr) -> VirtualDisplayLaunchOutcome.REJECTED
            result.exitCode == 0 && !result.timedOut && result.errorCode.isBlank() -> VirtualDisplayLaunchOutcome.SENT
            result.errorCode in setOf("ROOT_REQUIRED", "ROOT_UNAVAILABLE", "ROOT_EXECUTOR_CLOSED") -> VirtualDisplayLaunchOutcome.REJECTED
            else -> VirtualDisplayLaunchOutcome.UNCONFIRMED
        }
    }

    fun uriDisplayName(intent: Intent): String =
        intent.data?.host?.takeIf { it.isNotBlank() }
            ?: intent.data?.scheme?.takeIf { it.isNotBlank() }
            ?: intent.`package`.orEmpty()

    companion object {
        const val HEALTH_CHECK_INTERVAL_MS = 3_000L
        const val RECOVERY_WINDOW_MS = 60_000L
        const val MAX_RECOVERY_ATTEMPTS = 1
    }
}
