package io.github.mangi.nexo.agent.browser

import android.os.Handler
import android.os.Looper
import io.github.mangi.nexo.agent.accessibility.MainThreadCallGate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal fun <T> callOnBrowserMain(mainHandler: Handler, timeoutMs: Long, block: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val future = CompletableFuture<T>(); val gate = MainThreadCallGate()
    val action = Runnable {
        if (gate.tryStart()) {
            try { future.complete(block()) } catch (failure: Throwable) { future.completeExceptionally(failure) } finally { gate.finish() }
        }
    }
    if (!mainHandler.post(action)) throw BrowserSessionFailure("MAIN_THREAD_UNAVAILABLE", "浏览器主线程不可用")
    return try { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
    catch (_: TimeoutException) {
        if (gate.cancelIfPending()) { mainHandler.removeCallbacks(action); throw BrowserSessionFailure("MAIN_THREAD_TIMEOUT", "浏览器主线程等待超时，本次操作未执行", "timeout") }
        throw BrowserSessionFailure("MAIN_THREAD_OUTCOME_UNKNOWN", "浏览器操作已开始但未及时返回；请先重新观察页面，勿重复提交", "timeout")
    } catch (interrupted: InterruptedException) {
        if (gate.cancelIfPending()) mainHandler.removeCallbacks(action); Thread.currentThread().interrupt(); throw interrupted
    } catch (error: ExecutionException) { throw error.cause ?: error }
}
