package io.github.mangi.nexo.agent.model

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import androidx.annotation.VisibleForTesting
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

class GgufRemoteSession private constructor(
    val engine: IGgufEngine,
    val pid: Int,
    val processName: String,
    private val unbind: () -> Unit,
    private val onDisconnect: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val binder = engine.asBinder()
    private val death = IBinder.DeathRecipient { onDisconnect() }
    val alive get() = !closed.get() && binder.isBinderAlive

    init {
        try {
            binder.linkToDeath(death, 0)
        } catch (_: RemoteException) {
            onDisconnect()
        }
    }

    fun load(path: String, contextWindow: Int, threads: Int, gpuLayers: Int, progress: (Int) -> Boolean): String {
        val events = Events(onProgress = progress)
        return try {
            events.checked { engine.load(path, contextWindow, threads, gpuLayers, events) }
        } catch (failure: Throwable) {
            if (failure is DeadObjectException || !alive) onDisconnect()
            throw failure
        }
    }

    fun generate(
        roles: Array<ByteArray>, contents: Array<ByteArray>, floats: FloatArray, ints: IntArray,
        piece: (ByteArray) -> Boolean,
    ): String = GgufPromptParcel.encode(roles, contents).use { prompt ->
        val events = Events(onPiece = piece)
        try {
            events.checked { engine.generate(prompt, floats, ints, events) }
        } catch (failure: Throwable) {
            if (failure is DeadObjectException || !alive) onDisconnect()
            throw failure
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { binder.unlinkToDeath(death, 0) }
        try {
            if (binder.isBinderAlive) {
                runCatching { engine.release() }
            }
        } finally {
            runCatching { unbind() }
        }
    }

    private class Events(
        val onProgress: (Int) -> Boolean = { true },
        val onPiece: (ByteArray) -> Boolean = { true },
    ) : IGgufEvents.Stub() {
        private val failure = AtomicReference<Throwable?>()
        override fun progress(percent: Int) = deliver { onProgress(percent) }
        override fun piece(utf8: ByteArray) = deliver { onPiece(utf8) }
        private inline fun deliver(block: () -> Boolean): Boolean = try {
            failure.get() == null && block()
        } catch (error: Throwable) {
            failure.compareAndSet(null, error)
            false
        }
        fun checked(call: () -> String): String = try {
            call()
        } finally {
            failure.get()?.let { throw it }
        }
    }

    companion object {
        @VisibleForTesting
        fun validateHostProcess(
            pid: Int,
            resolvedProcessName: String?,
            expectedPackage: String,
            myPid: Int = Process.myPid(),
        ): String {
            val expected = "$expectedPackage:gguf"
            check(pid > 0 && pid != myPid && resolvedProcessName == expected) {
                "GGUF_HOST_WRONG_PROCESS"
            }
            return expected
        }

        private fun resolveRemoteProcessName(context: Context, pid: Int): String? {
            val myUid = Process.myUid()
            val fromAm = runCatching {
                context.getSystemService(ActivityManager::class.java)
                    ?.runningAppProcesses
                    ?.firstOrNull { it.pid == pid && it.uid == myUid }
                    ?.processName
            }.getOrNull()
            if (!fromAm.isNullOrBlank()) return fromAm
            return runCatching {
                File("/proc/$pid/cmdline").readBytes()
                    .takeWhile { it != 0.toByte() }
                    .toByteArray()
                    .toString(Charsets.UTF_8)
                    .trim()
                    .takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        suspend fun bind(context: Context, onDisconnect: () -> Unit): GgufRemoteSession {
            val app = context.applicationContext
            val ready = CompletableDeferred<IGgufHost>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    ready.complete(IGgufHost.Stub.asInterface(binder))
                }
                override fun onServiceDisconnected(name: ComponentName) {
                    ready.completeExceptionally(DeadObjectException())
                    onDisconnect()
                }
                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName) {
                    ready.completeExceptionally(IllegalStateException("GGUF 引擎服务没有返回连接"))
                }
            }
            try {
                check(app.bindService(Intent(app, GgufHostService::class.java), connection, Context.BIND_AUTO_CREATE)) {
                    "无法连接 GGUF 引擎服务"
                }
                val host = withTimeoutOrNull(15_000) { ready.await() } ?: error("连接 GGUF 引擎服务超时")
                val pid = host.pid()
                val processName = validateHostProcess(
                    pid = pid,
                    resolvedProcessName = resolveRemoteProcessName(app, pid),
                    expectedPackage = app.packageName,
                )
                return GgufRemoteSession(
                    engine = host.openSession(),
                    pid = pid,
                    processName = processName,
                    unbind = { app.unbindService(connection) },
                    onDisconnect = onDisconnect,
                )
            } catch (error: Throwable) {
                runCatching { app.unbindService(connection) }
                throw error
            }
        }
    }
}
