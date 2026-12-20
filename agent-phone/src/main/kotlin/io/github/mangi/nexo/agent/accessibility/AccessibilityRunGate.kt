package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.RunLifecycle
import io.github.mangi.nexo.agent.runtime.GuiControlCoordinator
import io.github.mangi.nexo.agent.runtime.GuiInterventionTimeoutException
import io.github.mangi.nexo.agent.tool.ToolExecutionDecision
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 单次 run 共享等待预算；等待在 GUI action 外，取消能唤醒条件等待和 Root helper。 */
class AccessibilityRunGate(
    private val controller: RunLifecycle,
    private val gui: GuiControlCoordinator.RunControl,
    private val serviceAvailable: () -> Boolean,
    private val requestRecovery: () -> AccessibilityEnableResult,
    private val onEvent: (AgentEvent.AccessibilityWaiting) -> Unit,
    private val requiresAccessibility: (String) -> Boolean,
    private val requiresFreshObservation: (String) -> Boolean,
    private val totalWaitMs: Long = 300_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val pollMs: Long = 250L,
    private val minimumRecoveryBudgetMs: Long = 22_000L,
    private val wirelessAdbFallbackAvailable: (String) -> Boolean = { false },
    private val privilegedFallbackAvailable: (String) -> Boolean = wirelessAdbFallbackAvailable,
    private val observeAvailability: ((() -> Unit) -> AutoCloseable) = { AutoCloseable {} },
) {
    private val lock = ReentrantLock()
    private val availabilityLock = ReentrantLock()
    private val availabilityChanged = availabilityLock.newCondition()
    private var availabilityRevision = 0L
    private var spentMs = 0L
    private var outage = 0
    private var lastRecoveryFailure: AccessibilityEnableResult? = null

    fun prepare(toolName: String): ToolExecutionDecision {
        if (!requiresAccessibility(toolName)) return ToolExecutionDecision.Allow
        if (privilegedFallbackAvailable(toolName) || wirelessAdbFallbackAvailable(toolName)) {
            return ToolExecutionDecision.Allow
        }
        controller.throwIfCancelled()
        val thread = Thread.currentThread()
        val binding = controller.register(thread::interrupt)
        var locked = false
        var startedAt: Long? = null
        var waiting = false
        var observation: AutoCloseable? = null
        try {
            lock.lockInterruptibly()
            locked = true
            if (controller.isCancelled) throw AgentRunCancelledException()
            if (serviceAvailable()) return ToolExecutionDecision.Allow
            val remaining = (totalWaitMs - spentMs).coerceAtLeast(0L)
            if (remaining == 0L) return timeoutDecision(lastRecoveryFailure)
            outage++
            val outageStartedAt = nowMs()
            startedAt = outageStartedAt
            return gui.withAccessibilityIntervention(remaining) {
                waiting = true
                observation = observeAvailability { availabilityLock.withLock { availabilityRevision++; availabilityChanged.signalAll() } }
                onEvent(event(AccessibilityWaitPhase.WAITING))
                // 每次断线最多请求一次；后端自己执行用户设置、Root 能力和退避检查。
                if (remaining - (nowMs() - outageStartedAt) >= minimumRecoveryBudgetMs) {
                    try {
                        requestRecovery().takeUnless { it.available }?.let { lastRecoveryFailure = it }
                    } catch (failure: RuntimeException) {
                        if (failure is AgentRunCancelledException) throw failure
                        // 恢复后端异常仍允许用户手动恢复，不转为无限自动重试。
                    }
                }
                while (true) {
                    val revision = availabilityLock.withLock { availabilityRevision }
                    if (serviceAvailable()) break
                    if (controller.isCancelled) throw AgentRunCancelledException()
                    val timeLeft = remaining - (nowMs() - outageStartedAt)
                    if (timeLeft <= 0L) {
                        onEvent(event(AccessibilityWaitPhase.TIMED_OUT))
                        return@withAccessibilityIntervention timeoutDecision(lastRecoveryFailure)
                    }
                    availabilityLock.lockInterruptibly()
                    try {
                        if (availabilityRevision == revision) {
                            availabilityChanged.await(minOf(pollMs, timeLeft), TimeUnit.MILLISECONDS)
                        }
                    } finally {
                        availabilityLock.unlock()
                    }
                }
                if (controller.isCancelled) throw AgentRunCancelledException()
                onEvent(event(AccessibilityWaitPhase.RESTORED))
                if (requiresFreshObservation(toolName) || toolName == "open_system_panel") {
                    ToolExecutionDecision.Reject(
                        "ACCESSIBILITY_RESTORED_REOBSERVE",
                        "无障碍已恢复；此前屏幕观察已失效，本次操作未执行。请先 observe_screen，再决定下一步，勿重放旧坐标或输入。",
                    )
                } else ToolExecutionDecision.Allow
            }
        } catch (_: GuiInterventionTimeoutException) {
            onEvent(event(AccessibilityWaitPhase.TIMED_OUT))
            return timeoutDecision(lastRecoveryFailure)
        } catch (cancelled: AgentRunCancelledException) {
            if (waiting) onEvent(event(AccessibilityWaitPhase.CANCELLED))
            throw cancelled
        } catch (_: InterruptedException) {
            if (waiting) onEvent(event(AccessibilityWaitPhase.CANCELLED))
            Thread.currentThread().interrupt()
            throw AgentRunCancelledException()
        } finally {
            try {
                observation?.close()
            } finally {
                if (locked) {
                    startedAt?.let { spentMs = (spentMs + (nowMs() - it).coerceAtLeast(0L)).coerceAtMost(totalWaitMs) }
                    lock.unlock()
                }
                binding.close()
            }
        }
    }

    private fun event(phase: AccessibilityWaitPhase) = AgentEvent.AccessibilityWaiting(outage, phase)

    private fun timeoutDecision(recoveryFailure: AccessibilityEnableResult? = null) = ToolExecutionDecision.Reject(
        recoveryFailure?.code?.takeIf(String::isNotBlank) ?: "ACCESSIBILITY_WAIT_TIMEOUT",
        recoveryFailure?.message?.takeIf(String::isNotBlank)
            ?: "本任务的无障碍恢复等待已用尽；本次屏幕操作未执行。请在权限健康页恢复服务后再继续，勿重复调用等待。",
    )
}
