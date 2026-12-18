package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.terminal.DefaultUbuntuSubprocessRunner
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class Plugin2LogEntry(
    val timestamp: Long,
    val level: String,
    val message: String,
)

internal class Plugin2CallUnconfirmed(cause: Exception) :
    java.io.IOException("插件操作未取得确认回执", cause)

internal fun requirePlugin2InvocationRecord(
    current: Plugin2Record?,
    expected: Plugin2Record?,
    safeMode: Boolean,
): Plugin2Record {
    if (safeMode) throw Plugin2InvocationDenied("安全模式已开启，已暂停执行所有第三方插件", "PLUGIN2_SAFE_MODE")
    val record = current ?: throw Plugin2InvocationDenied("插件未安装", "PLUGIN2_NOT_INSTALLED")
    if (!record.enabled) throw Plugin2InvocationDenied("插件已禁用：${record.id}", "PLUGIN2_DISABLED")
    record.trippedReason?.let { throw Plugin2InvocationDenied("插件已熔断：$it", "PLUGIN2_CIRCUIT_OPEN") }
    if (!record.approved || !record.isOperational(safeMode)) {
        throw Plugin2InvocationDenied("插件尚未获得执行批准", "PLUGIN2_APPROVAL_REQUIRED")
    }
    if (expected != null && (record.id != expected.id || record.installDir != expected.installDir ||
            record.version != expected.version || record.installedAt != expected.installedAt || record.updatedAt != expected.updatedAt)) {
        throw Plugin2InvocationDenied("插件安装或批准已变化，请重新发起调用", "PLUGIN2_INSTALLATION_CHANGED")
    }
    return record
}

/**
 * Dual-engine isolated runtime manager for Plugin 2.0:
 * - `quickjs` -> [QuickJsPluginBackend] inside [Plugin2SandboxService] (`android:isolatedProcess="true"`)
 * - `python` / `javascript` (`node`) -> [UbuntuPluginSubprocessBackend] over Stage 5A's [UbuntuSubprocessRunner]
 *
 * Neither engine executes third-party code inside Nexo's UI process.
 */
internal class Plugin2RuntimeManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    val store = Plugin2Store(appContext)
    val storageEngine = MiniAppStorageEngine(File(store.rootDir, "data"))
    val permissionStore = MiniAppPermissionStore(appContext)
    private val quickJsClient = Plugin2QuickJsClient(appContext)
    private val logsByPlugin = ConcurrentHashMap<String, ArrayDeque<Plugin2LogEntry>>()
    private val uiResultsByPlugin = ConcurrentHashMap<String, JSONObject>()

    @Volatile
    private var ubuntuRunnerProvider: () -> UbuntuSubprocessRunner = {
        DefaultUbuntuSubprocessRunner(appContext)
    }

    @Volatile
    private var residentLauncherProvider: () -> ResidentDaemonLauncher = {
        UbuntuResidentDaemonLauncher(appContext, appendLog = ::appendLog)
    }

    private val quickJsBackend = QuickJsPluginBackend(
        quickJsClient = quickJsClient,
        preferencesProvider = { record, isolatedExport ->
            if (isolatedExport) JSONObject() else store.preferences().getAll(record.id, record.manifest)
        },
        verifyCurrent = { record -> requireCurrentInvocation(record.id, record) },
    )

    internal val residentDaemonPool = Plugin2ResidentDaemonPool(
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

    internal val ubuntuBackend = UbuntuPluginSubprocessBackend(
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

    val capabilityBroker: MiniAppCapabilityBroker = MiniAppCapabilityBroker(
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
        checkToolRuntime = { target, isolatedExport ->
            val runtime = requireToolRuntime(target.plugin, isolatedExport)
            if (ubuntuBackend.supports(runtime.type) && !ubuntuBackend.isAvailable(target.plugin)) {
                throw Plugin2LinuxUnavailable("Ubuntu 24.04 运行环境未就绪", "PLUGIN2_LINUX_UNAVAILABLE")
            }
        },
    )

    val invocationBus: Plugin2InvocationBus by lazy { Plugin2InvocationBus(this) }
    val eventDispatcher: Plugin2EventDispatcher get() = invocationBus.eventDispatcher
    val watcherEngine: Plugin2WatcherEngine by lazy {
        Plugin2WatcherEngine(
            appContext = appContext,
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

    @Volatile
    var onToast: ((String) -> Unit)? = null

    fun bindUbuntuSubprocessRunner(provider: () -> UbuntuSubprocessRunner) {
        ubuntuRunnerProvider = provider
    }

    fun resetUbuntuSubprocessRunner() {
        ubuntuRunnerProvider = { DefaultUbuntuSubprocessRunner(appContext) }
    }

    fun bindResidentDaemonLauncher(provider: (() -> ResidentDaemonLauncher)?) {
        residentLauncherProvider = provider ?: { UbuntuResidentDaemonLauncher(appContext, appendLog = ::appendLog) }
    }

    fun residentStatus(pluginId: String): ResidentStatus = residentDaemonPool.statusFor(pluginId)

    suspend fun evictIdleResidentDaemons(): List<String> = residentDaemonPool.evictIdle()

    fun evictAllResidentDaemons() = residentDaemonPool.evictAll()

    suspend fun onTrimMemory(level: Int) = residentDaemonPool.onTrimMemory(level)

    fun logsFor(pluginId: String): List<Plugin2LogEntry> {
        val q = logsByPlugin[pluginId] ?: return emptyList()
        return synchronized(q) { q.toList() }
    }

    fun clearLogs(pluginId: String) {
        logsByPlugin[pluginId]?.let { synchronized(it) { it.clear() } }
    }

    fun appendLog(pluginId: String, level: String, message: String) {
        val q = logsByPlugin.getOrPut(pluginId) { ArrayDeque(MAX_LOGS_PER_PLUGIN) }
        synchronized(q) {
            if (q.size >= MAX_LOGS_PER_PLUGIN) q.removeFirst()
            q.addLast(Plugin2LogEntry(System.currentTimeMillis(), level, message.take(800)))
        }
    }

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
        quickJsBackend.stopAll()
        ubuntuBackend.stopAll()
    }

    suspend fun uninstallApp(pluginId: String) {
        stopWorker(pluginId)
        watcherEngine.clearSnapshots(pluginId)
        storageEngine.deleteAppData(pluginId)
        permissionStore.clearForApp(pluginId)
        store.uninstall(pluginId)
    }

    fun verifyPreparedProject(project: GitHubPluginProject, sample: JSONObject?): String {
        require(project.digest.contentEquals(GitHubPluginProject.digest(project.directory))) { "待安装文件已变化" }
        return verifyIsolatedSample(project.directory, project.manifest, sample)
    }

    fun verifyDevelopmentSample(directory: File, manifest: Plugin2Manifest, sample: JSONObject): String =
        verifyIsolatedSample(directory, manifest, sample)

    private fun verifyIsolatedSample(directory: File, manifest: Plugin2Manifest, sample: JSONObject?): String {
        check(!store.isSafeMode() || manifest.runtime == null) { "安全模式已暂停运行插件样例" }
        return verifyGitHubPluginSample(
            directory = directory,
            manifest = manifest,
            sample = sample,
            invoke = { code, handler, args ->
                quickJsClient.invoke(code, handler, args, JSONObject()) { _, _ -> error("样例不提供宿主工具或账号访问") }
            },
            linuxInvoke = { dir, def, handler, args ->
                val runner = ubuntuRunnerProvider()
                val runtime = def.runtime
                if (runtime == null || !ubuntuBackend.supports(runtime.type) || !runner.isAvailable(requireRootless = true)) {
                    null
                } else {
                    val stagingBackend = UbuntuPluginSubprocessBackend(
                        cacheRootProvider = { appContext.cacheDir },
                        dataDirProvider = { File(appContext.cacheDir, "p2-sample-data").apply { mkdirs() } },
                        preferencesProvider = { _, _ -> JSONObject() },
                        runnerProvider = { runner },
                        appendLog = ::appendLog,
                        defaultRootlessForTrusted = true,
                    )
                    val ephemeralRecord = Plugin2Record(
                        id = def.id,
                        version = def.version,
                        enabled = true,
                        approved = true,
                        sourceKind = "sample",
                        sourcePath = dir.absolutePath,
                        installDir = dir.absolutePath,
                        installedAt = 0L,
                        updatedAt = 0L,
                        manifest = def,
                        trustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
                    )
                    runBlocking(Dispatchers.IO) {
                        val out = stagingBackend.invoke(
                            Plugin2BackendInvocation(
                                record = ephemeralRecord,
                                runtime = runtime.copy(resident = false),
                                handler = handler,
                                args = args,
                                isolatedExport = true,
                                path = PluginInvocationPath.AGENT_TOOL_OR_CLI,
                            ),
                        ) { _, _ -> error("样例不提供宿主工具或账号访问") }
                        JSONObject().put("ok", true).put("result", out)
                    }
                }
            },
        )
    }

    suspend fun invokeHandler(
        pluginId: String,
        handler: String,
        args: JSONObject = JSONObject(),
        expectedRecord: Plugin2Record? = null,
        isolatedExport: Boolean = false,
        invocationPath: PluginInvocationPath = PluginInvocationPath.AGENT_TOOL_OR_CLI,
    ): JSONObject = withContext(Dispatchers.IO + RuntimeInvocationScope.coroutineContext()) {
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
            requireCurrentInvocation(pluginId, record)
            store.recordSuccess(pluginId)
            res
        } catch (t: Throwable) {
            if (t is CancellationException || t is AgentRunCancelledException || t is Plugin2InvocationDenied ||
                t is RunSuspendedForApprovalException ||
                RuntimeInvocationScope.controller?.isOnDeviceOnly == true || !isCurrentInvocation(record)
            ) {
                throw t
            }
            val msg = t.message ?: t.javaClass.simpleName
            appendLog(pluginId, "ERROR", "[$handler] $msg")
            store.recordFailure(pluginId, msg)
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

    private fun isBrokerMethod(method: String): Boolean =
        method.startsWith("storage.") ||
            method.startsWith("db.") ||
            method == "files.readBase64" ||
            method == "files.writeBase64" ||
            method == "network.getResource" ||
            method == "network.fetch" ||
            method.startsWith("models.") ||
            method.startsWith("speech.") ||
            method == "bus.call" ||
            method.startsWith("tools.") ||
            method.startsWith("permissions.") ||
            method.startsWith("workspace.") ||
            method.startsWith("artifact.") ||
            method == "location.get" ||
            method == "maps.open" ||
            method.startsWith("media.") ||
            method.startsWith("screen.") ||
            method.startsWith("clipboard.") ||
            method.startsWith("notifications.") ||
            method == "share.send" ||
            method == "app.info" ||
            MiniAppPolicyAdapter.isForbiddenHostMethod(method)

    private fun isCurrentInvocation(record: Plugin2Record): Boolean = runCatching {
        requireCurrentInvocation(record.id, record)
    }.isSuccess

    private fun requireCurrentInvocation(pluginId: String, expectedRecord: Plugin2Record? = null): Plugin2Record {
        if (RuntimeInvocationScope.controller?.isOnDeviceOnly == true) throw Plugin2InvocationDenied("PLUGIN2_ON_DEVICE_ONLY")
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
        if (isBrokerMethod(method)) {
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
        if (method in PLUGIN2_PRIVATE_FILE_METHODS) {
            capabilityBroker.authorizeHostFileAction(pluginId, MiniAppPermissions.FILES_PRIVATE, method, record, params)
        }
        val response = when (method) {
            "log" -> {
                val level = params.optString("level", "INFO").trim().uppercase().takeIf {
                    it in setOf("INFO", "WARN", "WARNING", "ERROR", "DEBUG")
                } ?: "INFO"
                appendLog(pluginId, level, params.optString("message"))
                JSONObject().put("ok", true).put("result", JSONObject.NULL)
            }
            "fs.read" -> {
                val file = store.resolveDataUri(pluginId, params.getString("uri"))
                val content = if (file.isFile) file.readText(Charsets.UTF_8) else ""
                JSONObject().put("ok", true).put("result", JSONObject().put("content", content).put("exists", file.isFile))
            }
            "fs.write" -> {
                val file = store.resolveDataUri(pluginId, params.getString("uri"))
                file.parentFile?.mkdirs()
                val text = params.optString("content", "")
                require(text.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "单文件写入上限 4MB" }
                file.writeText(text, Charsets.UTF_8)
                JSONObject().put("ok", true).put("result", JSONObject().put("written", true))
            }
            "fs.exists" -> {
                val file = store.resolveDataUri(pluginId, params.getString("uri"))
                JSONObject().put("ok", true).put("result", file.exists())
            }
            "fs.list" -> {
                val uri = params.optString("uri", "data://").ifBlank { "data://" }
                val dir = store.resolveDataUri(pluginId, uri)
                val items = JSONArray()
                dir.listFiles()?.sortedBy { it.name }?.forEach {
                    items.put(JSONObject().put("name", it.name).put("isDir", it.isDirectory).put("size", it.length()))
                }
                JSONObject().put("ok", true).put("result", items)
            }
            "fs.delete" -> {
                val file = store.resolveDataUri(pluginId, params.getString("uri"))
                val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
                JSONObject().put("ok", true).put("result", deleted)
            }
            "secrets.get" -> {
                val v = store.secrets().get(pluginId, params.getString("key"))
                JSONObject().put("ok", true).put("result", v)
            }
            "secrets.set" -> {
                store.secrets().set(pluginId, params.getString("key"), params.optString("value", ""))
                JSONObject().put("ok", true).put("result", true)
            }
            "preferences.get" -> {
                val all = store.preferences().getAll(pluginId, record.manifest)
                val k = params.getString("key")
                JSONObject().put("ok", true).put("result", all.opt(k) ?: JSONObject.NULL)
            }
            "preferences.all" -> {
                val all = store.preferences().getAll(pluginId, record.manifest)
                JSONObject().put("ok", true).put("result", all)
            }
            "ui.setResult" -> {
                val value = if (params.has("value")) params.opt("value") else JSONObject.NULL
                setUiResult(pluginId, value)
                JSONObject().put("ok", true).put("result", JSONObject().put("stored", true))
            }
            "ui.toast" -> {
                val msg = params.optString("message").trim()
                if (msg.isNotEmpty()) {
                    val custom = onToast
                    if (custom != null) custom(msg)
                    else Handler(Looper.getMainLooper()).post {
                        Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                    }
                }
                JSONObject().put("ok", true).put("result", true)
            }
            "agent.tools" -> {
                val arr = JSONArray()
                store.activeTools().forEach {
                    arr.put(JSONObject().put("name", it.qualifiedName).put("description", it.tool.description.resolve()))
                }
                JSONObject().put("ok", true).put("result", arr)
            }
            "agent.chat" -> {
                JSONObject().put("ok", true).put("result", JSONObject().put("dispatched", false).put("reply", ""))
            }
            else -> JSONObject().put("ok", false).put("error", "UNSUPPORTED_HOST_METHOD:$method")
        }
        requireCurrentInvocation(pluginId, record)
        return response
    }

    suspend fun dispatchObserveHook(event: String, payload: JSONObject) {
        require(event != Plugin2HookEvents.AGENT_TOOL_BEFORE && event != Plugin2HookEvents.AGENT_TOOL_AFTER)
        eventDispatcher.dispatchEvent(event, payload)
    }

    suspend fun dispatchToolAfter(target: Plugin2ToolEntry, result: JSONObject) {
        val payload = JSONObject().put("tool", target.qualifiedName).put("result", result)
        eventDispatcher.dispatchEvent(Plugin2HookEvents.AGENT_TOOL_AFTER, payload, recipientPluginId = target.plugin.id)
    }

    suspend fun dispatchToolBefore(target: Plugin2ToolEntry, arguments: JSONObject): JSONObject {
        val event = Plugin2HookEvents.AGENT_TOOL_BEFORE
        val initialPayload = JSONObject().put("tool", target.qualifiedName).put("arguments", arguments)
        if (RuntimeInvocationScope.controller?.isOnDeviceOnly == true || store.isSafeMode()) return initialPayload
        val record = target.plugin
        val hooks = record.manifest.contributes.hooks.filter { it.event == event && it.mode == "transform" }
        if (hooks.isEmpty()) return initialPayload
        val current = JSONObject(initialPayload.toString())
        hooks.forEach { hook ->
            if (RuntimeInvocationScope.controller?.isOnDeviceOnly == true) return initialPayload
            try {
                val out = invokeHandler(record.id, hook.handler, current, expectedRecord = record)
                if (RuntimeInvocationScope.controller?.isOnDeviceOnly == true) return initialPayload
                if (out.optBoolean("cancel", false)) {
                    current.put("_cancelled", true)
                    current.put("_reason", out.optString("reason", "被插件 ${record.id} 拦截"))
                    return current
                }
                out.optJSONObject("patch")?.let { patch ->
                    val keys = patch.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        current.put(k, patch.get(k))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cancelled: AgentRunCancelledException) {
                throw cancelled
            } catch (suspended: RunSuspendedForApprovalException) {
                throw suspended
            } catch (failure: Throwable) {
                appendLog(record.id, "ERROR", "transform hook $event failed: ${failure.message}")
            }
        }
        return if (RuntimeInvocationScope.controller?.isOnDeviceOnly == true) initialPayload else current
    }

    companion object {
        private const val MAX_LOGS_PER_PLUGIN = 200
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
