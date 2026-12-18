package io.github.mangi.nexo.agent.model

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

class MnnRemoteSession private constructor(
    private val host: IMnnHost,
    val pid: Int,
    val processName: String,
    private val unbind: () -> Unit,
    private val onDisconnect: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val binder = host.asBinder()
    private val death = IBinder.DeathRecipient { onDisconnect() }
    @Volatile private var handle: Long = 0L
    val alive get() = !closed.get() && binder.isBinderAlive
    val hasHandle get() = handle != 0L

    init {
        try {
            binder.linkToDeath(death, 0)
        } catch (_: RemoteException) {
            onDisconnect()
        }
    }

    fun unavailableReason(): String? = host.unavailableReason().takeIf(String::isNotBlank)
    fun create(): Long {
        check(!closed.get() && handle == 0L)
        return host.create().also { check(it != 0L); handle = it }
    }
    fun openClProbe(): String = host.openClProbe()
    fun load(configPath: String, backend: String, threads: Int, contextWindow: Int, tempDir: String,
        useMmap: Boolean, cpus: IntArray, nice: Int, applyPolicy: Boolean): String =
        host.load(requireHandle(), configPath, backend, threads, contextWindow, tempDir, useMmap, cpus, nice, applyPolicy)
    fun generate(runId: String, requestDigest: String, roles: Array<ByteArray>, contents: Array<ByteArray>,
        floats: FloatArray, ints: IntArray, cpus: IntArray, piece: (ByteArray) -> Boolean): String {
        return GgufPromptParcel.encode(roles, contents).use { prompt ->
            val events = Events(piece)
            try {
                events.checked { host.generate(requireHandle(), runId, requestDigest, prompt, floats, ints, cpus, events) }
            } catch (failure: Throwable) {
                if (failure is DeadObjectException || !alive) onDisconnect()
                throw failure
            }
        }
    }
    fun cancel() { if (alive && hasHandle) runCatching { host.cancel(handle) } }
    fun clearCancel() { if (alive && hasHandle) host.clearCancel(handle) }
    fun reset() { if (alive && hasHandle) host.reset(handle) }
    fun unload() { if (alive && hasHandle) host.unload(handle) }
    private fun requireHandle(): Long = checkNotNull(handle.takeIf { it != 0L && !closed.get() }) { "MNN_HOST_HANDLE_INVALID" }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { binder.unlinkToDeath(death, 0) }
        val current = handle
        handle = 0L
        try {
            if (current != 0L && binder.isBinderAlive) {
                runCatching { host.destroy(current) }
            }
        } finally {
            runCatching { unbind() }
        }
    }

    private class Events(private val onPiece: (ByteArray) -> Boolean) : IMnnEvents.Stub() {
        private val failure = AtomicReference<Throwable?>()
        override fun piece(utf8: ByteArray): Boolean = try {
            failure.get() == null && onPiece(utf8)
        } catch (error: Throwable) {
            failure.compareAndSet(null, error)
            false
        }
        fun checked(call: () -> String): String = try { call() } finally { failure.get()?.let { throw it } }
    }

    companion object {
        suspend fun bind(context: Context, onDisconnect: () -> Unit): MnnRemoteSession {
            val app = context.applicationContext
            val ready = CompletableDeferred<IMnnHost>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) { ready.complete(IMnnHost.Stub.asInterface(binder)) }
                override fun onServiceDisconnected(name: ComponentName) { ready.completeExceptionally(DeadObjectException()); onDisconnect() }
                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName) { ready.completeExceptionally(IllegalStateException("MNN 引擎服务没有返回连接")) }
            }
            try {
                check(app.bindService(Intent(app, MnnHostService::class.java), connection, Context.BIND_AUTO_CREATE)) { "无法连接 MNN 引擎服务" }
                val host = withTimeoutOrNull(15_000) { ready.await() } ?: error("连接 MNN 引擎服务超时")
                val pid = host.pid()
                val processName = host.processName()
                check(pid > 0 && pid != Process.myPid() && processName == "${app.packageName}:mnn") {
                    "MNN_HOST_WRONG_PROCESS"
                }
                return MnnRemoteSession(host, pid, processName, { app.unbindService(connection) }, onDisconnect)
            } catch (error: Throwable) {
                runCatching { app.unbindService(connection) }
                throw error
            }
        }
    }
}
