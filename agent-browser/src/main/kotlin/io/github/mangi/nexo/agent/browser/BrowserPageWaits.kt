package io.github.mangi.nexo.agent.browser

import android.os.Handler
import android.webkit.WebView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal class BrowserPageWaits(
    private val mainHandler: Handler,
    private val interrupted: AtomicBoolean,
    private val isDataClearing: () -> Boolean,
    private val throwIfInterrupted: (BrowserTabState) -> Unit,
    private val ownsView: (WebView) -> Boolean,
) {
    fun waitForVisualState(tab: BrowserTabState, view: WebView) {
        throwIfInterrupted(tab)
        val epoch = tab.activeOperationEpoch
        val attached = callOnBrowserMain(mainHandler, JAVASCRIPT_TIMEOUT_MS) { view.isAttachedToWindow }
        val future = CompletableFuture<Unit>()
        mainHandler.post {
            if (tab.activeOperationEpoch != epoch || tab.interrupted.get() || interrupted.get()) {
                future.completeExceptionally(BrowserSessionFailure("CANCELLED", "操作已取消", "cancelled"))
            } else {
                try {
                    view.postVisualStateCallback(epoch, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) { future.complete(Unit) }
                    })
                } catch (error: Exception) {
                    future.completeExceptionally(error)
                }
            }
        }
        val timeoutMs = if (attached) JAVASCRIPT_TIMEOUT_MS else OFFSCREEN_VISUAL_TIMEOUT_MS
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try {
            while (true) {
                throwIfInterrupted(tab)
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) {
                    if (!attached) return
                    throw BrowserSessionFailure("RENDER_TIMEOUT", "网页渲染超时", "timeout")
                }
                try {
                    future.get(TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, 100L), TimeUnit.MILLISECONDS)
                    throwIfInterrupted(tab)
                    return
                } catch (_: TimeoutException) {
                    // Recheck the operation cancellation while waiting for WebView rendering.
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
            }
        } finally {
            future.cancel(false)
        }
    }

    fun waitForPostAction(tab: BrowserTabState) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(POST_ACTION_TIMEOUT_MS)
        val initial = tab.queue.revision
        if (!tab.isLoading) tab.queue.awaitChange(initial, 250L) { throwIfInterrupted(tab) }
        while (true) {
            val before = tab.queue.revision
            val left = deadline - System.nanoTime()
            if (!tab.isLoading || left <= 0L) break
            tab.queue.awaitChange(before, TimeUnit.NANOSECONDS.toMillis(left).coerceAtLeast(1L)) {
                throwIfInterrupted(tab)
            }
        }
        if (tab.isLoading) {
            tab.navigationGeneration.incrementAndGet(); mainHandler.post { runCatching { tab.webView?.stopLoading() } }
            throw BrowserSessionFailure("ACTION_TIMEOUT", "网页操作后的页面加载超时", "timeout")
        }
    }

    fun evaluateObject(tab: BrowserTabState, view: WebView, body: String): JSONObject {
        throwIfInterrupted(tab)
        val epoch = tab.activeOperationEpoch
        val future = CompletableFuture<String>()
        mainHandler.post {
            val owns = ownsView(view)
            if (isDataClearing() || !owns || interrupted.get() || tab.interrupted.get() || tab.activeOperationEpoch != epoch || epoch == 0L) {
                future.completeExceptionally(BrowserSessionFailure("CANCELLED", "操作已取消", "cancelled"))
            } else {
                runCatching {
                    view.evaluateJavascript(BrowserDomScripts.wrap(body)) { raw ->
                        if (!isDataClearing() && !interrupted.get() && !tab.interrupted.get() && tab.activeOperationEpoch == epoch) future.complete(raw ?: "null")
                        else future.completeExceptionally(BrowserSessionFailure("CANCELLED", "操作已取消", "cancelled"))
                    }
                }.onFailure(future::completeExceptionally)
            }
        }
        val raw = try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(JAVASCRIPT_TIMEOUT_MS)
            var value: String? = null
            while (value == null) {
                throwIfInterrupted(tab)
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) throw TimeoutException()
                try {
                    value = future.get(TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, 100L), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // Recheck cancellation while waiting for the WebView callback.
                }
            }
            value
        } catch (_: TimeoutException) {
            future.cancel(true)
            if (tab.activeOperationEpoch == epoch) { tab.interrupted.set(true); tab.activeOperationEpoch = 0L }
            mainHandler.post { runCatching { view.stopLoading() } }
            throw BrowserSessionFailure("SCRIPT_TIMEOUT", "网页响应超时", "timeout")
        } catch (error: ExecutionException) { throw error.cause ?: error }
        throwIfInterrupted(tab)
        return BrowserDomInspectScripts.decodeScriptEnvelope(raw)
            .getOrElse { throw BrowserSessionFailure("SCRIPT_FAILED", it.message ?: "网页元素操作失败") }
    }

    private companion object {
        const val JAVASCRIPT_TIMEOUT_MS = 8_000L
        const val OFFSCREEN_VISUAL_TIMEOUT_MS = 500L
        const val POST_ACTION_TIMEOUT_MS = 10_000L
    }
}
