package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.json.JSONObject

/** The Binder thread has no host coroutine context. Check the captured invocation on both sides. */
internal fun RunExecutionScope?.checkQuickJsAccess() {
    if (this == null) return
    withSyncScope {
        throwIfStopped()
        check(!isOnDeviceOnly) { "PLUGIN2_ON_DEVICE_ONLY" }
    }
}

internal fun executeHostCallback(
    method: String,
    params: JSONObject,
    owner: RunExecutionScope?,
    escalatedFailure: AtomicReference<Throwable?>? = null,
    onAbort: () -> Unit = {},
    hostHandler: (String, JSONObject) -> JSONObject,
): JSONObject = try {
    owner.checkQuickJsAccess()
    if (method == Plugin2SandboxService.CHECK_ACCESS) JSONObject().put("ok", true)
    else hostHandler(method, params).also { owner.checkQuickJsAccess() }
} catch (failure: Exception) {
    if (failure is RunSuspendedForApprovalException || failure is CancellationException || failure is RunStopSignal) {
        escalatedFailure?.compareAndSet(null, failure)
        onAbort()
        throw failure
    }
    JSONObject()
        .put("ok", false)
        .put("error", failure.message ?: "HOST_ERROR")
        .put("code", (failure as? Plugin2InvocationDenied)?.code ?: "PLUGIN2_HOST_ERROR")
}

internal fun dispatchHostCallbackSuspend(
    scope: CoroutineScope,
    context: CoroutineContext,
    timeoutMs: Long,
    owner: RunExecutionScope?,
    hostHandler: suspend (String, JSONObject) -> JSONObject,
    method: String,
    params: JSONObject,
): JSONObject {
    val future = CompletableFuture<JSONObject>()
    val job = scope.launch(context, start = CoroutineStart.LAZY) {
        try {
            owner.checkQuickJsAccess()
            future.complete(hostHandler(method, params))
        } catch (failure: Throwable) {
            future.completeExceptionally(failure)
        }
    }
    // A child cancelled before dispatch never enters its body. Wake the waiting Binder thread too.
    job.invokeOnCompletion { cause ->
        if (cause != null) future.completeExceptionally(cause)
    }
    var binding: AutoCloseable? = null
    return try {
        binding = owner?.withSyncScope {
            owner.registerCancel {
                future.completeExceptionally(AgentRunCancelledException())
                job.cancel(CancellationException("QuickJS host callback cancelled"))
            }
        }
        job.start()
        future.get(timeoutMs.coerceIn(1_000L, 120_000L), TimeUnit.MILLISECONDS)
    } catch (exec: ExecutionException) {
        throw (exec.cause ?: exec)
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw CancellationException("QuickJS host callback interrupted").also { it.initCause(interrupted) }
    } catch (timeout: TimeoutException) {
        throw Plugin2InvocationDenied("插件宿主回调超时", "PLUGIN2_HOST_TIMEOUT")
    } finally {
        if (!future.isDone) job.cancel()
        binding?.close()
    }
}
