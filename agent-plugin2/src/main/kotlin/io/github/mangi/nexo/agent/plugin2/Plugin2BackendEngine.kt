package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import org.json.JSONArray
import org.json.JSONObject

data class Plugin2BackendInvocation(
    val record: Plugin2Record,
    val runtime: Plugin2RuntimeRef,
    val handler: String,
    val args: JSONObject = JSONObject(),
    val isolatedExport: Boolean = false,
    val timeoutMs: Long = defaultTimeoutMs(),
    val path: PluginInvocationPath = PluginInvocationPath.AGENT_TOOL_OR_CLI,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 30_000L

        fun defaultTimeoutMs(): Long =
            RuntimeLimitsProvider.current().pluginBackendTimeoutSeconds.toLong() * 1_000L
    }
}

/**
 * Unified isolated backend contract for Nexo Plugin 2.0 dual-engine execution:
 * - [QuickJsPluginBackend] -> `:plugin2_sandbox` (`android:isolatedProcess="true"`)
 * - [UbuntuPluginSubprocessBackend] -> Ubuntu 24.04 LTS PRoot/Chroot via `UbuntuSubprocessRunner`
 *
 * Neither backend executes third-party code in Nexo's UI process.
 */
interface Plugin2BackendEngine {
    val engineName: String

    fun supports(runtimeType: String): Boolean

    fun isAvailable(record: Plugin2Record): Boolean

    suspend fun invoke(
        invocation: Plugin2BackendInvocation,
        hostBridge: suspend (method: String, params: JSONObject) -> JSONObject,
    ): JSONObject

    fun stopPlugin(pluginId: String) = Unit

    fun stopAll() = Unit
}

fun normalizePlugin2RpcResult(raw: Any?): JSONObject = when {
    raw is JSONObject -> raw
    raw is JSONArray -> JSONObject().put("items", raw)
    raw == null || raw == JSONObject.NULL -> JSONObject()
    else -> JSONObject().put("text", raw.toString())
}
