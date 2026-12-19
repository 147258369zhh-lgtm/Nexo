package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import org.json.JSONObject

/** Parses launch-tool intent without consulting Android, preferences, session state, or leases. */
object AgentLaunchRequestContract {
    sealed interface Result {
        data class Valid(val request: Request) : Result
        data class Invalid(val code: String, val message: String) : Result
    }

    data class Request(
        val packageName: String?,
        val appName: String?,
        val newSession: Boolean,
        val sessionId: String,
        val display: CanvasRoutingPolicy.RequestedDisplay,
    ) {
        val virtualSessionRequested: Boolean get() = newSession || sessionId.isNotBlank()
    }

    fun parseLaunchApp(args: JSONObject): Result {
        val newSession = args.optBoolean("new_session")
        val sessionId = args.optString("session_id")
        if (newSession && sessionId.isNotBlank()) {
            return Result.Invalid("INVALID_ARGUMENT", "new_session 与 session_id 不能同时使用")
        }
        val display = CanvasRoutingPolicy.RequestedDisplay.parse(args.optString("display", "auto"))
            ?: return Result.Invalid("INVALID_ARGUMENT", "display 仅支持 auto、virtual 或 main")
        if (display == CanvasRoutingPolicy.RequestedDisplay.MAIN && (newSession || sessionId.isNotBlank())) {
            return Result.Invalid("INVALID_ARGUMENT", "虚拟屏会话参数不能与 display=main 同时使用")
        }
        val packageName = args.optString("package_name").trim().ifBlank { null }
        val appName = args.optString("app_name").trim().ifBlank { null }
        if (packageName == null && appName == null) {
            return Result.Invalid("INVALID_ARGUMENT", "package_name 和 app_name 至少提供一个")
        }
        return Result.Valid(Request(packageName, appName, newSession, sessionId, display))
    }

    fun sessionConflict(args: JSONObject): Boolean =
        args.optBoolean("new_session") && args.optString("session_id").isNotBlank()

    fun hasVirtualSessionRequest(args: JSONObject): Boolean =
        args.optBoolean("new_session") || args.optString("session_id").isNotBlank()
}
