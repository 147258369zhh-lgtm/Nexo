package io.github.mangi.nexo.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.net.Uri
import android.os.IBinder
import android.os.Parcel
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.core.AgentLogger
import java.io.File
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.json.JSONTokener

/** The host binds each callback to the run active on the calling thread. */
interface AccessibilityExecutionObserver {
    fun throwIfStopped()
    fun isStopSignal(failure: Throwable): Boolean
    fun requestStarted()
    fun serviceEntered()
    fun replyReceived()
}

fun interface AccessibilityGuardFactory {
    fun create(
        expectedLease: VirtualDisplayLease?,
        verifyLeaseInProcess: Boolean,
        manualTarget: VirtualDisplayGestureTarget?,
    ): AccessibilityDispatchGuard
}

/** Process-local service lookup and the synchronous Binder fallback share the same display guards. */
class AccessibilityConnection(
    serviceClass: Class<out AccessibilityService>,
    private val currentService: () -> AccessibilityServiceEngine?,
    private val execution: AccessibilityExecutionObserver,
    private val guardFor: AccessibilityGuardFactory,
    private val screenshotCache: () -> File,
    logger: AgentLogger,
) {
    companion object {
        const val METHOD_GET_BINDER = "get_binder"
        const val KEY_BINDER = "binder"
        const val DESCRIPTOR = "io.github.mangi.nexo.agent.accessibility.Bridge"
        const val TRANSACT_CALL = IBinder.FIRST_CALL_TRANSACTION
    }

    val health = AccessibilityConnectionHealth(
        monitor = AccessibilityHealthMonitor(serviceClass, ::stateUri),
        available = ::isAvailable,
        connectedLocally = { currentService() != null },
        remoteHistory = ::healthHistory,
        logger = logger,
    )

    @Volatile
    private var hostContext: Context? = null

    @Volatile
    private var cachedBinder: IBinder? = null

    private val lock = Any()

    fun authority(context: Context): String = "${context.packageName}.accessibility.bridge"

    private fun bridgeUri(context: Context): Uri = Uri.parse("content://${authority(context)}")

    // Fixed notification URI shared across processes for ContentObserver registration.
    val STATE_URI: Uri = Uri.parse("content://io.github.zhh_lgtm.nexo.accessibility.bridge/state/changed")

    fun stateUri(context: Context): Uri = Uri.parse("content://${authority(context)}/state/changed")

    fun initHostContext(context: Context) {
        hostContext = context.applicationContext
    }

    fun isAvailable(context: Context? = hostContext): Boolean {
        if (currentService() != null) return true
        val ctx = context?.applicationContext ?: hostContext ?: return false
        if (health.configured(ctx) == false) return false
        val reply = transactRaw(ctx, JSONObject().put("op", "ping"))?.reply ?: return false
        return reply.optBoolean("available", false)
    }

    fun client(context: Context? = hostContext): AgentAccessibilityClient? {
        currentService()?.let { return LocalAccessibilityClient(it, execution) }
        val ctx = context?.applicationContext ?: hostContext ?: return null
        if (!isAvailable(ctx)) return null
        return remoteClient(ctx)
    }

    fun remoteClient(context: Context): AgentAccessibilityClient =
        RemoteAccessibilityClient(context, this, guardFor, screenshotCache)

    fun healthHistory(context: Context? = hostContext): AccessibilityConnectionHistory? {
        if (currentService() != null) return health.history.value
        val ctx = context?.applicationContext ?: hostContext ?: return null
        if (health.configured(ctx) == false) return null
        val reply = transactRaw(ctx, JSONObject().put("op", "health_history"))?.reply ?: return null
        val obj = reply.optJSONObject("history") ?: return null
        return AgentAccessibilityBridgeCodec.decodeHistory(obj)
    }

    fun clearCachedBinder() {
        synchronized(lock) { cachedBinder = null }
    }

    // Only a null attempt proves no transaction was issued. Never infer that from a remote error.
    internal class Attempt(val reply: JSONObject?) {
        fun actionResult(): JSONObject? = reply?.takeIf { it.opt("ok") == true && !it.has("error") }?.optJSONObject("result")
    }

    internal fun transact(context: Context, payload: JSONObject, action: Boolean = false): Attempt? =
        transactRaw(context, payload, observeDeviceExecution = true, action = action)

    private fun checkActionActive() {
        execution.throwIfStopped()
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun transactRaw(
        context: Context,
        payload: JSONObject,
        observeDeviceExecution: Boolean = false,
        action: Boolean = false,
    ): Attempt? {
        if (action) checkActionActive()
        val binder = resolveBinder(context)
        if (action) checkActionActive()
        binder ?: return null
        val input = Parcel.obtain()
        val output = Parcel.obtain()
        try {
            input.writeInterfaceToken(DESCRIPTOR)
            input.writeString(payload.toString())
            if (observeDeviceExecution) {
                execution.requestStarted()
            }
            // A run may have stopped during binder lookup, marshalling or tracing.
            if (action) checkActionActive()
            return Attempt(send(binder, input, output, observeDeviceExecution))
        } finally {
            input.recycle()
            output.recycle()
        }
    }

    private fun send(binder: IBinder, input: Parcel, output: Parcel, observeDeviceExecution: Boolean): JSONObject? {
        return try {
            if (!binder.transact(TRANSACT_CALL, input, output, 0)) {
                clearCachedBinder()
                return null
            }
            output.readException()
            val raw = output.readString() ?: return null
            val parser = JSONTokener(raw)
            val result = parser.nextValue() as? JSONObject ?: return null
            if (parser.nextClean() != '\u0000') return null
            if (observeDeviceExecution) {
                execution.replyReceived()
            }
            result
        } catch (failure: Exception) {
            if (execution.isStopSignal(failure) || failure is CancellationException || failure is InterruptedException) throw failure
            clearCachedBinder()
            null
        }
    }

    private fun resolveBinder(context: Context): IBinder? {
        synchronized(lock) {
            cachedBinder?.takeIf { it.isBinderAlive }?.let { return it }
        }
        val bundle = runCatching {
            context.contentResolver.call(bridgeUri(context), METHOD_GET_BINDER, null, null)
        }.getOrElse { failure ->
            if (execution.isStopSignal(failure) || failure is CancellationException || failure is InterruptedException || failure is Error) throw failure
            return null
        } ?: return null
        val binder = bundle.getBinder(KEY_BINDER) ?: return null
        synchronized(lock) {
            cachedBinder = binder
            runCatching {
                binder.linkToDeath({ synchronized(lock) { if (cachedBinder === binder) cachedBinder = null } }, 0)
            }
        }
        return binder
    }
}
