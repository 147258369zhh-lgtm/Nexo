package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * QuickJS backend delegating execution to [Plugin2QuickJsClient] (`:plugin2_sandbox`,
 * `android:isolatedProcess="true"`). Zero execution ever occurs inside the UI process.
 */
class QuickJsPluginBackend(
    private val quickJsClient: Plugin2QuickJsClient,
    private val preferencesProvider: (record: Plugin2Record, isolatedExport: Boolean) -> JSONObject,
    private val verifyCurrent: (Plugin2Record) -> Unit,
) : Plugin2BackendEngine {

    override val engineName: String = "quickjs_isolated_process"

    override fun supports(runtimeType: String): Boolean = runtimeType == Plugin2RuntimeTypes.QUICKJS

    override fun isAvailable(record: Plugin2Record): Boolean =
        record.manifest.runtime?.type == Plugin2RuntimeTypes.QUICKJS

    override suspend fun invoke(
        invocation: Plugin2BackendInvocation,
        hostBridge: suspend (method: String, params: JSONObject) -> JSONObject,
    ): JSONObject {
        val record = invocation.record
        val code = withContext(Dispatchers.IO) {
            record.resolveInstallFile(invocation.runtime.entry).readText(Charsets.UTF_8)
        }
        val prefsJson = preferencesProvider(record, invocation.isolatedExport)
        val owner = RunExecutionScope.current()
        verifyCurrent(record)
        val raw = quickJsClient.invokeSuspend(
            code = code,
            handler = invocation.handler,
            args = invocation.args,
            preferences = prefsJson,
            timeoutMs = invocation.timeoutMs.coerceIn(1_000L, 300_000L),
        ) { method, params ->
            check(owner?.isOnDeviceOnly != true) { "PLUGIN2_ON_DEVICE_ONLY" }
            if (invocation.isolatedExport) {
                throw Plugin2InvocationDenied("跨插件工具不可访问宿主桥", "PLUGIN2_TOOL_HOST_ACCESS_DENIED")
            }
            hostBridge(method, params).also {
                check(owner?.isOnDeviceOnly != true) { "PLUGIN2_ON_DEVICE_ONLY" }
            }
        }
        if (!raw.optBoolean("ok", false)) {
            error(raw.optString("error", "QUICKJS_EXECUTION_FAILED"))
        }
        return normalizePlugin2RpcResult(raw.opt("result"))
    }
}
