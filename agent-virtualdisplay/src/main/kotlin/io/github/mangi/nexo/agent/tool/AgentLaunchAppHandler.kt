package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.agent.device.LauncherAppInfo
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.json.JSONArray
import org.json.JSONObject

/** Resolves an app launch request and coordinates its route through host-owned Android state. */
class AgentLaunchAppHandler(private val host: Host) {
    interface Host {
        fun selectRequestedSessionError(args: JSONObject): String?
        fun additionalSessionAvailable(): Boolean
        fun findAppByPackage(packageName: String): LauncherAppInfo?
        fun findAppsByName(query: String, includeSystem: Boolean): List<LauncherAppInfo>
        fun candidatesJson(apps: List<LauncherAppInfo>): JSONArray
        fun requireLaunchContext(): Context
        fun launchIntent(context: Context, packageName: String): Intent?
        fun planDisplayLaunch(requested: CanvasRoutingPolicy.RequestedDisplay, targetPackage: String, virtualSessionRequested: Boolean): CanvasRoutingPolicy.LaunchPlan
        fun hasActiveVirtualDisplay(): Boolean
        fun reacquireActiveDisplayLease(): VirtualDisplayLease?
        fun launchOnVirtualDisplay(context: Context, app: LauncherAppInfo, intent: Intent, lease: VirtualDisplayLease?, newSession: Boolean): VirtualDisplayLaunchResult
        fun finishVirtualLaunch(result: VirtualDisplayLaunchResult, previous: VirtualDisplayLease?): VirtualDisplaySnapshot?
        fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot? = null): String
        fun startOnMainDisplay(context: Context, intent: Intent): Int
        fun addDisplaySessions(result: JSONObject): JSONObject
        fun logStarted(canvas: String, displayId: Int)
    }

    fun execute(args: JSONObject): String {
        if (AgentLaunchRequestContract.sessionConflict(args)) {
            return errorResult("INVALID_ARGUMENT", "new_session 与 session_id 不能同时使用")
        }
        host.selectRequestedSessionError(args)?.let { return it }
        if (args.optBoolean("new_session") && !host.additionalSessionAvailable()) {
            return errorResult("DISPLAY_SESSION_LIMIT", "虚拟屏达到上限：每个运行最多 3 个、全局最多 6 个。请先交接已有会话")
        }
        val request = when (val parsed = AgentLaunchRequestContract.parseLaunchApp(args)) {
            is AgentLaunchRequestContract.Result.Valid -> parsed.request
            is AgentLaunchRequestContract.Result.Invalid -> return errorResult(parsed.code, parsed.message)
        }
        val app = try {
            resolveApp(request)
        } catch (ambiguous: AmbiguousAppException) {
            return JSONObject()
                .put("ok", false)
                .put("code", "AMBIGUOUS_APP")
                .put("message", "匹配到多个应用，请指定 package_name")
                .put("candidates", host.candidatesJson(ambiguous.matches.take(10)))
                .toString()
        } ?: return missingApp(request.appName)
        val context = host.requireLaunchContext()
        val intent = host.launchIntent(context, app.packageName) ?: return errorResult(
            "APP_NOT_LAUNCHABLE",
            "应用不可启动或未安装：${app.packageName}",
        )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        val plan = host.planDisplayLaunch(request.display, app.packageName, request.virtualSessionRequested)
        plan.failure?.let { return host.virtualLaunchError(it) }
        val target = requireNotNull(plan.target)
        val lease = if (!request.newSession && host.hasActiveVirtualDisplay()) host.reacquireActiveDisplayLease() else null
        val result = if (target == CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY) {
            host.launchOnVirtualDisplay(context, app, intent, lease, request.newSession)
        } else null
        val launched = result?.let { host.finishVirtualLaunch(it, lease) }
        val displayId = if (result != null) {
            launched?.displayId ?: return host.virtualLaunchError(
                result.snapshot?.failureReason ?: "VIRTUAL_DISPLAY_LAUNCH_FAILED",
                result.snapshot,
            )
        } else host.startOnMainDisplay(context, intent)
        val canvas = if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY.wireName
        } else CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName
        host.logStarted(canvas, displayId)
        val response = JSONObject()
            .put("ok", true)
            .put("tool", "launch_app")
            .put("app_name", app.appName)
            .put("package_name", app.packageName)
            .put("canvas", canvas)
            .put("display_id", displayId)
        launched?.let { AgentVirtualDisplayResultContract.addReadiness(response, it) }
        return host.addDisplaySessions(response).toString()
    }

    private fun resolveApp(request: AgentLaunchRequestContract.Request): LauncherAppInfo? {
        request.packageName?.let { packageName ->
            return host.findAppByPackage(packageName)
                ?: LauncherAppInfo(packageName = packageName, appName = request.appName ?: packageName)
        }
        val appName = request.appName ?: return null
        val matches = host.findAppsByName(appName, includeSystem = false)
        val exact = matches.filter { it.appName.equals(appName, ignoreCase = true) }
        return when {
            exact.size == 1 -> exact.single()
            matches.size == 1 -> matches.single()
            matches.isEmpty() -> null
            else -> throw AmbiguousAppException(matches)
        }
    }

    private fun missingApp(appName: String?): String =
        errorResult("APP_NOT_FOUND", "未找到应用：${appName.orEmpty()}")

    private fun errorResult(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private class AmbiguousAppException(val matches: List<LauncherAppInfo>) : RuntimeException()
}
