package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.agent.device.LauncherAppCatalog
import io.github.mangi.nexo.agent.device.LauncherAppInfo
import android.view.Display
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.nexo.core.AgentLogger
import org.json.JSONArray
import org.json.JSONObject

/** Routes app, URI and user handoff requests against one run's display and observation state. */
class RunDisplayTools(
    private val context: Context,
    private val browserRunId: String,
    private val display: RunDisplayState,
    private val clearObservation: () -> Unit,
    private val requireContext: () -> Context,
    private val rootAvailable: () -> Boolean,
    private val virtualDisplayEnabled: () -> Boolean,
    private val lsposedAvailable: () -> Boolean,
    private val foregroundPackage: () -> String?,
    private val resolvesActivity: (Context, Intent) -> Boolean,
    private val controller: VirtualDisplayController,
    private val apps: LauncherAppCatalog,
    private val logger: AgentLogger,
    private val ensureOpen: () -> Unit = {},
) : AgentLaunchAppHandler.Host, AgentOpenUriHandler.Host, AgentPresentToUserHandler.Host {
    private val launch = AgentLaunchAppHandler(this)
    private val open = AgentOpenUriHandler(this)
    private val present = AgentPresentToUserHandler(this)

    fun launchApp(args: JSONObject): String = synchronized(display) {
        ensureOpen()
        clearObservation()
        launch.execute(args)
    }

    fun openUri(args: JSONObject): String = synchronized(display) {
        ensureOpen()
        clearObservation()
        open.execute(args)
    }

    fun presentToUser(args: JSONObject): String = synchronized(display) {
        ensureOpen()
        clearObservation()
        present.execute(args)
    }

    override fun selectRequestedSessionError(args: JSONObject): String? = display.selectRequestedSession(args)
    override fun currentDisplaySnapshot(): VirtualDisplaySnapshot = display.currentDisplaySnapshot()
    override fun activeDisplayId(): Int = display.activeDisplayId
    override fun handoffToMainDisplay(): Boolean = controller.handoffToMainDisplay(
        context,
        rootAvailable,
        ownerRunId = browserRunId,
        lease = display.reacquireActiveDisplayLease(),
    )
    override fun clearPublishedObservation() { clearObservation() }
    override fun selectMainDisplayAndReleaseLease() {
        display.selectMainDisplay()
    }
    override fun addDisplaySessions(result: JSONObject): JSONObject = display.addDisplaySessions(result)

    override fun requestVirtualDisplayIntervention(
        lease: VirtualDisplayLease,
        reason: VirtualDisplayInterventionReason,
        prompt: String,
        handoffToMainSuggested: Boolean,
    ): Boolean = controller.requestIntervention(reason, prompt, handoffToMainSuggested, lease)

    override fun requireLaunchContext(): Context = requireContext()
    override fun additionalSessionAvailable(): Boolean = controller.additionalSessionAvailable(browserRunId)
    override fun canResolveActivity(context: Context, intent: Intent): Boolean = resolvesActivity(context, intent)
    override fun resolvedPackage(context: Context, intent: Intent): String? =
        context.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
    override fun hasActiveVirtualDisplay(): Boolean = display.currentDisplaySnapshot().active
    override fun reacquireActiveDisplayLease(): VirtualDisplayLease? = display.reacquireActiveDisplayLease()
    override fun launchOnVirtualDisplay(
        context: Context,
        intent: Intent,
        targetLabel: String,
        lease: VirtualDisplayLease?,
        newSession: Boolean,
    ): VirtualDisplayLaunchResult = controller.openUriOnVirtualDisplay(
        context = context,
        intent = intent,
        targetLabel = targetLabel,
        rootAvailable = rootAvailable,
        ownerRunId = browserRunId,
        lease = lease,
        newSession = newSession,
    )
    override fun finishVirtualLaunch(
        result: VirtualDisplayLaunchResult,
        previous: VirtualDisplayLease?,
    ): VirtualDisplaySnapshot? = display.finishVirtualLaunch(result, previous)
    override fun startOnMainDisplay(context: Context, intent: Intent): Int {
        context.startActivity(intent)
        display.selectMainDisplay()
        return Display.DEFAULT_DISPLAY
    }
    override fun logUriStarted(canvas: String, displayId: Int) {
        logger.info("Agent local tool action=open_uri outcome=started canvas=$canvas")
    }

    override fun candidatesJson(apps: List<LauncherAppInfo>): JSONArray = apps.toJsonArray()
    override fun launchIntent(context: Context, packageName: String): Intent? = context.packageManager.getLaunchIntentForPackage(packageName)
    override fun launchOnVirtualDisplay(
        context: Context,
        app: LauncherAppInfo,
        intent: Intent,
        lease: VirtualDisplayLease?,
        newSession: Boolean,
    ): VirtualDisplayLaunchResult = controller.launchAppOnVirtualDisplay(
        context = context,
        packageName = app.packageName,
        appName = app.appName,
        launchIntent = intent,
        rootAvailable = rootAvailable,
        ownerRunId = browserRunId,
        lease = lease,
        newSession = newSession,
    )
    override fun logAppStarted(canvas: String, displayId: Int) {
        logger.info("Agent local tool action=launch_app outcome=started canvas=$canvas display=$displayId")
    }

    override fun planDisplayLaunch(
        requested: CanvasRoutingPolicy.RequestedDisplay,
        targetPackage: String?,
        virtualSessionRequested: Boolean,
    ): CanvasRoutingPolicy.LaunchPlan {
        return CanvasRoutingPolicy.planLaunch(
            enabled = virtualDisplayEnabled(),
            backendAvailable = controller.isBackendAvailable(rootAvailable(), lsposedAvailable()),
            requested = requested,
            keepVirtual = virtualSessionRequested || CanvasRoutingPolicy.isVirtualDisplay(display.activeDisplayId),
            targetPackage = targetPackage,
            foregroundPackage = foregroundPackage(),
            ownPackage = requireContext().packageName,
        )
    }

    override fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot?): String {
        val marker = "Virtual display tool failed: code=$code state=${snapshot?.readiness?.name ?: "NO_SESSION"}"
        logger.warn(marker)
        return AgentVirtualDisplayResultContract.failure(code, snapshot)
    }

    override fun findAppByPackage(packageName: String): LauncherAppInfo? =
        apps.findByPackage(requireContext(), packageName)

    override fun findAppsByName(query: String, includeSystem: Boolean): List<LauncherAppInfo> =
        apps.search(requireContext(), query, includeSystem)

    fun searchApps(args: JSONObject): String = searchLauncherApps(args, ::findAppsByName)
}

internal fun searchLauncherApps(
    args: JSONObject,
    findAppsByName: (String, Boolean) -> List<LauncherAppInfo>,
): String {
    val query = args.optString("query").trim()
    if (query.isBlank()) {
        return errorResult("INVALID_ARGUMENT", "query 不能为空")
    }
    val includeSystem = args.optBoolean("include_system", false)
    val limit = args.optInt("limit", 10).coerceIn(1, 20)
    val apps = findAppsByName(query, includeSystem).take(limit)
    return JSONObject()
        .put("ok", true)
        .put("tool", "search_apps")
        .put("query", query)
        .put("apps", apps.toJsonArray())
        .toString()
}

private fun List<LauncherAppInfo>.toJsonArray(): JSONArray =
    JSONArray().also { array ->
        forEach { app ->
            array.put(
                JSONObject()
                    .put("app_name", app.appName)
                    .put("package_name", app.packageName)
                    .put("is_system_app", app.isSystemApp)
            )
        }
    }

private fun errorResult(code: String, message: String): String =
    JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)
        .toString()
