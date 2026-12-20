package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.core.RuntimeThemeHost
import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.mangi.nexo.agent.cli.NexoCliBridgeServer
import io.github.mangi.nexo.agent.runtime.RunInvocationContext
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin

internal val Plugin2LiveSpaceInspector = Plugin2LiveSpaceStatus { Plugin2RuntimeManager.get(it) }

internal class Plugin2RuntimeManager private constructor(context: Context) : Plugin2Runtime(
    appContext = context.applicationContext,
    store = Plugin2Store(context.applicationContext),
    invocationScope = { RunInvocationContext.currentOrEmpty() },
    watcherEligibility = { manual -> defaultWatcherEligibility(context.applicationContext, manual) },
    cliEnvironment = { pluginId ->
        NexoCliBridgeServer.envForCurrentProcess(
            context = context.applicationContext,
            origin = PolicyOrigin.PLUGIN_RUNTIME,
            runId = "plugin2:$pluginId",
        )
    },
) {
    override val capabilityBroker: MiniAppCapabilityBroker = MiniAppCapabilityBroker(
        appContext = appContext,
        store = store,
        storage = storageEngine,
        permissions = permissionStore,
        toolInvoker = { target, args, isolatedExport ->
            invokeHandler(
                pluginId = target.plugin.id,
                handler = target.tool.handler,
                args = args,
                expectedRecord = target.plugin,
                isolatedExport = isolatedExport,
                invocationPath = if (isolatedExport) {
                    PluginInvocationPath.PLUGIN_TO_PLUGIN_EXPORT
                } else {
                    PluginInvocationPath.PLUGIN_UI_BRIDGE
                },
            )
        },
        checkToolRuntime = { target, isolatedExport -> checkToolRuntime(target, isolatedExport) },
    )

    @Volatile
    var onToast: ((String) -> Unit)? = null

    override fun showToast(message: String) {
        val custom = onToast
        if (custom != null) custom(message)
        else Handler(Looper.getMainLooper()).post {
            RuntimeThemeHost.notifyUser(message, false)
        }
    }

    override fun checkOwnerActive() {
        RuntimeInvocationScope.controller?.throwIfStopped()
    }

    companion object {
        @Volatile
        private var instance: Plugin2RuntimeManager? = null

        fun get(context: Context): Plugin2RuntimeManager {
            val app = context.applicationContext
            return instance?.takeIf { it.appContext === app } ?: synchronized(this) {
                instance?.takeIf { it.appContext === app } ?: Plugin2RuntimeManager(app).also { instance = it }
            }
        }
    }
}
