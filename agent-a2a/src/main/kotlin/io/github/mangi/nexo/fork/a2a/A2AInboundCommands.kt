package io.github.mangi.nexo.fork.a2a

import android.app.Service
import android.content.Context
import android.content.Intent

/** Commands target the manifest component supplied by the host. */
abstract class A2AInboundCommands(private val service: Class<out Service>) {
    fun enable(context: Context, store: A2AInboundConfigStore) {
        try {
            // The separate listener process must see the committed configuration on launch.
            store.setEnabled(true)
            start(context)
        } catch (failure: Exception) {
            runCatching { store.setEnabled(false) }
            runCatching { store.setLastError(failure.message ?: "无法启动 A2A 服务端") }
            throw failure
        }
    }

    fun disable(context: Context, store: A2AInboundConfigStore) {
        store.setEnabled(false)
        stop(context)
    }

    fun setTransport(context: Context, store: A2AInboundConfigStore, mode: String, enabled: () -> Boolean) {
        store.setTransportMode(mode)
        if (enabled()) restart(context)
    }

    fun setEndpoint(context: Context, store: A2AInboundConfigStore, endpoint: String?, enabled: () -> Boolean) {
        store.setAdvertisedEndpoint(endpoint)
        if (enabled()) restart(context)
    }

    fun start(context: Context): Boolean {
        val app = context.applicationContext ?: context
        return try {
            app.startForegroundService(Intent(app, service))
            true
        } catch (failure: RuntimeException) {
            runCatching {
                A2AInboundConfigStore(app).setLastError(
                    "A2A foreground service start denied: ${failure.javaClass.simpleName}",
                )
            }
            false
        }
    }

    fun stop(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val stopIntent = Intent(app, service)
            .setAction(ACTION_STOP)
        return try {
            app.startService(stopIntent)
            true
        } catch (_: RuntimeException) {
            runCatching {
                app.stopService(Intent(app, service))
            }.getOrDefault(false)
        }
    }

    fun restart(context: Context): Boolean {
        val app = context.applicationContext ?: context
        return try {
            app.startForegroundService(
                Intent(app, service).setAction(ACTION_RESTART),
            )
            true
        } catch (failure: RuntimeException) {
            runCatching {
                A2AInboundConfigStore(app).setLastError(
                    "A2A foreground service restart denied: ${failure.javaClass.simpleName}",
                )
            }
            false
        }
    }

    companion object {
        const val ACTION_STOP = "io.github.mangi.nexo.action.STOP_A2A_INBOUND"
        internal const val ACTION_RESTART = "io.github.mangi.nexo.action.RESTART_A2A_INBOUND"
    }
}
