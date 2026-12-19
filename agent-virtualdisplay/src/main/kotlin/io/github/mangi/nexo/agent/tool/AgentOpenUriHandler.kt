package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Display
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import java.util.Locale
import org.json.JSONObject

/** Opens an ACTION_VIEW target while delegating platform and display-state ownership to the host. */
class AgentOpenUriHandler(private val host: Host) {
    interface Host {
        fun requireLaunchContext(): Context
        fun selectRequestedSessionError(args: JSONObject): String?
        fun additionalSessionAvailable(): Boolean
        fun canResolveActivity(context: Context, intent: Intent): Boolean
        fun resolvedPackage(context: Context, intent: Intent): String?
        fun planDisplayLaunch(
            requested: CanvasRoutingPolicy.RequestedDisplay,
            targetPackage: String?,
            virtualSessionRequested: Boolean,
        ): CanvasRoutingPolicy.LaunchPlan
        fun hasActiveVirtualDisplay(): Boolean
        fun reacquireActiveDisplayLease(): VirtualDisplayLease?
        fun launchOnVirtualDisplay(
            context: Context,
            intent: Intent,
            targetLabel: String,
            lease: VirtualDisplayLease?,
            newSession: Boolean,
        ): VirtualDisplayLaunchResult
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
        val newSession = args.optBoolean("new_session")
        if (newSession && !host.additionalSessionAvailable()) {
            return errorResult("DISPLAY_SESSION_LIMIT", "虚拟屏达到上限：每个运行最多 3 个、全局最多 6 个。请先交接已有会话")
        }
        val uriText = args.optString("uri").trim()
        if (uriText.isBlank()) return errorResult("INVALID_ARGUMENT", "uri 不能为空")
        val uri = Uri.parse(uriText)
        val scheme = uri.scheme
        if (scheme.isNullOrBlank()) return errorResult("INVALID_ARGUMENT", "uri 缺少 scheme")

        val context = host.requireLaunchContext()
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!host.canResolveActivity(context, intent)) return errorResult("NO_ACTIVITY", "没有应用可以处理该 URI")
        val plan = host.planDisplayLaunch(
            CanvasRoutingPolicy.RequestedDisplay.AUTO,
            host.resolvedPackage(context, intent),
            AgentLaunchRequestContract.hasVirtualSessionRequest(args),
        )
        plan.failure?.let { return host.virtualLaunchError(it) }
        val target = requireNotNull(plan.target)
        val lease = if (!newSession && host.hasActiveVirtualDisplay()) host.reacquireActiveDisplayLease() else null
        val result = if (target == CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY) {
            host.launchOnVirtualDisplay(context, intent, uri.host ?: scheme.orEmpty(), lease, newSession)
        } else null
        val launched = result?.let { host.finishVirtualLaunch(it, lease) }
        val finalDisplayId = if (result != null) {
            launched?.displayId ?: return host.virtualLaunchError(
                result.snapshot?.failureReason ?: "VIRTUAL_DISPLAY_LAUNCH_FAILED",
                result.snapshot,
            )
        } else {
            host.startOnMainDisplay(context, intent)
        }
        val canvas = if (CanvasRoutingPolicy.isVirtualDisplay(finalDisplayId)) {
            CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY.wireName
        } else {
            CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName
        }
        host.logStarted(canvas, finalDisplayId)
        val response = JSONObject()
            .put("ok", true)
            .put("tool", "open_uri")
            .put("scheme", scheme.lowercase(Locale.ROOT))
            .put("canvas", canvas)
            .put("display_id", finalDisplayId)
        launched?.let { AgentVirtualDisplayResultContract.addReadiness(response, it) }
        if (scheme.equals("https", ignoreCase = true)) response.put("display_uri", uriText)
        return host.addDisplaySessions(response).toString()
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()
}
