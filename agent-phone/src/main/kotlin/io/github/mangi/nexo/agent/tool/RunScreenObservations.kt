package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.RunDisplaySessions
import android.content.Context
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentScreenObservationContract
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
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

    fun observeScreen(args: JSONObject, generation: Long?): AgentToolProtocol.ToolResult {
        display.selectRequestedSession(args)?.let { return textResult(it) }
        display.preservePublishedObservationUntilOwnerRejects()
        val startedAt = SystemClock.elapsedRealtime()
        val disconnectCount = accessibilityDisconnectCount()
        val options = AgentScreenObservationContract.resolve(args)
        val displayId = display.currentActiveDisplayId()
        val displayBefore = if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            val snapshot = display.refreshLaunchObservation()
                ?: throw DisplayRoutingException()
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
        if (disconnectCount != accessibilityDisconnectCount()) {
            return textResult(errorResult("ACCESSIBILITY_OBSERVATION_INTERRUPTED", "观察期间无障碍连接发生变化，请重新观察。"))
        }
        if (displayBefore != null) {
            val current = display.currentDisplaySnapshot()
            if (current.lease != displayBefore.lease || current.userControlling ||
                current.manualInputGeneration != displayBefore.manualInputGeneration ||
                current.width != displayBefore.width || current.height != displayBefore.height) {
                clear()
                return textResult(errorResult("DISPLAY_OBSERVATION_INTERRUPTED", "观察期间虚拟屏发生变化，请重新观察。"))
            }
        }
        publishedObservation.set(
            PublishedObservation(
                disconnectCount = disconnectCount,
                elements = observation.elementObservation,
                coordinateSpace = observation.coordinateSpace,
                generation = generation.takeIf { JSONObject(observation.content).optBoolean("ok") },
                screenshot = observation.image.takeIf {
                    (options.includeScreenshot || observation.image != null) &&
                        JSONObject(observation.content).optBoolean("ok")
                },
                observedAtElapsedRealtime = SystemClock.elapsedRealtime(),
                displayLease = displayBefore?.lease,
                manualInputGeneration = displayBefore?.manualInputGeneration ?: -1,
                displayWidth = displayBefore?.width,
                displayHeight = displayBefore?.height,
            ),
        )
        observation.elementObservation?.let { observationPlanner.record(observationSignature(it), changed = true) }
        logger.debug {
            "Agent local tool action=observe_screen outcome=completed " +
                "display=$displayId observation=${observation.elementObservation?.id} " +
                "nodes=${observation.elementObservation?.nodes?.size ?: 0} " +
                "image=${observation.image?.bytes ?: 0} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt} " +
                "coordinate=${observation.coordinateSpace?.summary()}"
        }
        return AgentToolProtocol.ToolResult(
            content = display.addDisplaySessions(JSONObject(observation.content)).toString(),
            images = listOfNotNull(observation.image)
        )
    }

    fun afterAction(action: () -> String): AgentToolProtocol.ToolResult {
        val lease = display.activeDisplayLease.takeIf { screenObservationProvider == null }
        val previousRevision = lease?.let(deviceController::displayChangeRevision)
        val started = SystemClock.elapsedRealtime()
        val raw = action()
        if (lease != null) {
            logger.debug { "Agent device action=virtual_input display=${lease.displayId} elapsed_ms=${SystemClock.elapsedRealtime() - started}" }
        }
        return afterAction(raw, previousRevision.takeIf { lease == display.activeDisplayLease })
    }

    /**
     * 成功的 GUI 动作附带一次轻量观察：只读 UI 树、不截图，节点数减半。
     * 模型据此确认动作生效并直接用新的 observation_id 继续操作，不必再单独 observe_screen；
     * 失败或结果未知的动作不附带，保持"先重新观察"的既有约束。
     */
    @JvmOverloads
    private fun afterAction(raw: String, previousRevision: Long? = null): AgentToolProtocol.ToolResult {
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
        val before = publishedObservation.get().elements
        val disconnectCount = accessibilityDisconnectCount()
        val actionLease = display.activeDisplayLease
        val displayId = display.activeDisplayId
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId) &&
            (actionLease == null || !display.isCurrentLease(actionLease))) {
            clear()
            result.put("after_observation_error", "DISPLAY_SESSION_CHANGED")
            actionLease?.let { result.put("source_session_id", it.sessionId).put("source_display_id", it.displayId) }
            return textResult(result.toString())
        }
        val displayBefore = actionLease?.let { display.currentDisplaySnapshot() }
        if (displayBefore?.userControlling == true) {
            clear()
            result.put("after_observation_error", "DISPLAY_USER_CONTROLLING")
            return textResult(result.toString())
        }
        val after = runCatching {
            screenObservationProvider?.invoke(AFTER_ACTION_OPTIONS) ?: if (actionLease != null) {
                deviceController.observeVirtualDisplayAfterAction(actionLease, previousRevision, AFTER_ACTION_OPTIONS.maxNodes)
            } else {
                deviceController.observe(includeScreenshot = false, includeUiTree = true,
                    maxNodes = AFTER_ACTION_OPTIONS.maxNodes, displayId = displayId)
            }
        }.getOrElse { throwable ->
            logger.debug { "Agent local tool after-action observation failed: type=${throwable.javaClass.simpleName}" }
            clear()
            result.put("after_observation_error", "SCREEN_OBSERVATION_UNAVAILABLE")
            return textResult(result.toString())
        }
        if (disconnectCount != accessibilityDisconnectCount()) {
            clear()
            result.put("after_observation_error", "ACCESSIBILITY_OBSERVATION_INTERRUPTED")
            return textResult(result.toString()) // 动作已成功，不因后续观察失败诱发模型重放。
        }
        if (actionLease != null && !display.isCurrentLease(actionLease)) {
            clear()
            result.put("after_observation_error", "DISPLAY_SESSION_CHANGED")
            return textResult(result.toString())
        }
        if (displayBefore != null) {
            val current = display.currentDisplaySnapshot()
            if (current.userControlling || current.manualInputGeneration != displayBefore.manualInputGeneration ||
                current.width != displayBefore.width || current.height != displayBefore.height) {
                clear()
                result.put("after_observation_error", "DISPLAY_OBSERVATION_INTERRUPTED")
                return textResult(result.toString())
            }
        }
        val elements = after.elementObservation ?: run {
            if (actionLease == null) return textResult(raw)
            clear()
            result.put("after_observation_error", "UI_TREE_UNAVAILABLE")
            return textResult(result.toString())
        }
        // 新快照取代动作前的快照：旧 index 在界面变化后本就不可靠，继续保留只会让模型误用。
        publishedObservation.set(publishedObservation.get().copy(
            elements = elements,
            displayLease = actionLease.takeIf { CanvasRoutingPolicy.isVirtualDisplay(displayId) },
            screenshot = null,
            observedAtElapsedRealtime = 0L,
        ))
        val previousSignature = before?.let(::observationSignature)
        val nextSignature = observationSignature(elements)
        observationPlanner.record(nextSignature, changed = previousSignature != nextSignature)
        val summary = AgentAfterActionSummary.build(before, elements, after.screenSize)
        if (before != null && previousSignature != nextSignature && actionLease != null) {
            deviceController.recordVerifiedInput(actionLease)
        }
        result.put("after", summary.put("display_id", displayId))
        if (observationPlanner.shouldBreakLoop()) {
            result.put("observation_loop", true)
                .put("observation_loop_note", "连续动作没有产生可见变化；请停止重复动作，换目标或请求用户确认")
        }
        return textResult(result.toString())
    }

    private fun observationSignature(observation: RootShellDeviceController.ElementObservation): String =
        observation.nodes.joinToString("\u001f") { node ->
            listOf(node.className, node.viewId, node.text, node.desc, node.bounds.toShortString()).joinToString("|")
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
    maxNodes = 30,
)
