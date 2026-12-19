package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Carries QuickJS cross-plugin re-entrancy depth across both coroutine dispatcher hops and
 * synchronous ThreadLocal stacks so nested plugin->plugin calls (up to [MAX_DEPTH]) never
 * deadlock on [Plugin2QuickJsClient]'s top-level concurrency semaphore.
 */
internal class QuickJsReentrancyContext(
    val depth: Int,
) : AbstractCoroutineContextElement(Key), ThreadContextElement<Int> {
    override fun updateThreadContext(context: CoroutineContext): Int {
        val prev = threadDepth.get() ?: 0
        threadDepth.set(depth)
        return prev
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: Int) {
        if (oldState == 0) threadDepth.remove() else threadDepth.set(oldState)
    }

    companion object Key : CoroutineContext.Key<QuickJsReentrancyContext> {
        const val MAX_DEPTH: Int = 4
        private val threadDepth = ThreadLocal<Int>()

        fun currentThreadDepth(): Int = threadDepth.get() ?: 0

        fun <T> withThreadDepth(nextDepth: Int, block: () -> T): T {
            val prev = currentThreadDepth()
            threadDepth.set(nextDepth)
            return try {
                block()
            } finally {
                if (prev == 0) threadDepth.remove() else threadDepth.set(prev)
            }
        }
    }
}

internal fun <T> runWithReentrancyGateSync(gate: Semaphore, block: () -> T): T {
    val depth = nextQuickJsDepth(QuickJsReentrancyContext.currentThreadDepth())
    val owner = RunExecutionScope.current()
    if (depth == 1) {
        do {
            owner.checkQuickJsAccess()
        } while (!gate.tryAcquire(100L, TimeUnit.MILLISECONDS))
    }
    return try {
        owner.checkQuickJsAccess()
        QuickJsReentrancyContext.withThreadDepth(depth, block)
    } finally {
        if (depth == 1) gate.release()
    }
}

internal suspend fun <T> runWithReentrancyGateSuspend(
    gate: Semaphore,
    owner: RunExecutionScope? = RunExecutionScope.current(),
    block: suspend () -> T,
): T {
    val depth = nextQuickJsDepth(
        maxOf(
            currentCoroutineContext()[QuickJsReentrancyContext]?.depth ?: 0,
            QuickJsReentrancyContext.currentThreadDepth(),
        ),
    )
    val context = Dispatchers.IO + QuickJsReentrancyContext(depth)
    return withContext(if (owner != null) context + owner else context) {
        if (depth == 1) Plugin2QuickJsClient.acquireGateSuspend(gate)
        try {
            currentCoroutineContext().ensureActive()
            owner.checkQuickJsAccess()
            block()
        } finally {
            if (depth == 1) gate.release()
        }
    }
}

private fun nextQuickJsDepth(current: Int): Int {
    if (current >= QuickJsReentrancyContext.MAX_DEPTH) {
        throw Plugin2InvocationDenied(
            "插件跨调用嵌套层级超过上限（${QuickJsReentrancyContext.MAX_DEPTH}）",
            "PLUGIN2_MAX_REENTRANCY_DEPTH",
        )
    }
    return current + 1
}
