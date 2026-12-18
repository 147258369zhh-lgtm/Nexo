package io.github.mangi.nexo.agent.model

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Main-process Binder binding for the private LiteRT service. SDK objects never leave the host. */
class LiteRtBoundHostClient private constructor(
    private val host: ILiteRtHost,
    val hostPid: Int,
    val hostProcessName: String,
    private val unbind: () -> Unit,
    private val onDisconnect: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val binder = host.asBinder()
    private val death = IBinder.DeathRecipient { onDisconnect() }
    val alive: Boolean get() = !closed.get() && binder.isBinderAlive

    init { binder.linkToDeath(death, 0) }

    fun bundleSupportsMtp(modelPath: String): Boolean = call { host.bundleSupportsMtp(modelPath) }

    fun openEngine(config: android.os.Bundle): LiteRtRemoteEngine {
        check(!closed.get())
        val response = call { host.openEngine(config) }
        return LiteRtRemoteEngine(this, response.requiredString("engineId"),
            response.getString("speculationMode").orEmpty())
    }

    fun createConversation(engineId: String, requestId: String, turns: JSONArray, config: android.os.Bundle): LiteRtRemoteConversation {
        check(!closed.get())
        val response = LiteRtHostPayload.encode(turns).use { memory -> call { host.createConversation(engineId, requestId, memory, config) } }
        return LiteRtRemoteConversation(this, response.requiredString("conversationId"),
            response.getBoolean("thinkingConfigFallback"), response.getString("speculationMode").orEmpty())
    }

    fun generate(
        conversationId: String,
        requestId: String,
        requestDigest: String,
        turn: JSONObject,
        config: android.os.Bundle,
        onDelta: (String) -> Boolean,
    ): android.os.Bundle {
        val events = Events(requestId, onDelta)
        try {
            return LiteRtHostPayload.encode(JSONArray().put(turn)).use { prompt ->
                call { host.generate(conversationId, requestId, requestDigest, prompt, config, events) }
            }
        } finally {
            events.throwIfFailed()
        }
    }

    fun cancel(requestId: String) {
        if (alive) runCatching { host.cancel(requestId) }.onFailure { onDisconnectIfDead(it) }
    }

    fun tokenCount(conversationId: String): Int = call { host.tokenCount(conversationId) }
    fun benchmark(conversationId: String): android.os.Bundle = call { host.benchmark(conversationId) }
    fun closeConversation(conversationId: String) { if (alive) runCatching { host.closeConversation(conversationId) }.onFailure { onDisconnectIfDead(it) } }
    fun closeEngine(engineId: String) { if (alive) runCatching { host.closeEngine(engineId) }.onFailure { onDisconnectIfDead(it) } }

    private inline fun <T> call(block: () -> T): T {
        check(alive) { "LITERT_HOST_UNAVAILABLE" }
        return try { block() } catch (failure: Throwable) {
            onDisconnectIfDead(failure)
            throw failure
        }
    }

    private fun onDisconnectIfDead(failure: Throwable) {
        if (failure is DeadObjectException || !binder.isBinderAlive) onDisconnect()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            binder.unlinkToDeath(death, 0)
            unbind()
        }
    }

    private class Events(private val requestId: String, private val onDelta: (String) -> Boolean) : ILiteRtEvents.Stub() {
        private val failure = AtomicReference<Throwable?>()
        override fun delta(requestId: String, text: String): Boolean {
            if (requestId != this.requestId || text.isEmpty() || failure.get() != null) return false
            return try { onDelta(text) } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                false
            }
        }
        fun throwIfFailed() { failure.get()?.let { throw it } }
    }

    companion object {
        suspend fun bind(context: Context, onDisconnect: () -> Unit): LiteRtBoundHostClient {
            val app = context.applicationContext
            val ready = CompletableDeferred<ILiteRtHost>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    ready.complete(ILiteRtHost.Stub.asInterface(service))
                }
                override fun onServiceDisconnected(name: ComponentName) { ready.completeExceptionally(DeadObjectException()); onDisconnect() }
                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName) { ready.completeExceptionally(IllegalStateException("LiteRT 宿主没有返回 Binder")) }
            }
            try {
                check(app.bindService(Intent(app, LiteRtHostService::class.java), connection, Context.BIND_AUTO_CREATE)) {
                    "无法绑定 LiteRT 宿主"
                }
                val host = withTimeoutOrNull(15_000) { ready.await() } ?: error("绑定 LiteRT 宿主超时")
                val pid = host.pid()
                val processName = host.processName()
                check(pid > 0 && pid != Process.myPid() && processName == "${app.packageName}:litert") {
                    "LITERT_HOST_WRONG_PROCESS"
                }
                return LiteRtBoundHostClient(host, pid, processName, { app.unbindService(connection) }, onDisconnect)
            } catch (failure: Throwable) {
                runCatching { app.unbindService(connection) }
                throw failure
            }
        }
    }
}

data class LiteRtRemoteBenchmark(
    val maxNumTokens: Int,
    val lastPrefillTokenCount: Int,
    val lastDecodeTokenCount: Int,
    val lastPrefillTokensPerSecond: Double,
    val lastDecodeTokensPerSecond: Double,
    val timeToFirstTokenInSecond: Double,
)

class LiteRtRemoteEngine internal constructor(
    private val owner: LiteRtBoundHostClient,
    private val id: String,
    val speculationMode: String,
) : AutoCloseable {
    val alive get() = owner.alive
    val hostPid get() = owner.hostPid
    val hostProcessName get() = owner.hostProcessName
    fun bundleSupportsMtp(modelPath: String) = owner.bundleSupportsMtp(modelPath)
    fun createConversation(requestId: String, initialTurns: JSONArray, config: android.os.Bundle) =
        owner.createConversation(id, requestId, initialTurns, config)
    override fun close() { owner.closeEngine(id); owner.close() }
    override fun toString() = "LiteRtRemoteEngine(id=$id)"
}

class LiteRtRemoteConversation internal constructor(
    private val owner: LiteRtBoundHostClient,
    private val id: String,
    val thinkingConfigFallback: Boolean,
    val speculationMode: String,
) : AutoCloseable {
    val alive get() = owner.alive
    val hostPid get() = owner.hostPid
    val hostProcessName get() = owner.hostProcessName
    fun generate(requestId: String, requestDigest: String, turn: JSONObject, config: android.os.Bundle, onDelta: (String) -> Boolean) =
        owner.generate(id, requestId, requestDigest, turn, config, onDelta)
    fun cancel(requestId: String) = owner.cancel(requestId)
    fun tokenCount() = owner.tokenCount(id)
    fun benchmark(): LiteRtRemoteBenchmark? {
        val bundle = owner.benchmark(id)
        if (!bundle.getBoolean("available")) return null
        return LiteRtRemoteBenchmark(
            maxNumTokens = bundle.getInt("maxNumTokens", 0),
            lastPrefillTokenCount = bundle.getInt("lastPrefillTokenCount", -1),
            lastDecodeTokenCount = bundle.getInt("lastDecodeTokenCount", -1),
            lastPrefillTokensPerSecond = bundle.getDouble("lastPrefillTokensPerSecond", Double.NaN),
            lastDecodeTokensPerSecond = bundle.getDouble("lastDecodeTokensPerSecond", Double.NaN),
            timeToFirstTokenInSecond = bundle.getDouble("timeToFirstTokenInSecond", Double.NaN),
        )
    }
    override fun close() = owner.closeConversation(id)
}

private fun android.os.Bundle.requiredString(key: String): String = getString(key)?.takeIf(String::isNotBlank)
    ?: error("LITERT_RESPONSE_${key}_MISSING")
