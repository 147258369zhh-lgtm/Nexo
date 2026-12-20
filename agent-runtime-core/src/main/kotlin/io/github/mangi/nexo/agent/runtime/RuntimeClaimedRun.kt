package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A claimed run needs terminal cleanup even if service shutdown prevents its coroutine from starting. */
@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
fun CoroutineScope.launchClaimedRun(
    run: RuntimeRunHandle<*>,
    binding: AutoCloseable,
    execute: suspend () -> Unit,
): Boolean {
    val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        var cancelled = false
        try {
            execute()
        } catch (failure: CancellationException) {
            cancelled = true
            throw failure
        } catch (failure: Exception) {
            if (failure is io.github.zhh_lgtm.nexo.run.RunStopSignal || failure is InterruptedException) {
                cancelled = true
                throw failure
            }
            AndroidAgentLogger.error("Runtime execution failed: type=" + failure.safeLogType())
        } finally {
            if (!run.session.isTerminal && !run.session.isCommitting) {
                if (cancelled || run.session.controller.isUserCancelled) {
                    run.session.cancel("已停止")
                } else {
                    run.session.fail("执行意外中止，请核对运行记录")
                }
            }
        }
    }
    val control = run.session.controller
    val cancellation = control.register {
        if (control.isUserCancelled) job.cancel(CancellationException("Run stopped"))
    }
    // Completion can wait for a synchronous transport. Stop its resources when cancellation starts.
    job.invokeOnCompletion(onCancelling = true) { cause ->
        if (cause is CancellationException) control.cancel()
    }
    job.invokeOnCompletion { failure ->
        try {
            if (failure != null) {
                RunSessionApprovalGrants.clearRun(NexoRunMapper.canonicalRunId(run.runId).value)
                run.session.cancel("已停止")
            }
        } finally {
            cancellation.close()
            binding.close()
        }
    }
    return job.start()
}
