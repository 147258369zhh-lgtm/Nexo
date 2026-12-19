package io.github.mangi.nexo.agent.model

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import androidx.annotation.VisibleForTesting
import com.google.ai.edge.litertlm.Backend
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

class EmbeddingRemoteEngine internal constructor(
    private val host: IEmbeddingHost,
    val hostPid: Int,
    val hostProcessName: String,
    private val unbind: () -> Unit,
    private val onDisconnect: () -> Unit,
    private val requestLedger: EmbeddingRequestLedger,
    private val modelId: String,
    private val modelSha256: String,
    private val modelPath: String,
    private val cachePath: String,
    private val backendName: String,
    private val cpuThreads: Int,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val binder = host.asBinder()
    private val death = IBinder.DeathRecipient { onDisconnect() }
    val alive get() = !closed.get() && binder.isBinderAlive
    @Volatile var modelDimension: Int? = null
        private set

    init {
        try {
            binder.linkToDeath(death, 0)
        } catch (_: RemoteException) {
            onDisconnect()
        }
    }

    fun initialize() {
        check(!closed.get())
        modelDimension = try {
            host.initialize(modelPath, cachePath, backendName, cpuThreads).takeIf { it > 0 }
        } catch (failure: Throwable) {
            if (!alive || failure is DeadObjectException) onDisconnect()
            throw failure
        }
    }

    fun compute(text: String, requestId: String = UUID.randomUUID().toString()): FloatArray {
        val request = EmbeddingRequest(
            requestId = requestId,
            modelId = modelId, modelSha256 = modelSha256, modelPath = modelPath,
            cachePath = cachePath, backend = backendName, cpuThreads = cpuThreads, inputText = text,
        )
        check(requestLedger.admit(request) == EmbeddingRequestAdmission.NEW) { "EMBEDDING_REQUEST_NO_REPLAY" }
        return try {
            val result = host.compute(
                request.requestId, request.digest(), request.modelId, request.modelSha256,
                request.modelPath, request.cachePath, request.backend, request.cpuThreads, text,
            )
            synchronized(this) {
                validateEmbeddingResult(result, modelDimension)
                modelDimension = result.size
            }
            requestLedger.finish(request.requestId, EmbeddingRequestOutcome.SUCCESS)
            result
        } catch (failure: Throwable) {
            val dead = !alive || failure is DeadObjectException
            requestLedger.finish(request.requestId, if (dead) EmbeddingRequestOutcome.UNKNOWN else EmbeddingRequestOutcome.FAILED)
            if (dead) onDisconnect()
            throw failure
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { binder.unlinkToDeath(death, 0) }
        try {
            if (binder.isBinderAlive) {
                try {
                    host.closeEngine()
                } catch (_: DeadObjectException) {
                    // Host process already exited; continue to unbindService so Android does not respawn a zombie.
                } catch (_: RemoteException) {
                    // Ignore remote teardown failure so subsequent reloads are never aborted.
                }
            }
        } finally {
            runCatching { unbind() }
        }
    }

    companion object {
        @VisibleForTesting
        fun validateHostProcess(
            pid: Int,
            processName: String,
            expectedPackage: String,
            myPid: Int = Process.myPid(),
        ) {
            check(pid > 0 && pid != myPid && processName == "$expectedPackage:embedding") {
                "EMBEDDING_HOST_WRONG_PROCESS"
            }
        }

        suspend fun bind(
            context: Context,
            recordId: String,
            sha256: String,
            modelPath: String,
            cachePath: String,
            backend: Backend,
            onDisconnect: () -> Unit,
            ledger: EmbeddingRequestLedger,
        ): EmbeddingRemoteEngine {
            val app = context.applicationContext
            val ready = CompletableDeferred<IEmbeddingHost>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) { ready.complete(IEmbeddingHost.Stub.asInterface(binder)) }
                override fun onServiceDisconnected(name: ComponentName) { ready.completeExceptionally(DeadObjectException()); onDisconnect() }
                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName) { ready.completeExceptionally(IllegalStateException("向量引擎服务没有返回连接")) }
            }
            try {
                check(app.bindService(Intent(app, EmbeddingHostService::class.java), connection, Context.BIND_AUTO_CREATE)) {
                    "无法连接向量引擎服务"
                }
                val host = withTimeoutOrNull(15_000) { ready.await() } ?: error("连接向量引擎服务超时")
                val pid = host.pid()
                val processName = host.processName()
                validateHostProcess(pid, processName, app.packageName)
                val name = when (backend) { is Backend.CPU -> "CPU"; is Backend.GPU -> "GPU"; is Backend.NPU -> "NPU"; else -> error("EMBEDDING_BACKEND_INVALID") }
                val threads = (backend as? Backend.CPU)?.threadCount ?: 1
                return EmbeddingRemoteEngine(
                    host, pid, processName, { app.unbindService(connection) }, onDisconnect, ledger,
                    recordId, sha256, modelPath, cachePath, name, threads,
                )
            } catch (failure: Throwable) {
                runCatching { app.unbindService(connection) }
                throw failure
            }
        }
    }
}

internal fun validateEmbeddingResult(
    values: FloatArray,
    dimension: Int?,
    invalidMessage: String = "EMBEDDING_RESULT_INVALID",
) {
    check(values.size in 1..65_536 && values.all(Float::isFinite)) { invalidMessage }
    check(dimension == null || dimension == values.size) { "EMBEDDING_DIMENSION_MISMATCH" }
}
