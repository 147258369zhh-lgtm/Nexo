package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.RunDisplaySessions
import android.content.Context
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentScreenObservationContract
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayInterventionDetector
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import kotlinx.coroutines.CancellationException
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayReadiness
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.nexo.core.AgentLogger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

class RunScreenObservations(
    override val context: Context,
    override val deviceController: RootShellDeviceController,
    private val logger: AgentLogger,
    private val isClosed: () -> Boolean,
    private val screenObservationProvider: ((AgentScreenObservationContract.Options) -> RootShellDeviceController.Observation)?,
    private val accessibilityDisconnectCount: () -> Int,
    browserRunId: String,
    sessions: RunDisplaySessions,
    virtualDisplayEnabled: () -> Boolean,
    publish: (VirtualDisplaySnapshot) -> Unit,
) : AgentDeviceInteractionHandler.Host {
    private val publishedObservation = AtomicReference(PublishedObservation())
    private val observationPlanner = AgentObservationPlanner()
    private val ocr = ScreenOcrClaims(publishedObservation, accessibilityDisconnectCount, ::isObservationDisplayCurrent)
    val display = RunDisplayState(
        browserRunId, sessions, virtualDisplayEnabled, ::clear, deviceController::updateDisplayLease, publish,
        onLost = { throw DisplayRoutingException() },
    )

    fun clear() {
        publishedObservation.set(PublishedObservation())
    }

    fun clearIfDisconnected() {
        if (publishedObservation.get().disconnectCount != accessibilityDisconnectCount()) clear()
    }

    fun <T> claimScreenshot(
        request: JSONObject,
        generation: Long,
        expectedToken: Any?,
        consume: Boolean,
        result: (PublishedObservation, String?) -> T,
    ): T = ocr.claim(request, generation, expectedToken, consume, result)

    fun isObservationDisplayCurrent(frame: PublishedObservation): Boolean =
        display.isCurrentFrame(frame.displayLease, frame.manualInputGeneration, frame.displayWidth, frame.displayHeight)

    override fun activeDisplayLease(): VirtualDisplayLease? = display.activeDisplayLease
    override fun activeDisplayId(): Int = display.currentActiveDisplayId()
    override fun displayLeaseForAction(displayId: Int): VirtualDisplayLease? = display.displayLeaseForAction(displayId)
    override fun coordinateSpace(): RootShellDeviceController.CoordinateSpace? = publishedObservation.get().coordinateSpace

    fun guiObservation(): GuiTargetInspector.Observation {
        val id = display.currentActiveDisplayId()
        val frame = publishedObservation.get()
        if (frame.disconnectCount != accessibilityDisconnectCount() || !isObservationDisplayCurrent(frame)) {
            return GuiTargetInspector.Observation(id)
        }
        return frame.forInspection(id, display.activeDisplayLease)
    }

    override fun elementObservation(
        args: JSONObject,
    ): RootShellDeviceController.ElementObservation? {
        val current = publishedObservation.get().elements ?: return null
        val requestedId = args.optString("observation_id").trim()
        return current.takeIf {
            ObservationReferencePolicy.validate(current.id, requestedId) ==
                ObservationReferencePolicy.Status.MATCH
        }
    }

    override fun observationError(args: JSONObject): String {
        val current = publishedObservation.get().elements
        val requestedId = args.optString("observation_id").trim()
        return when (ObservationReferencePolicy.validate(current?.id, requestedId)) {
            ObservationReferencePolicy.Status.NO_OBSERVATION ->
                errorResult("NO_OBSERVATION", "请先调用 observe_screen 获取 UI 节点")
            ObservationReferencePolicy.Status.ID_REQUIRED -> errorResult(
                "OBSERVATION_ID_REQUIRED",
                "节点动作必须携带同一次 observe_screen 返回的 observation_id",
            )
            ObservationReferencePolicy.Status.STALE -> errorResult(
                "STALE_OBSERVATION",
                "observation_id=$requestedId 已过期；当前为 ${current?.id}，请重新观察屏幕",
            )
            ObservationReferencePolicy.Status.MATCH -> errorResult(
                "OBSERVATION_ERROR",
                "观察快照状态异常，请重新观察屏幕",
            )
        }
    }

    fun beforeExecution(name: String, guiGeneration: Long?): AgentToolProtocol.ToolResult? {
        display.requireAccessibleDisplayIfActive()
        val virtual = if (guiGeneration != null && CanvasRoutingPolicy.isVirtualDisplay(display.activeDisplayId)) {
            display.currentDisplaySnapshot()
        } else null
        if (virtual?.needsIntervention == true && name != "release_gui") {
            clear()
            return textResult(errorResult("DISPLAY_NEEDS_INTERVENTION", "虚拟屏等待用户处理，交回后请重新观察。"))
        }
        if (virtual?.userControlling == true && name != "release_gui") {
            clear()
            return textResult(errorResult(
                "DISPLAY_USER_CONTROLLING", "用户正在操作虚拟屏，归还后请先重新观察。",
            ))
        }
        val published = publishedObservation.get()
        if (guiGeneration != null && (published.generation != guiGeneration ||
                published.disconnectCount != accessibilityDisconnectCount() ||
                virtual != null && (published.manualInputGeneration != virtual.manualInputGeneration ||
                    published.displayWidth != virtual.width || published.displayHeight != virtual.height))) {
            clear()
            if (AgentToolRequirements.requiresFreshObservation(name)) {
                return textResult(errorResult(
                    "NO_OBSERVATION", "手机操作权已变化，请先调用 observe_screen 重新观察，再操作当前页面",
                ))
            }
        }
        return null
    }

    suspend fun observeScreen(args: JSONObject, generation: Long?): AgentToolProtocol.ToolResult {
        display.selectRequestedSession(args)?.let { return textResult(it) }
        display.preservePublishedObservationUntilOwnerRejects()
        val startedAt = SystemClock.elapsedRealtime()
        val disconnectCount = accessibilityDisconnectCount()
        val options = AgentScreenObservationContract.resolve(args)
        val displayId = display.currentActiveDisplayId()
        val displayBefore = if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            val snapshot = display.refreshLaunchObservation()
                ?: throw DisplayRoutingException()
            if (snapshot.needsIntervention) return textResult(errorResult(
                "DISPLAY_NEEDS_INTERVENTION", "虚拟屏等待用户处理，交回后请重新观察。",
            ))
            if (snapshot.userControlling) return textResult(errorResult(
                "DISPLAY_USER_CONTROLLING", "用户正在操作虚拟屏，归还后请先重新观察。",
            ))
            if (snapshot.readiness !in setOf(VirtualDisplayReadiness.READY, VirtualDisplayReadiness.VIEW_ONLY)) {
                return textResult(JSONObject(errorResult(snapshot.failureReason ?: "DISPLAY_NOT_READY",
                    "虚拟屏尚未准备好；请依据 readiness 和故障码等待或处理，再重新观察，不要盲目重启。"))
                    .let { AgentVirtualDisplayResultContract.addReadiness(it, snapshot) }.toString())
            }
            snapshot
        } else null
        val observation = screenObservationProvider?.invoke(options)
            ?: deviceController.observe(
                includeScreenshot = options.includeScreenshot,
                includeUiTree = options.includeUiTree,
                maxNodes = options.maxNodes,
                displayId = displayId,
            )
        val capturedAt = SystemClock.elapsedRealtime()
        val content = JSONObject(observation.content)
        if (!content.optBoolean("ok")) return textResult(content.toString())
        val receipt = ScreenVision.prepare(observation, displayBefore != null, options)
        val frame = observation.publishable(generation, disconnectCount, displayBefore, capturedAt)
        interruption(frame)?.let {
            clear()
            return textResult(errorResult(it, "观察期间屏幕或无障碍连接发生变化，请重新观察。"))
        }
        frame.elements?.let { observationPlanner.observe(observationSignature(it, frame)) }
        intervention(frame, receipt, false)?.let { return textResult(it.toString()) }
        publishedObservation.set(frame)
        receipt.ocr?.let { content.put("ocr", it) }
        if (options.setOfMark) content.put("marks", receipt.rendered?.marks ?: org.json.JSONArray())
        logger.debug {
            "Agent local tool action=observe_screen outcome=completed " +
                "display=$displayId observation=${observation.elementObservation?.id} " +
                "nodes=${observation.elementObservation?.nodes?.size ?: 0} " +
                "image=${observation.image?.bytes ?: 0} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt} " +
                "coordinate=${observation.coordinateSpace?.summary()}"
        }
        return screenResult(display.addDisplaySessions(content), receipt)
    }

    suspend fun afterAction(action: () -> String): AgentToolProtocol.ToolResult {
        val lease = display.activeDisplayLease
        val previousRevision = lease?.takeIf { screenObservationProvider == null }?.let(deviceController::displayChangeRevision)
        val displayBefore = lease?.takeIf { display.isCurrentLease(it) }?.let { display.currentDisplaySnapshot() }
        val disconnectCount = accessibilityDisconnectCount()
        val started = SystemClock.elapsedRealtime()
        val raw = action()
        if (lease != null) {
            logger.debug { "Agent device action=virtual_input display=${lease.displayId} elapsed_ms=${SystemClock.elapsedRealtime() - started}" }
        }
        return afterAction(raw, lease, displayBefore, previousRevision, disconnectCount)
    }

    /** Only successful actions can advance a frame. A failed follow-up must never cause an action retry. */
    private suspend fun afterAction(
        raw: String,
        actionLease: VirtualDisplayLease?,
        displayBefore: VirtualDisplaySnapshot?,
        previousRevision: Long?,
        disconnectCount: Int,
    ): AgentToolProtocol.ToolResult {
        if (isClosed()) throw AgentRunCancelledException()
        val result = runCatching { JSONObject(raw) }.getOrNull()
        if (result == null) return textResult(raw)
        if (!result.optBoolean("ok")) {
            if (result.optString("code") == "ACTION_OUTCOME_UNKNOWN") {
                clear()
            }
            if (result.optString("tool") == "tap_element" && result.optString("code") == "STALE_CONTENT") {
                result.put("source_display_id", display.activeDisplayId)
                return textResult(result.toString())
            }
            return textResult(raw)
        }
        val previousFrame = publishedObservation.get()
        val before = previousFrame.elements
        val displayId = display.activeDisplayId
        if (actionLease != display.activeDisplayLease || CanvasRoutingPolicy.isVirtualDisplay(displayId) &&
            (actionLease == null || displayBefore == null || !display.isCurrentLease(actionLease))) {
            clear()
            result.put("after_observation_error", "DISPLAY_SESSION_CHANGED")
            actionLease?.let { result.put("source_session_id", it.sessionId).put("source_display_id", it.displayId) }
            return textResult(result.toString())
        }
        if (displayBefore?.userControlling == true || displayBefore?.needsIntervention == true) {
            clear()
            result.put("after_observation_error", "DISPLAY_USER_CONTROLLING")
            return textResult(result.toString())
        }
        val after = runCatching {
            screenObservationProvider?.invoke(AFTER_ACTION_OPTIONS.copy(includeScreenshot = actionLease != null)) ?: if (actionLease != null) {
                deviceController.observeVirtualDisplayAfterAction(actionLease, previousRevision, AFTER_ACTION_OPTIONS.maxNodes)
            } else {
                deviceController.observe(includeScreenshot = false, includeUiTree = true,
                    maxNodes = AFTER_ACTION_OPTIONS.maxNodes, displayId = displayId)
            }
        }.getOrElse { throwable ->
            if (throwable is CancellationException || throwable is AgentRunCancelledException ||
                throwable is InterruptedException || throwable is Error) throw throwable
            logger.debug { "Agent local tool after-action observation failed: type=${throwable.javaClass.simpleName}" }
            clear()
            result.put("after_observation_error", "SCREEN_OBSERVATION_UNAVAILABLE")
            return textResult(result.toString())
        }
        val frame = after.publishable(publishedObservation.get().generation, disconnectCount,
            displayBefore, SystemClock.elapsedRealtime())
        val receipt = ScreenVision.prepare(after, actionLease != null, AFTER_ACTION_OPTIONS)
        val error = interruption(frame)
        val elements = after.elementObservation
        if (error != null || elements == null) {
            clear()
            return textResult(result.put("after_observation_error", error ?: "UI_TREE_UNAVAILABLE").toString())
        }
        val previousSignature = before?.let { observationSignature(it, previousFrame) }
        val nextSignature = observationSignature(elements, frame)
        observationPlanner.record(nextSignature, changed = previousSignature != null && previousSignature != nextSignature)
        intervention(frame, receipt, observationPlanner.shouldBreakLoop())?.let {
            return textResult(result.put("after_observation_error", it.getString("code"))
                .put("intervention", it).toString())
        }
        publishedObservation.set(frame)
        val summary = AgentAfterActionSummary.build(before, elements, after.screenSize).put("display_id", displayId)
        if (before != null && previousSignature != nextSignature && actionLease != null) {
            if (elements.nodes.isEmpty() && before.nodes.isEmpty()) summary.put("screen_changed", true)
            deviceController.recordVerifiedInput(actionLease)
        }
        if (actionLease != null) {
            AgentVirtualDisplayResultContract.addObservation(result, receipt.ocr, summary, receipt.rendered != null)
            // Keep existing receipt keys without repeating the full tree in the model context.
            result.put("after", JSONObject().put("observation_id", elements.id).put("display_id", displayId)
                .put("screen_changed", summary.getBoolean("screen_changed")))
        } else {
            result.put("after", summary)
            receipt.ocr?.let { result.put("ocr", it) }
        }
        if (observationPlanner.shouldBreakLoop()) {
            result.put("observation_loop", true)
                .put("observation_loop_note", "连续动作没有产生可见变化；请停止重复动作，换目标或请求用户确认")
        }
        return screenResult(result, receipt)
    }

    private fun RootShellDeviceController.Observation.publishable(
        generation: Long?, disconnectCount: Int, snapshot: VirtualDisplaySnapshot?, capturedAt: Long,
    ) = PublishedObservation(
        elements = elementObservation, coordinateSpace = coordinateSpace, generation = generation,
        screenshot = image, observedAtElapsedRealtime = capturedAt, disconnectCount = disconnectCount,
        displayLease = snapshot?.lease, manualInputGeneration = snapshot?.manualInputGeneration ?: -1,
        displayWidth = snapshot?.width, displayHeight = snapshot?.height,
    )

    private fun interruption(frame: PublishedObservation): String? {
        if (isClosed()) throw AgentRunCancelledException()
        if (frame.disconnectCount != accessibilityDisconnectCount()) return "ACCESSIBILITY_OBSERVATION_INTERRUPTED"
        if (frame.displayLease?.let { !display.isCurrentLease(it) } == true) return "DISPLAY_SESSION_CHANGED"
        if (!isObservationDisplayCurrent(frame)) return "DISPLAY_OBSERVATION_INTERRUPTED"
        return null
    }

    private fun intervention(frame: PublishedObservation, receipt: ScreenVision.Receipt, stuck: Boolean): JSONObject? {
        val lease = frame.displayLease ?: return null
        val nodes = frame.elements?.nodes.orEmpty()
        val reason = VirtualDisplayInterventionDetector.detect(
            receipt.ocr?.optString("text").orEmpty(),
            nodes.joinToString("\n") { "${it.text} ${it.desc} ${it.hint}" }, stuck,
        ) ?: if (nodes.any { it.password }) VirtualDisplayInterventionReason.LOGIN else return null
        clear()
        observationPlanner.clear()
        val prompt = "虚拟屏需要您接管，处理完毕后可交回 AI 继续。"
        val paused = VirtualDisplayController.requestIntervention(reason, prompt, false, lease)
        return JSONObject().put("ok", false)
            .put("code", if (paused) "DISPLAY_NEEDS_INTERVENTION" else "DISPLAY_SESSION_CHANGED")
            .put("reason", reason.name).put("message", prompt)
    }

    private fun screenResult(content: JSONObject, receipt: ScreenVision.Receipt): AgentToolProtocol.ToolResult {
        val image = receipt.rendered?.image
        val privateData = image != null || receipt.ocr != null || content.has("observation")
        return AgentToolProtocol.ToolResult(content.toString(), listOfNotNull(image),
            sensitive = privateData, boundarySensitive = true.takeIf { privateData })
    }

    private fun observationSignature(
        observation: RootShellDeviceController.ElementObservation, frame: PublishedObservation,
    ): String = observation.nodes.joinToString("\u001f",
        prefix = "${frame.displayLease?.sessionId}|${observation.packageName}|${observation.windowId}|" +
            if (observation.nodes.isEmpty()) frame.screenshot?.reference?.hashCode().toString() else "") { node ->
        listOf(node.className, node.viewId, node.text, node.desc, node.checked, node.selected,
            node.bounds.toShortString()).joinToString("|")
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()

    private fun textResult(content: String): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(content)
}

private val AFTER_ACTION_OPTIONS = AgentScreenObservationContract.Options(
    includeScreenshot = false,
    includeUiTree = true,
    maxNodes = AgentScreenObservationContract.DEFAULT_MAX_NODES,
)
