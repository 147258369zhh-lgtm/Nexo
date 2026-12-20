package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.agent.terminal.DefaultUbuntuSubprocessRunner
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Dual-engine isolated runtime manager for Plugin 2.0:
 * - `quickjs` -> [QuickJsPluginBackend] inside [Plugin2SandboxService] (`android:isolatedProcess="true"`)
 * - `python` / `javascript` (`node`) -> [UbuntuPluginSubprocessBackend] over Stage 5A's [UbuntuSubprocessRunner]
 *
 * Neither engine executes third-party code inside Nexo's UI process.
 */
abstract class Plugin2Runtime protected constructor(
    protected val appContext: Context,
    final override val store: Plugin2Store,
    private val invocationScope: () -> RunExecutionScope,
    private val watcherEligibility: (Boolean) -> String?,
    private val cliEnvironment: (String) -> Map<String, String>,
) : Plugin2InspectionSources {
    abstract val capabilityBroker: Plugin2Capabilities
    val invocationBus: Plugin2InvocationBus by lazy { Plugin2InvocationBus(Plugin2RuntimeInvocationHost(this)) }
    protected abstract fun showToast(message: String)

    final override val storageEngine = MiniAppStorageEngine(File(store.rootDir, "data"))
    final override val permissionStore = MiniAppPermissionStore(appContext)
    private val quickJsClient = Plugin2QuickJsClient(appContext)
    private val runtimeLog = Plugin2RuntimeLog()
    private val uiResultsByPlugin = ConcurrentHashMap<String, JSONObject>()

    @Volatile
    private var ubuntuRunnerProvider: () -> UbuntuSubprocessRunner = {
        DefaultUbuntuSubprocessRunner(appContext)
    }

    @Volatile
    private var residentLauncherProvider: () -> ResidentDaemonLauncher = {
        defaultResidentLauncher()
    }

    private fun defaultResidentLauncher() = UbuntuResidentDaemonLauncher(
        appContext,
        cliEnv = cliEnvironment,
        appendLog = ::appendLog,
    )

    private val quickJsBackend = QuickJsPluginBackend(
        quickJsClient = quickJsClient,
        preferencesProvider = { record, isolatedExport ->
            if (isolatedExport) JSONObject() else store.preferences().getAll(record.id, record.manifest)
        },
        verifyCurrent = { record -> requireCurrentInvocation(record.id, record) },
    )

    private val residentDaemonPool = Plugin2ResidentDaemonPool(
        cacheRootProvider = { appContext.cacheDir },
        dataDirProvider = store::dataDirFor,
        preferencesProvider = { record, isolatedExport ->
            if (isolatedExport) JSONObject() else store.preferences().getAll(record.id, record.manifest)
        },
        launcherProvider = { residentLauncherProvider() },
        appendLog = ::appendLog,
        verifyCurrent = { record -> requireCurrentInvocation(record.id, record) },
        networkUrlValidator = { record, rawUrl ->
            Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(record, rawUrl, permissionStore)
        },
    )

    private val ubuntuBackend = UbuntuPluginSubprocessBackend(
        cacheRootProvider = { appContext.cacheDir },
        dataDirProvider = store::dataDirFor,
        preferencesProvider = { record, isolatedExport ->
            if (isolatedExport) JSONObject() else store.preferences().getAll(record.id, record.manifest)
        },
        runnerProvider = { ubuntuRunnerProvider() },
        appendLog = ::appendLog,
        verifyCurrent = { record -> requireCurrentInvocation(record.id, record) },
        networkUrlValidator = { record, rawUrl ->
            Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(record, rawUrl, permissionStore)
        },
        residentPool = residentDaemonPool,
    )

    val residentStatuses get() = residentDaemonPool.statusFlow

    protected fun checkToolRuntime(target: Plugin2ToolEntry, isolatedExport: Boolean) {
        val runtime = requireToolRuntime(target.plugin, isolatedExport)
        if (ubuntuBackend.supports(runtime.type) && !ubuntuBackend.isAvailable(target.plugin)) {
            throw Plugin2LinuxUnavailable("Ubuntu 24.04 运行环境未就绪", "PLUGIN2_LINUX_UNAVAILABLE")
        }
    }

    val eventDispatcher: Plugin2EventDispatcher get() = invocationBus.eventDispatcher
    @Volatile
    var watcherProposalEmitter: Plugin2ProactiveProposalEmitter? = null

    val watcherEngine: Plugin2WatcherEngine by lazy {
        Plugin2WatcherEngine(
            invocationScope = invocationScope,
            eligibilityCheck = watcherEligibility,
            defaultEmitter = { watcherProposalEmitter },
            store = store,
            handlerInvoker = { record, handler, args ->
                invokeHandler(
                    pluginId = record.id,
                    handler = handler,
                    args = args,
                    expectedRecord = record,
                    invocationPath = PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE,
                )
            },
            appendLog = ::appendLog,
        )
    }

    fun bindUbuntuSubprocessRunner(provider: () -> UbuntuSubprocessRunner) {
        ubuntuRunnerProvider = provider
    }

    fun resetUbuntuSubprocessRunner() {
        ubuntuRunnerProvider = { DefaultUbuntuSubprocessRunner(appContext) }
    }

    fun bindResidentDaemonLauncher(provider: (() -> ResidentDaemonLauncher)?) {
        residentLauncherProvider = provider ?: { defaultResidentLauncher() }
    }

    fun residentStatus(pluginId: String): ResidentStatus = residentDaemonPool.statusFor(pluginId)

    suspend fun evictIdleResidentDaemons(): List<String> = residentDaemonPool.evictIdle()

    fun evictAllResidentDaemons() = residentDaemonPool.evictAll()

    suspend fun onTrimMemory(level: Int) = residentDaemonPool.onTrimMemory(level)

    fun logsFor(pluginId: String) = runtimeLog.logsFor(pluginId)

    fun clearLogs(pluginId: String) = runtimeLog.clearLogs(pluginId)

    fun appendLog(pluginId: String, level: String, message: String) =
        runtimeLog.appendLog(pluginId, level, message)

    fun stopWorker(pluginId: String) {
        quickJsBackend.stopPlugin(pluginId)
        ubuntuBackend.stopPlugin(pluginId)
        capabilityBroker.clearPluginSessionState(pluginId)
        uiResultsByPlugin.remove(pluginId)
        storageEngine.closeApp(pluginId)
    }

    fun setUiResult(pluginId: String, value: Any?) {
        val wrapper = JSONObject()
            .put("pluginId", pluginId)
            .put("value", value ?: JSONObject.NULL)
            .put("updatedAt", System.currentTimeMillis())
        uiResultsByPlugin[pluginId] = wrapper
    }

    fun peekUiResult(pluginId: String): JSONObject? = uiResultsByPlugin[pluginId]?.let { JSONObject(it.toString()) }

    fun consumeUiResult(pluginId: String): JSONObject? = uiResultsByPlugin.remove(pluginId)

    fun stopAllWorkers() {
        capabilityBroker.invalidateSessions()
        quickJsBackend.stopAll()
        ubuntuBackend.stopAll()
    }

    suspend fun uninstallApp(pluginId: String) {
        store.uninstall(pluginId) {
            stopWorker(pluginId)
            watcherEngine.clearSnapshots(pluginId)
            storageEngine.deleteAppData(pluginId)
            permissionStore.clearForApp(pluginId)
            clearLogs(pluginId)
        }
    }

    internal val samples = Plugin2SampleVerifier(
        appContext, store, quickJsClient, ubuntuBackend, { ubuntuRunnerProvider() }, ::appendLog,
    )

    suspend fun invokeHandler(
        pluginId: String,
        handler: String,
        args: JSONObject = JSONObject(),
        expectedRecord: Plugin2Record? = null,
        isolatedExport: Boolean = false,
        invocationPath: PluginInvocationPath = PluginInvocationPath.AGENT_TOOL_OR_CLI,
    ): JSONObject = withContext(Dispatchers.IO + invocationScope()) {
        val record = requireCurrentInvocation(pluginId, expectedRecord)
        val runtime = requireToolRuntime(record, isolatedExport)
        val backend: Plugin2BackendEngine = when {
            quickJsBackend.supports(runtime.type) -> quickJsBackend
            ubuntuBackend.supports(runtime.type) -> ubuntuBackend
            else -> error("不支持的 runtime 类型：${runtime.type}")
        }
        val invocation = Plugin2BackendInvocation(
            record = record,
            runtime = runtime,
            handler = handler,
            args = args,
            isolatedExport = isolatedExport,
            path = invocationPath,
        )
        try {
            val res = backend.invoke(invocation) { method, params ->
                invokeHostBridge(record.id, method, params, expectedRecord = record)
            }
            currentCoroutineContext().ensureActive()
            checkOwnerActive()
            if (RunExecutionScope.current()?.isOnDeviceOnly == true) throw Plugin2InvocationDenied("PLUGIN2_ON_DEVICE_ONLY")
            store.recordSuccess(record)
            res
        } catch (t: Throwable) {
            if (t is CancellationException || t is RunStopSignal || t is Plugin2InvocationDenied ||
                t is RunSuspendedForApprovalException ||
                RunExecutionScope.current()?.isOnDeviceOnly == true || !isCurrentInvocation(record)
            ) {
                throw t
            }
            val msg = t.message ?: t.javaClass.simpleName
            currentCoroutineContext().ensureActive()
            checkOwnerActive()
            try {
                store.recordFailure(record, msg)
                appendLog(pluginId, "ERROR", "[$handler] $msg")
            } catch (_: Plugin2InvocationDenied) {
                // A concurrent uninstall or revocation must not mask the original failure.
                throw t
            }
            throw t
        }
    }

    private fun requireToolRuntime(record: Plugin2Record, isolatedExport: Boolean): Plugin2RuntimeRef {
        val runtime = record.manifest.runtime
            ?: throw Plugin2InvocationDenied("插件未配置运行时", "PLUGIN2_TOOL_RUNTIME_UNAVAILABLE")
        if (runtime.type !in Plugin2RuntimeTypes.ALL) {
            throw Plugin2InvocationDenied("不支持的插件运行时：${runtime.type}", "PLUGIN2_TOOL_RUNTIME_DENIED")
        }
        if (isolatedExport && runtime.type !in Plugin2RuntimeTypes.ALL) {
            throw Plugin2InvocationDenied("跨插件工具运行环境不受支持", "PLUGIN2_TOOL_RUNTIME_DENIED")
        }
        if (!runCatching { record.resolveInstallFile(runtime.entry).let { it.isFile && it.canRead() } }.getOrDefault(false)) {
            throw Plugin2InvocationDenied("插件运行入口不可用", "PLUGIN2_TOOL_ENTRY_UNAVAILABLE")
        }
        return runtime
    }

    private fun isCurrentInvocation(record: Plugin2Record): Boolean = runCatching {
        requireCurrentInvocation(record.id, record)
    }.isSuccess

    private fun requireCurrentInvocation(pluginId: String, expectedRecord: Plugin2Record? = null): Plugin2Record {
        if (RunExecutionScope.current()?.isOnDeviceOnly == true) throw Plugin2InvocationDenied("PLUGIN2_ON_DEVICE_ONLY")
        return requirePlugin2InvocationRecord(store.findRecord(pluginId), expectedRecord, store.isSafeMode())
    }

    suspend fun invokeHostBridge(
        pluginId: String,
        method: String,
        params: JSONObject,
        expectedRecord: Plugin2Record? = null,
        fromPage: Boolean = false,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)? = null,
        pickImage: (suspend (JSONObject) -> JSONObject)? = null,
        captureWindow: (suspend (JSONObject) -> EncodedPluginImage?)? = null,
        launchShare: (suspend (android.content.Intent, String) -> Boolean)? = null,
        onStreamChunk: ((String) -> Unit)? = null,
    ): JSONObject {
        val record = requireCurrentInvocation(pluginId, expectedRecord)
        if (MiniAppMethodPolicy.isBrokerMethod(method)) {
            val brokerResult = capabilityBroker.dispatch(
                pluginId = pluginId,
                method = method,
                params = params,
                expectedRecord = record,
                approveToolCall = approveToolCall.takeIf { fromPage },
                onStreamChunk = onStreamChunk,
                fromPage = fromPage,
                pickImage = pickImage.takeIf { fromPage },
                captureWindow = captureWindow.takeIf { fromPage },
                launchShare = launchShare.takeIf { fromPage },
            )
            requireCurrentInvocation(pluginId, record)
            return JSONObject().put("ok", true).put("result", brokerResult)
        }
        val response = executePlugin2HostAction(
            store = store,
            record = record,
            method = method,
            params = params,
            authorizePrivateFile = {
                capabilityBroker.authorizeHostFileAction(pluginId, MiniAppPermissions.FILES_PRIVATE, method, record, params)
            },
            appendLog = ::appendLog,
            setUiResult = ::setUiResult,
            showToast = ::showToast,
        )
        requireCurrentInvocation(pluginId, record)
        return response
    }

    suspend fun dispatchObserveHook(event: String, payload: JSONObject) =
        eventDispatcher.dispatchObserveHook(event, payload)

    suspend fun dispatchToolAfter(target: Plugin2ToolEntry, result: JSONObject) =
        eventDispatcher.dispatchToolAfter(target, result)

    suspend fun dispatchToolBefore(target: Plugin2ToolEntry, arguments: JSONObject): JSONObject =
        eventDispatcher.dispatchToolBefore(target, arguments)

    protected abstract fun checkOwnerActive()
}
