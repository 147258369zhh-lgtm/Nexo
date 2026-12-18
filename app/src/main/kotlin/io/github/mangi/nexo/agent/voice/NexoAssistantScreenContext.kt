package io.github.mangi.nexo.agent.voice

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Messenger
import android.os.SystemClock
import android.service.voice.VoiceInteractionSession
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AssistantScreenContextProjection
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 一次助理唤醒的屏幕上下文采集器。
 * 提供 [appContext] 时通过 [AssistantScreenContextBridge] 原子落盘并提供跨进程就绪通知，
 * 即使主进程静态内存为空也可完整解析文本与 WebP 截图。
 */
internal class NexoAssistantScreenContext(
    showFlags: Int,
    private val foregroundApps: List<ComponentName>,
    appContext: Context? = null,
) {
    val id: String = UUID.randomUUID().toString()
    private val appContext: Context? = appContext?.applicationContext
    private val producerChannel: AssistantScreenContextBridge.ProducerChannel? =
        if (this.appContext != null) AssistantScreenContextBridge.ProducerChannel(id) else null
    val readyMessenger: Messenger? get() = producerChannel?.messenger

    private val capturedAt = System.currentTimeMillis()
    private val startedAt = SystemClock.elapsedRealtime()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ready = CompletableDeferred<Unit>()
    private val persistLock = Any()
    private val activities = mutableMapOf<Int, Pair<Boolean, String>>()
    private val receivedActivities = mutableSetOf<Int>()
    private var expectedActivities = 1
    private var pendingActivities = 0
    private var assistComplete = showFlags and VoiceInteractionSession.SHOW_WITH_ASSIST == 0
    private var screenshotComplete = showFlags and VoiceInteractionSession.SHOW_WITH_SCREENSHOT == 0
    private var screenshotReceived = false
    private var image: AgentToolProtocol.ModelImage? = null
    private var closed = false
    private var persistRevision = 0L
    private var lastPersistedRevision = 0L

    init {
        persistCurrentState(webpBytes = null, webpWidth = null, webpHeight = null)
    }

    fun acceptAssist(context: Context, state: VoiceInteractionSession.AssistState) {
        synchronized(this) {
            if (closed || state.index in receivedActivities) return
            if (receivedActivities.size >= MAX_ACTIVITIES && !state.isFocused) return
            receivedActivities += state.index
            expectedActivities = maxOf(expectedActivities, state.count.coerceIn(1, MAX_ACTIVITIES))
            pendingActivities++
        }
        scope.launch {
            val text = try {
                NexoAssistContentReader.read(context, state)
            } catch (exception: Exception) {
                AndroidAgentLogger.warn("助理应用上下文解析失败: type=${exception.javaClass.simpleName}")
                "应用内容读取失败"
            }
            val update = synchronized(this@NexoAssistantScreenContext) {
                if (closed) return@synchronized null
                activities[state.index] = state.isFocused to text
                pendingActivities--
                assistComplete = pendingActivities == 0 && receivedActivities.size >= expectedActivities
                capturePersistUpdateLocked()
            }
            if (update != null) commitPersistUpdate(update, webpBytes = null, webpWidth = null, webpHeight = null)
        }
    }

    fun acceptScreenshot(bitmap: Bitmap?) {
        synchronized(this) {
            if (closed || screenshotReceived) {
                bitmap?.recycle()
                return
            }
            screenshotReceived = true
        }
        val job = scope.launch {
            val width = bitmap?.takeUnless(Bitmap::isRecycled)?.width
            val height = bitmap?.takeUnless(Bitmap::isRecycled)?.height
            val webpBytes = try {
                if (appContext != null && bitmap != null) AssistantScreenContextBridge.encodeWebp(bitmap) else null
            } catch (exception: Exception) {
                AndroidAgentLogger.warn("助理截图 WebP 编码失败: type=${exception.javaClass.simpleName}")
                null
            }
            val capturedImage = try {
                when {
                    webpBytes != null -> AssistantScreenContextBridge.modelImageFromWebp(webpBytes, width, height)
                    bitmap != null -> AgentImageCodec.fromScreenContextBitmap(bitmap, source = "assistant_screen_context")
                    else -> null
                }
            } catch (exception: Exception) {
                AndroidAgentLogger.warn("助理截图编码失败: type=${exception.javaClass.simpleName}")
                null
            }
            val update = synchronized(this@NexoAssistantScreenContext) {
                if (closed) return@synchronized null
                image = capturedImage
                screenshotComplete = true
                capturePersistUpdateLocked()
            }
            if (update != null) commitPersistUpdate(update, webpBytes, width, height)
        }
        // 即使任务在执行前取消，也要释放系统回调交付的 Bitmap。
        job.invokeOnCompletion { if (bitmap != null && !bitmap.isRecycled) bitmap.recycle() }
    }

    suspend fun snapshot(): Snapshot {
        val remaining = (WAIT_MILLIS - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0)
        if (remaining > 0) withTimeoutOrNull(remaining) { ready.await() }
        return synchronized(this) {
            if (closed) return@synchronized Snapshot()
            Snapshot(buildBoundedTextLocked(), image)
        }
    }

    fun close() {
        synchronized(this) {
            closed = true
            image = null
            activities.clear()
            ready.complete(Unit)
        }
        synchronized(persistLock) {
            appContext?.let { AssistantScreenContextBridge.release(it, id) }
        }
        producerChannel?.notifyReleased()
        scope.cancel()
    }

    private data class PersistUpdate(val revision: Long, val text: String, val isReady: Boolean)

    private fun capturePersistUpdateLocked(): PersistUpdate {
        val rev = ++persistRevision
        return PersistUpdate(rev, buildBoundedTextLocked(), assistComplete && screenshotComplete)
    }

    private fun persistCurrentState(webpBytes: ByteArray?, webpWidth: Int?, webpHeight: Int?) {
        val update = synchronized(this) {
            if (closed) return
            capturePersistUpdateLocked()
        }
        commitPersistUpdate(update, webpBytes, webpWidth, webpHeight)
    }

    private fun commitPersistUpdate(update: PersistUpdate, webpBytes: ByteArray?, webpWidth: Int?, webpHeight: Int?) {
        val ctx = appContext
        if (ctx != null) {
            synchronized(persistLock) {
                if (closed || update.revision < lastPersistedRevision) return
                runCatching {
                    AssistantScreenContextBridge.write(
                        context = ctx,
                        id = id,
                        text = update.text,
                        screenshotWebpBytes = webpBytes,
                        screenshotWidth = webpWidth,
                        screenshotHeight = webpHeight,
                        ready = update.isReady,
                    )
                }.onFailure { err ->
                    AndroidAgentLogger.warn("助理屏幕上下文写入失败: type=${err.javaClass.simpleName}")
                }
                lastPersistedRevision = update.revision
            }
        }
        if (update.isReady) {
            ready.complete(Unit)
            producerChannel?.notifyReady()
        }
    }

    private fun buildBoundedTextLocked(): String {
        val text = buildString {
            appendLine("采集时间（Unix 毫秒）：$capturedAt；这是助理唤醒时的画面，不代表操作后的实时状态。")
            if (foregroundApps.isNotEmpty()) {
                appendLine("前台应用：" + foregroundApps.take(MAX_ACTIVITIES)
                    .joinToString { it.flattenToShortString().take(512) })
            }
            appendLine(if (image != null) "本次已附屏幕截图。" else "系统未提供可用截图。")
            if (activities.isEmpty()) appendLine("系统尚未提供应用内容。")
            activities.entries.sortedWith(compareByDescending<Map.Entry<Int, Pair<Boolean, String>>> { it.value.first }
                .thenBy { it.key }).take(MAX_ACTIVITIES).forEach { appendLine(it.value.second) }
        }
        return AssistantScreenContextProjection.bound(text)
    }

    data class Snapshot(val text: String = "", val image: AgentToolProtocol.ModelImage? = null)

    companion object {
        private const val MAX_ACTIVITIES = 4
        private const val WAIT_MILLIS = 2_000L
    }
}

/**
 * 兼容同进程内存缓存与跨进程 [AssistantScreenContextBridge] 文件 + IPC 传递：
 * 即使消费进程静态内存为空，也可通过 [snapshot] 解析持久化上下文。
 */
internal object NexoAssistantScreenContexts {
    private var current: NexoAssistantScreenContext? = null

    @Synchronized
    fun begin(
        flags: Int,
        foregroundApps: List<ComponentName>,
        context: Context? = null,
    ): NexoAssistantScreenContext {
        current?.close()
        return NexoAssistantScreenContext(flags, foregroundApps, context).also { current = it }
    }

    @Synchronized
    fun find(id: String?): NexoAssistantScreenContext? = current?.takeIf { it.id == id }

    suspend fun snapshot(
        context: Context,
        id: String?,
        producerMessenger: Messenger? = null,
    ): NexoAssistantScreenContext.Snapshot {
        if (id.isNullOrBlank()) return NexoAssistantScreenContext.Snapshot()
        find(id)?.let { inMemory ->
            val result = inMemory.snapshot()
            release(context, id)
            return result
        }
        val bridged = AssistantScreenContextBridge.awaitAndConsume(context, id, producerMessenger)
            ?: return NexoAssistantScreenContext.Snapshot()
        return NexoAssistantScreenContext.Snapshot(bridged.text, bridged.image)
    }

    @Synchronized
    fun release(id: String?) {
        if (current?.id != id) return
        current?.close()
        current = null
    }

    fun release(context: Context?, id: String?) {
        release(id)
        if (context != null && !id.isNullOrBlank()) {
            AssistantScreenContextBridge.release(context.applicationContext, id)
        }
    }
}
