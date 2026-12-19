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
fun CoroutineScope.launchClaimedRun(
    run: RuntimeRunHandle<*>,
    binding: AutoCloseable,
    execute: suspend () -> Unit,
): Boolean {
    val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        try {
            execute()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.error("Runtime execution failed: type=" + failure.safeLogType())
            run.session.cancel("执行意外中止，请核对运行记录")
        }
    }
    job.invokeOnCompletion { failure ->
        try {
            if (failure != null) {
                RunSessionApprovalGrants.clearRun(NexoRunMapper.canonicalRunId(run.runId).value)
                run.session.cancel("已停止")
            }
        } finally {
            binding.close()
        }
    }
    return job.start()
}
