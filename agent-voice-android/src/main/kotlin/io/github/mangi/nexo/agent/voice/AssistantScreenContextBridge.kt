package io.github.mangi.nexo.agent.voice

import android.content.Context
import android.graphics.Bitmap
import android.os.*
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.media.configuredAgentImageByteLimit
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AssistantScreenContextProjection
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.json.JSONObject

/**
 * Cross-process handoff bridge for assistant screen context (`:voice` -> main process).
 * Persists assist text + compressed WebP screenshot atomically into
 * `cacheDir/assistant-screen-context/<id>/meta.json` + `shot.webp` with 30s TTL,
 * cleanup on read/expiry, and [Messenger]/[ResultReceiver] completion signaling.
 */
object AssistantScreenContextBridge {
    const val TTL_MS = 30_000L; const val DEFAULT_WAIT_MS = 2_000L
    const val DIR_NAME = "assistant-screen-context"; const val META_FILE = "meta.json"; const val SHOT_FILE = "shot.webp"
    const val RESULT_READY = 1; const val RESULT_RELEASED = 2
    const val MSG_SUBSCRIBE_READY = 1; const val MSG_CONTEXT_READY = 2; const val MSG_CONTEXT_RELEASED = 3
    const val EXTRA_CONTEXT_ID = "assistant_screen_context_id"
    const val EXTRA_RESULT_RECEIVER = "assistant_screen_context_result_receiver"
    const val EXTRA_MESSENGER = "assistant_screen_context_messenger"
    private const val WEBP_QUALITY = 82; private const val POLL_INTERVAL_MS = 40L
    private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val localWaiters = ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableDeferred<Int>>>()

    data class Entry(
        val id: String, val text: String, val image: AgentToolProtocol.ModelImage?,
        val ready: Boolean, val createdAtMs: Long, val expiresAtMs: Long,
    )

    class ProducerChannel(val id: String, val looper: Looper = Looper.getMainLooper()) {
        private val lock = Any()
        private val receivers = mutableListOf<ResultReceiver>()
        private val messengers = mutableListOf<Messenger>()
        private var terminalCode: Int? = null

        private val handler = object : Handler(looper) {
            override fun handleMessage(msg: Message) {
                if (msg.what != MSG_SUBSCRIBE_READY) return
                val data = msg.data.apply { classLoader = ResultReceiver::class.java.classLoader }
                val receiver = if (Build.VERSION.SDK_INT >= 33) data.getParcelable(EXTRA_RESULT_RECEIVER, ResultReceiver::class.java)
                else @Suppress("DEPRECATION") data.getParcelable(EXTRA_RESULT_RECEIVER)
                val replyTo = msg.replyTo
                val immediate = synchronized(lock) {
                    terminalCode ?: run { receiver?.let(receivers::add); replyTo?.let(messengers::add); null }
                }
                if (immediate != null) dispatchSignal(immediate, receiver, replyTo)
            }
        }
        val messenger: Messenger = Messenger(handler)

        fun notifyReady() = complete(RESULT_READY)
        fun notifyReleased() = complete(RESULT_RELEASED)

        private fun complete(code: Int) {
            val targets = synchronized(lock) {
                if (terminalCode != null) return
                terminalCode = code
                (receivers.toList() to messengers.toList()).also { receivers.clear(); messengers.clear() }
            }
            targets.first.forEach { dispatchSignal(code, it, null) }
            targets.second.forEach { dispatchSignal(code, null, it) }
        }

        private fun dispatchSignal(code: Int, receiver: ResultReceiver?, replyTo: Messenger?) {
            val bundle = Bundle(1).apply { putString(EXTRA_CONTEXT_ID, id) }
            receiver?.let { runCatching { it.send(code, bundle) } }
            replyTo?.let { target ->
                val what = if (code == RESULT_READY) MSG_CONTEXT_READY else MSG_CONTEXT_RELEASED
                runCatching { target.send(Message.obtain(null, what).apply { data = bundle }) }
            }
        }
    }

    fun write(
        context: Context, id: String, text: String,
        screenshotBitmap: Bitmap? = null, screenshotWebpBytes: ByteArray? = null,
        screenshotWidth: Int? = screenshotBitmap?.width, screenshotHeight: Int? = screenshotBitmap?.height,
        ready: Boolean = true, completionReceiver: ResultReceiver? = null, completionMessenger: Messenger? = null,
        nowMs: Long = System.currentTimeMillis(), ttlMs: Long = TTL_MS,
    ): Boolean {
        if (!isValidId(id)) return false
        cleanupExpired(context, nowMs)
        val dir = entryDir(context, id)
        if (!dir.exists() && !dir.mkdirs()) return false
        val shotFile = File(dir, SHOT_FILE)
        val webpBytes = screenshotWebpBytes ?: screenshotBitmap?.let { encodeWebp(it) }
        var hasShot = shotFile.isFile && shotFile.length() > 0L
        var width = screenshotWidth?.takeIf { it > 0 }; var height = screenshotHeight?.takeIf { it > 0 }
        if (webpBytes != null && webpBytes.isNotEmpty()) {
            atomicWriteBytes(shotFile, webpBytes); hasShot = true
        } else if (hasShot && (width == null || height == null)) {
            peekMeta(File(dir, META_FILE))?.let { existing ->
                if (width == null) width = existing.optInt("screenshotWidth", 0).takeIf { it > 0 }
                if (height == null) height = existing.optInt("screenshotHeight", 0).takeIf { it > 0 }
            }
        }
        val meta = JSONObject().put("id", id).put("createdAtMs", nowMs).put("expiresAtMs", nowMs + ttlMs.coerceAtLeast(1L))
            .put("ready", ready).put("text", AssistantScreenContextProjection.bound(text)).put("hasScreenshot", hasShot)
            .put("screenshotMime", "image/webp").put("screenshotWidth", width ?: 0).put("screenshotHeight", height ?: 0)
        atomicWriteBytes(File(dir, META_FILE), meta.toString().toByteArray(Charsets.UTF_8))
        if (ready) signalComplete(id, RESULT_READY, completionReceiver, completionMessenger)
        return true
    }

    fun read(context: Context, id: String?, consume: Boolean = true, nowMs: Long = System.currentTimeMillis()): Entry? {
        if (!isValidId(id)) return null
        val safeId = id!!
        cleanupExpired(context, nowMs)
        val dir = entryDir(context, safeId)
        val meta = peekMeta(File(dir, META_FILE)) ?: return null
        val expiresAt = meta.optLong("expiresAtMs", 0L)
        if (meta.optString("id") != safeId || expiresAt <= 0L || nowMs >= expiresAt) {
            dir.deleteRecursively()
            return null
        }
        val image = if (meta.optBoolean("hasScreenshot", false)) {
            readBounded(File(dir, SHOT_FILE), configuredAgentImageByteLimit())?.let { bytes ->
                modelImageFromWebp(bytes, meta.optInt("screenshotWidth", 0).takeIf { it > 0 }, meta.optInt("screenshotHeight", 0).takeIf { it > 0 })
            }
        } else null
        return Entry(
            id = safeId, text = AssistantScreenContextProjection.bound(meta.optString("text", "")),
            image = image, ready = meta.optBoolean("ready", false),
            createdAtMs = meta.optLong("createdAtMs", 0L), expiresAtMs = expiresAt,
        ).also { if (consume) dir.deleteRecursively() }
    }

    suspend fun awaitAndConsume(
        context: Context, id: String?, producerMessenger: Messenger? = null,
        timeoutMs: Long = DEFAULT_WAIT_MS, nowMs: () -> Long = System::currentTimeMillis,
    ): Entry? {
        if (!isValidId(id)) return null
        val safeId = id!!
        val readyNow = withContext(Dispatchers.IO) { peekMeta(File(entryDir(context, safeId), META_FILE))?.optBoolean("ready", false) == true }
        if (readyNow) return withContext(Dispatchers.IO) { read(context, safeId, consume = true, nowMs = nowMs()) }
        val signal = CompletableDeferred<Int>()
        val list = localWaiters.computeIfAbsent(safeId) { CopyOnWriteArrayList() }.also { it.add(signal) }
        try {
            val subscribed = producerMessenger != null && runCatching {
                val receiver = object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) { signal.complete(resultCode) }
                }
                producerMessenger.send(Message.obtain(null, MSG_SUBSCRIBE_READY).apply {
                    data = Bundle(2).apply { putString(EXTRA_CONTEXT_ID, safeId); putParcelable(EXTRA_RESULT_RECEIVER, receiver) }
                })
                true
            }.getOrDefault(false)
            if (subscribed) withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) { signal.await() }
            else awaitFileOrSignal(context, safeId, signal, timeoutMs)
        } finally {
            list.remove(signal); if (list.isEmpty()) localWaiters.remove(safeId, list)
        }
        if (signal.isCompleted && signal.getCompleted() == RESULT_RELEASED) {
            withContext(Dispatchers.IO) { entryDir(context, safeId).deleteRecursively() }
            return null
        }
        return withContext(Dispatchers.IO) { read(context, safeId, consume = true, nowMs = nowMs()) }
    }

    fun release(context: Context, id: String?) {
        if (!isValidId(id)) return
        val safeId = id!!
        runCatching { entryDir(context, safeId).deleteRecursively() }
        signalComplete(safeId, RESULT_RELEASED, null, null)
    }

    fun cleanupExpired(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val children = baseDir(context).listFiles() ?: return 0
        var deleted = 0
        for (child in children) {
            val expired = if (!child.isDirectory) nowMs - child.lastModified() > TTL_MS
            else peekMeta(File(child, META_FILE))?.let { val exp = it.optLong("expiresAtMs", 0L); exp <= 0L || nowMs >= exp }
                ?: (nowMs - child.lastModified() > TTL_MS)
            if (expired && (if (child.isDirectory) child.deleteRecursively() else child.delete())) deleted++
        }
        return deleted
    }

    fun encodeWebp(bitmap: Bitmap, quality: Int = WEBP_QUALITY): ByteArray? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
        else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
        val out = ByteArrayOutputStream()
        return if (bitmap.compress(format, quality, out)) out.toByteArray().takeIf(ByteArray::isNotEmpty) else null
    }

    fun modelImageFromWebp(bytes: ByteArray, width: Int?, height: Int?): AgentToolProtocol.ModelImage? = runCatching {
        val base = AgentImageCodec.fromScreenBytes(bytes, source = "assistant_screen_context", mimeHint = "image/webp")
        base.copy(width = base.width ?: width?.takeIf { it > 0 }, height = base.height ?: height?.takeIf { it > 0 })
    }.onFailure { err -> AndroidAgentLogger.warn("助理桥接截图解码失败: type=${err.javaClass.simpleName}") }.getOrNull()

    fun baseDir(context: Context): File = File(context.cacheDir, DIR_NAME)
    fun entryDir(context: Context, id: String): File {
        require(isValidId(id))
        return File(baseDir(context), id)
    }

    private suspend fun awaitFileOrSignal(context: Context, id: String, signal: CompletableDeferred<Int>, timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            while (!signal.isCompleted) {
                if (withContext(Dispatchers.IO) { peekMeta(File(entryDir(context, id), META_FILE))?.optBoolean("ready", false) == true }) break
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun signalComplete(id: String, code: Int, receiver: ResultReceiver?, messenger: Messenger?) {
        localWaiters.remove(id)?.forEach { it.complete(code) }
        val bundle = Bundle(1).apply { putString(EXTRA_CONTEXT_ID, id) }
        receiver?.let { runCatching { it.send(code, bundle) } }
        messenger?.let { target ->
            val what = if (code == RESULT_READY) MSG_CONTEXT_READY else MSG_CONTEXT_RELEASED
            runCatching { target.send(Message.obtain(null, what).apply { data = bundle }) }
        }
    }

    private fun peekMeta(file: File): JSONObject? {
        // One UTF-16 unit can expand to six characters in a JSON escape.
        val bytes = readBounded(file, AssistantScreenContextProjection.MAX_CHARS * 6 + 2048) ?: return null
        return runCatching { JSONObject(bytes.decodeToString(throwOnInvalidSequence = true)) }.getOrNull()
    }

    private fun readBounded(file: File, maxBytes: Int): ByteArray? {
        if (!file.isFile || file.length() !in 1L..maxBytes.toLong()) return null
        return try {
            file.inputStream().use { input ->
                input.readNBytes(maxBytes).takeIf { it.isNotEmpty() && input.read() == -1 }
            }
        } catch (error: java.io.IOException) {
            AndroidAgentLogger.warn("Assistant context read failed: type=${error.javaClass.simpleName}")
            null
        }
    }

    private fun atomicWriteBytes(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeBytes(bytes)
            try { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            catch (_: UnsupportedOperationException) { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } finally { if (tmp.exists()) tmp.delete() }
    }

    private fun isValidId(id: String?): Boolean = !id.isNullOrBlank() && ID_PATTERN.matches(id)
}
