package io.github.mangi.nexo.agent.runtime

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 手机界面只有一个操作所有者；锁只保护所有权，模型推理和工具执行不在锁内运行。 */
internal class GuiControlCoordinator {
    data class State(
        val ownerRunId: String? = null,
        val userPaused: Boolean = false,
        val accessibilityWaiting: Boolean = false,
    )

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val waiting = ArrayDeque<RunControl>()
    private var owner: RunControl? = null
    private var userPauseRequested = false
    private var pausedController: AgentRunController? = null
    private var generation = 0L
    private var userActions = 0
    private val accessibilityInterventions = mutableSetOf<Any>()
    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    fun openRun(
        runId: String,
        controller: AgentRunController,
        onStatusChanged: (GuiControlStatus) -> Unit = {},
    ): RunControl = RunControl(runId, controller, onStatusChanged).also { control ->
        control.bindCancellation(controller.register(control::close))
    }

    fun pauseForUser(runId: String): Boolean {
        val paused = lock.withLock {
            val current = owner?.takeIf { it.runId == runId && !it.closed } ?: return false
            if (userPauseRequested) return true
            current.controller.pause()
            userPauseRequested = true
            pausedController = current.controller
            generation++
            if (current.activeActions == 0) {
                mutableState.value = snapshotState(current.runId, userPaused = true)
                current
            } else {
                null
            }
        }
        paused?.notifyStatus(GuiControlStatus.UserPaused)
        return true
    }

    fun resumeForUser(): Boolean {
        val resumed = lock.withLock {
            if (!userPauseRequested) return false
            pausedController?.resume()
            userPauseRequested = false
            generation++
            val current = owner?.takeUnless { it.closed }
            pausedController = null
            mutableState.value = snapshotState(current?.runId)
            changed.signalAll()
            current
        }
        resumed?.notifyStatus(GuiControlStatus.Acquired)
        return true
    }

    fun withUserAction(runId: String?, timeoutMs: Long = 3000, block: () -> Unit): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        lock.withLock {
            if (runId == null) return false
            while ((owner?.activeActions ?: 0) > 0 || userActions != 0) {
                if (!userPauseRequested || owner?.runId != runId || accessibilityInterventions.isNotEmpty()) return false
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                changed.awaitNanos(remaining)
            }
            if (!userPauseRequested || owner?.runId != runId || accessibilityInterventions.isNotEmpty()) return false
            userActions++
            generation++
        }
        try { block() } finally { lock.withLock { userActions--; generation++; changed.signalAll() } }
        return true
    }

    fun withIdleUserAction(block: () -> Unit): Boolean {
        lock.withLock {
            if (owner != null || userPauseRequested || userActions != 0 || accessibilityInterventions.isNotEmpty()) return false
            userActions++
            generation++
        }
        try { block() } finally { lock.withLock { userActions--; generation++; changed.signalAll() } }
        return true
    }

    private fun snapshotState(ownerRunId: String? = owner?.runId, userPaused: Boolean = userPauseRequested) =
        State(ownerRunId, userPaused, accessibilityInterventions.isNotEmpty())

    internal inner class RunControl internal constructor(
        val runId: String,
        internal val controller: AgentRunController,
        private val onStatusChanged: (GuiControlStatus) -> Unit,
    ) : AutoCloseable {
        internal var closed = false
        internal var activeActions = 0
        private var releaseRequested = false
        private var cancellationBinding: AgentRunController.ResourceBinding? = null

        internal fun bindCancellation(binding: AgentRunController.ResourceBinding) = lock.withLock {
            if (closed) binding.close() else cancellationBinding = binding
        }

        fun <T> withAction(block: (generation: Long) -> T): T {
            controller.throwIfCancelled()
            val queued = lock.withLock {
                checkOpen()
                if (owner !== this && !waiting.contains(this)) {
                    waiting.addLast(this)
                    owner != null || userPauseRequested || accessibilityInterventions.isNotEmpty() || waiting.first() !== this
                } else {
                    false
                }
            }
            if (queued) notifyStatus(GuiControlStatus.Waiting)
            var acquired = false
            val actionGeneration = lock.withLock {
                while (true) {
                    checkOpen()
                    if (owner === this && !userPauseRequested && userActions == 0 && accessibilityInterventions.isEmpty()) break
                    if (owner == null && !userPauseRequested && userActions == 0 && accessibilityInterventions.isEmpty() && waiting.peekFirst() === this) {
                        waiting.removeFirst()
                        owner = this
                        generation++
                        acquired = true
                        mutableState.value = snapshotState(runId)
                        break
                    }
                    try {
                        changed.await()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        waiting.remove(this)
                        changed.signalAll()
                        throw AgentRunCancelledException()
                    }
                }
                activeActions++
                generation
            }
            try {
                if (acquired) notifyStatus(GuiControlStatus.Acquired)
                if (controller.isCancelled) throw AgentRunCancelledException()
                return block(actionGeneration)
            } finally {
                val status = lock.withLock {
                    activeActions--
                    changed.signalAll()
                    when {
                        activeActions != 0 -> null
                        releaseRequested || closed -> releaseLocked()
                        userPauseRequested -> {
                            mutableState.value = snapshotState(runId, userPaused = true)
                            GuiControlStatus.UserPaused
                        }
                        else -> null
                    }
                }
                status?.let(::notifyStatus)
            }
        }

        suspend fun <T> withActionSuspend(block: suspend (generation: Long) -> T): T {
            controller.awaitIfPaused()
            val queued = lock.withLock {
                checkOpen()
                if (owner !== this && !waiting.contains(this)) {
                    waiting.addLast(this)
                    owner != null || userPauseRequested || accessibilityInterventions.isNotEmpty() || waiting.first() !== this
                } else {
                    false
                }
            }
            if (queued) notifyStatus(GuiControlStatus.Waiting)
            var acquired = false
            var actionGeneration: Long? = null
            while (actionGeneration == null) {
                actionGeneration = lock.withLock {
                    checkOpen()
                    if (owner === this && !userPauseRequested && userActions == 0 && accessibilityInterventions.isEmpty()) {
                        activeActions++
                        generation
                    } else if (owner == null && !userPauseRequested && userActions == 0 && accessibilityInterventions.isEmpty() && waiting.peekFirst() === this) {
                        waiting.removeFirst()
                        owner = this
                        generation++
                        acquired = true
                        mutableState.value = snapshotState(runId)
                        activeActions++
                        generation
                    } else {
                        null
                    }
                }
                if (actionGeneration == null) delay(25L)
            }
            try {
                if (acquired) notifyStatus(GuiControlStatus.Acquired)
                if (controller.isCancelled) throw AgentRunCancelledException()
                return block(actionGeneration)
            } finally {
                val status = lock.withLock {
                    activeActions--
                    changed.signalAll()
                    when {
                        activeActions != 0 -> null
                        releaseRequested || closed -> releaseLocked()
                        userPauseRequested -> {
                            mutableState.value = snapshotState(runId, userPaused = true)
                            GuiControlStatus.UserPaused
                        }
                        else -> null
                    }
                }
                status?.let(::notifyStatus)
            }
        }

        /**
         * 系统设置恢复期间阻止所有 run 取得新 GUI action。独立于用户手动暂停，结束不会恢复它。
         * 在 action 外调用；先让已开始的原子动作结束，再展示恢复引导和请求恢复。
         */
        fun <T> withAccessibilityIntervention(timeoutMs: Long, block: () -> T): T {
            val token = Any()
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            val released = lock.withLock {
                checkOpen()
                accessibilityInterventions.add(token)
                generation++
                waiting.remove(this)
                val status = if (owner === this) {
                    releaseRequested = true
                    if (activeActions == 0) releaseLocked() else null
                } else null
                mutableState.value = snapshotState()
                changed.signalAll()
                status
            }
            try {
                released?.let(::notifyStatus)
                lock.withLock {
                    while ((owner?.activeActions ?: 0) > 0 || userActions > 0) {
                        checkOpen()
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0L) throw GuiInterventionTimeoutException()
                        changed.awaitNanos(remaining)
                    }
                    checkOpen()
                }
                return block()
            } finally {
                lock.withLock {
                    accessibilityInterventions.remove(token)
                    generation++
                    mutableState.value = snapshotState()
                    changed.signalAll()
                }
            }
        }

        fun release() {
            val status = lock.withLock {
                waiting.remove(this)
                if (owner !== this) return
                releaseRequested = true
                generation++
                if (activeActions == 0) releaseLocked() else null
            }
            status?.let(::notifyStatus)
        }

        override fun close() {
            val status = lock.withLock {
                if (closed) return
                closed = true
                cancellationBinding?.close()
                cancellationBinding = null
                waiting.remove(this)
                changed.signalAll()
                if (owner !== this) return
                generation++
                if (activeActions == 0) releaseLocked() else null
            }
            status?.let(::notifyStatus)
        }

        private fun checkOpen() {
            if (closed || controller.isCancelled) throw AgentRunCancelledException()
        }

        private fun releaseLocked(): GuiControlStatus? {
            if (owner !== this) return null
            owner = null
            releaseRequested = false
            mutableState.value = snapshotState(userPaused = userPauseRequested)
            changed.signalAll()
            return GuiControlStatus.Released
        }

        internal fun notifyStatus(status: GuiControlStatus) = onStatusChanged(status)
    }
}

internal class GuiInterventionTimeoutException : RuntimeException()
