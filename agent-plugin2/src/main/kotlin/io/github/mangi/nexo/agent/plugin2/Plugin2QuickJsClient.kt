package io.github.mangi.nexo.agent.plugin2

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import io.github.zhh_lgtm.nexo.run.RunCancellationHandle
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/**
 * Binds to [Plugin2SandboxService] (`:plugin2_sandbox`, `isolatedProcess="true"`) so third-party
 * QuickJS plugins never run inside Nexo's UI process.
 */
class Plugin2QuickJsClient(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var binding: Binding? = null

    private inner class Binding : ServiceConnection {
        var ready = CompletableFuture<IBinder>()

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            synchronized(lock) {
                if (binding === this) ready.complete(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(lock) {
                if (binding !== this) return
                // Android keeps this binding and can deliver a replacement Binder.
                ready.completeExceptionally(IllegalStateException("PLUGIN2_SANDBOX_DISCONNECTED"))
                ready = CompletableFuture()
            }
        }

        override fun onBindingDied(name: ComponentName) = retire(IllegalStateException("PLUGIN2_SANDBOX_DEAD"))
        override fun onNullBinding(name: ComponentName) = retire(IllegalStateException("PLUGIN2_SANDBOX_DEAD"))

        fun retire(cause: Exception) {
            synchronized(lock) {
                if (binding !== this) return
                binding = null
                ready.completeExceptionally(cause)
                try {
                    appContext.unbindService(this)
                } catch (_: IllegalArgumentException) {
                    // A rejected bind may not have registered the connection.
                }
            }
        }
    }

    fun invoke(
        code: String,
        handler: String,
        args: JSONObject,
        preferences: JSONObject,
        timeoutMs: Long = RuntimeLimitsProvider.current().pluginBackendTimeoutSeconds.toLong() * 1_000L,
        memoryBytes: Long = RuntimeLimitsProvider.current().quickJsMaxMemoryMb.toLong() * 1024L * 1024L,
        hostHandler: (String, JSONObject) -> JSONObject,
    ): JSONObject {
        val owner = RunExecutionScope.current()
        return runWithReentrancyGateSync(GATE) {
            invokeSandbox(code, handler, args, preferences, timeoutMs, memoryBytes, owner, hostHandler)
        }
    }

    suspend fun invokeSuspend(
        code: String,
        handler: String,
        args: JSONObject,
        preferences: JSONObject,
        timeoutMs: Long = RuntimeLimitsProvider.current().pluginBackendTimeoutSeconds.toLong() * 1_000L,
        memoryBytes: Long = RuntimeLimitsProvider.current().quickJsMaxMemoryMb.toLong() * 1024L * 1024L,
        hostHandler: suspend (String, JSONObject) -> JSONObject,
    ): JSONObject = coroutineScope {
        val owner = RunExecutionScope.current()
        val scope = this
        runWithReentrancyGateSuspend(GATE, owner) {
            val depth = requireNotNull(currentCoroutineContext()[QuickJsReentrancyContext])
            val callbackContext = if (owner != null) owner + depth else depth
            invokeSandbox(code, handler, args, preferences, timeoutMs, memoryBytes, owner) { method, params ->
                dispatchHostCallbackSuspend(
                    scope = scope,
                    context = callbackContext,
                    timeoutMs = timeoutMs,
                    owner = owner,
                    hostHandler = hostHandler,
                    method = method,
                    params = params,
                )
            }
        }
    }

    private fun invokeSandbox(
        code: String,
        handler: String,
        args: JSONObject,
        preferences: JSONObject,
        timeoutMs: Long,
        memoryBytes: Long,
        owner: RunExecutionScope?,
        hostHandler: (String, JSONObject) -> JSONObject,
    ): JSONObject {
        val tmpPayload = File.createTempFile("p2_qjs_", ".json", appContext.cacheDir)
        try {
            val payload = JSONObject()
                .put("code", code)
                .put("handler", handler)
                .put("args", args)
                .put("check_access", owner != null)
                .put("preferences", preferences)
            tmpPayload.writeText(payload.toString(), Charsets.UTF_8)

            val service = connect()
            val sandboxUid = querySandboxUid(service)
            require(sandboxUid != Process.myUid()) { "PLUGIN2_ISOLATION_REQUIRED" }

            val escalatedFailure = AtomicReference<Throwable?>(null)
            val callback = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code != Plugin2SandboxService.HOST_INVOKE) return super.onTransact(code, data, reply, flags)
                    data.enforceInterface(Plugin2SandboxService.HOST_DESCRIPTOR)
                    require(getCallingUid() == sandboxUid) { "PLUGIN2_HOST_CALLER_INVALID" }
                    val method = requireNotNull(data.readString())
                    val params = JSONObject(requireNotNull(data.readString()))
                    val res = try {
                        executeHostCallback(
                            method = method,
                            params = params,
                            owner = owner,
                            escalatedFailure = escalatedFailure,
                            onAbort = { cancelSandboxTransaction(service, this) },
                            hostHandler = hostHandler,
                        )
                    } catch (suspended: RunSuspendedForApprovalException) {
                        JSONObject()
                            .put("ok", false)
                            .put("code", "WAITING_FOR_APPROVAL")
                            .put("error", suspended.message ?: "WAITING_FOR_APPROVAL")
                    } catch (cancelled: CancellationException) {
                        JSONObject()
                            .put("ok", false)
                            .put("code", "PLUGIN2_CANCELLED")
                            .put("error", cancelled.message ?: "PLUGIN2_CANCELLED")
                    } catch (cancelled: Exception) {
                        if (cancelled !is RunStopSignal) throw cancelled
                        JSONObject()
                            .put("ok", false)
                            .put("code", "PLUGIN2_CANCELLED")
                            .put("error", cancelled.message ?: "PLUGIN2_CANCELLED")
                    }
                    reply?.writeNoException()
                    reply?.writeString(res.toString())
                    return true
                }
            }

            val input = Parcel.obtain()
            val output = Parcel.obtain()
            var restriction: AutoCloseable? = null
            var runCancellation: AutoCloseable? = null
            try {
                restriction = owner?.onDeviceProcessingRequired { cancelSandboxTransaction(service, callback) }
                runCancellation = owner?.registerCancel { cancelSandboxTransaction(service, callback) }
                owner.checkQuickJsAccess()
                ParcelFileDescriptor.open(tmpPayload, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    input.writeInterfaceToken(Plugin2SandboxService.DESCRIPTOR)
                    input.writeTypedObject(pfd, 0)
                    input.writeStrongBinder(callback)
                    input.writeLong(timeoutMs)
                    input.writeLong(memoryBytes)
                    owner.checkQuickJsAccess()
                    val receipt = try {
                        if (service.transact(Plugin2SandboxService.INVOKE, input, output, 0)) {
                            output.readException()
                            JSONObject(requireNotNull(output.readString()))
                        } else null
                    } catch (failure: Exception) {
                        escalatedFailure.get()?.let { throw it }
                        owner.checkQuickJsAccess()
                        if (failure is CancellationException || failure is RunStopSignal ||
                            failure is RunSuspendedForApprovalException
                        ) throw failure
                        throw Plugin2CallUnconfirmed(failure)
                    }
                    escalatedFailure.get()?.let { throw it }
                    owner.checkQuickJsAccess()
                    return checkNotNull(receipt) { "PLUGIN2_SANDBOX_TRANSACT_FAILED" }
                }
            } finally {
                runCancellation?.close()
                restriction?.close()
                input.recycle()
                output.recycle()
            }
        } finally {
            if (!tmpPayload.delete() && tmpPayload.exists()) AndroidAgentLogger.warn("QuickJS temporary payload cleanup failed")
        }
    }

    private fun cancelSandboxTransaction(service: IBinder, callback: Binder) {
        val cancel = Parcel.obtain()
        try {
            cancel.writeInterfaceToken(Plugin2SandboxService.DESCRIPTOR)
            cancel.writeStrongBinder(callback)
            try {
                if (!service.transact(Plugin2SandboxService.CANCEL, cancel, null, IBinder.FLAG_ONEWAY)) {
                    AndroidAgentLogger.warn("QuickJS cancellation transaction rejected")
                }
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("QuickJS cancellation failed: " + failure.javaClass.simpleName)
            }
        } finally {
            cancel.recycle()
        }
    }

    internal fun connect(timeoutMs: Long = 10_000L): IBinder {
        val (attempt, future) = synchronized(lock) {
            val current = binding
            current?.ready?.getNow(null)?.let { service ->
                if (service.isBinderAlive) return service
                current.retire(IllegalStateException("PLUGIN2_SANDBOX_DISCONNECTED"))
            }
            val attempt = binding ?: startBinding()
            attempt to attempt.ready
        }
        val service = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            synchronized(lock) {
                if (attempt.ready === future && !future.isDone) attempt.retire(timeout)
            }
            throw timeout
        }
        synchronized(lock) {
            check(binding === attempt && attempt.ready === future && service.isBinderAlive) {
                "PLUGIN2_SANDBOX_DISCONNECTED"
            }
            return service
        }
    }

    private fun startBinding(): Binding {
        val attempt = Binding()
        binding = attempt
        try {
            val accepted = appContext.bindIsolatedService(
                Intent(appContext, Plugin2SandboxService::class.java),
                Context.BIND_AUTO_CREATE,
                "p2_${UUID.randomUUID().toString().replace('-', '_')}",
                appContext.mainExecutor,
                attempt,
            )
            check(accepted) { "PLUGIN2_SANDBOX_BIND_FAILED" }
        } catch (failure: RuntimeException) {
            attempt.retire(failure)
            throw failure
        }
        return attempt
    }

    private fun querySandboxUid(service: IBinder): Int {
        val input = Parcel.obtain()
        val output = Parcel.obtain()
        return try {
            input.writeInterfaceToken(Plugin2SandboxService.DESCRIPTOR)
            check(service.transact(Plugin2SandboxService.HELLO, input, output, 0))
            output.readException()
            output.readInt()
        } finally {
            input.recycle()
            output.recycle()
        }
    }

    companion object {
        private val GATE = Semaphore(2)

        suspend fun acquireGateSuspend(gate: Semaphore, owner: RunCancellationHandle? = null) {
            val invocation = RunExecutionScope.current()
            while (true) {
                currentCoroutineContext().ensureActive()
                invocation.checkQuickJsAccess()
                owner?.throwIfCancelled()
                if (gate.tryAcquire(100L, TimeUnit.MILLISECONDS)) return
            }
        }
    }
}
