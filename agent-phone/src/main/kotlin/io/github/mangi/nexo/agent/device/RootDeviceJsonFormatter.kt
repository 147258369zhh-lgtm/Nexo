package io.github.mangi.nexo.agent.device

import io.github.mangi.nexo.agent.accessibility.ScrollActionResult
import io.github.mangi.nexo.agent.accessibility.NodeActionResult
import io.github.mangi.nexo.agent.accessibility.NodeSnapshot
import io.github.mangi.nexo.agent.accessibility.UiNode as AccessibilityUiNode
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON formatting and DTO mapping helpers extracted from [RootShellDeviceController].
 */
internal object RootDeviceJsonFormatter {

    fun observationJson(
        displayId: Int,
        isVirtual: Boolean,
        virtualCapabilitySnapshot: VirtualDisplaySnapshot?,
        focusLease: VirtualDisplayLease?,
        verifiedInputLease: VirtualDisplayLease?,
        focusSnapshot: VirtualDisplaySnapshot?,
        display: Pair<Int, Int>,
        accessibilityAvailable: Boolean,
        observedPackage: String?,
        coordinateSpace: RootShellDeviceController.CoordinateSpace?,
        focus: JSONObject,
        elementObservation: RootShellDeviceController.ElementObservation?,
        nodes: List<RootShellDeviceController.UiNode>,
        capture: ScreenCapture,
        image: AgentToolProtocol.ModelImage?,
    ): String {
        val json = JSONObject()
            .put("ok", true)
            .put("tool", "observe_screen")
            .put(
                "canvas",
                if (isVirtual) {
                    CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY.wireName
                } else {
                    CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName
                },
            )
            .put("display_id", displayId)
            .put(
                "virtual_display_capability",
                if (isVirtual) {
                    val snapshot = requireNotNull(virtualCapabilitySnapshot)
                    JSONObject()
                        .put("flag_profile", snapshot.flagProfile.wireValue)
                        .put("application_window_focus_observed", snapshot.hasObservedApplicationWindowFocus)
                        .put("input_acceptance_verified", focusLease != null && verifiedInputLease == focusLease)
                        .put("focus_status", focusSnapshot?.focusObservation?.wireValue ?: "unavailable")
                        .put("focus_observed_at_elapsed_ms", focusSnapshot?.focusObservedAtElapsedMs ?: 0L)
                        .put("focus_session_id", focusSnapshot?.sessionId.orEmpty())
                        .put("frame_health", snapshot.failureReason ?: "healthy")
                } else {
                    JSONObject.NULL
                },
            )
            .put("screen", JSONObject().put("width", display.first).put("height", display.second))
            .put(
                "accessibility",
                JSONObject()
                    .put("available", accessibilityAvailable)
                    .put("package", observedPackage.orEmpty())
                    .put(
                        "note",
                        if (accessibilityAvailable) {
                            "节点来自无障碍服务，支持 tap_element、type_text、scroll_element 等稳定节点动作"
                        } else {
                            "无障碍服务未启用，节点来自 uiautomator；坐标工具会回退到 Root Shell"
                        },
                    ),
            )
            .put("coordinate_contract", coordinateContractJson(coordinateSpace))
            .put("focus", focus)
            .put("observation_id", elementObservation?.id ?: JSONObject.NULL)
            .put("observation_source", elementObservation?.source?.wireName ?: JSONObject.NULL)
            .put("window_id", elementObservation?.windowId ?: JSONObject.NULL)
            .put("node_limit", elementObservation?.maxNodes ?: 0)
            .put("ui_tree_truncated", elementObservation?.truncated ?: false)
            .put("ui_nodes", uiNodesJsonArray(nodes, display))
            .put(
                "screenshot",
                if (image == null) {
                    capture.toJson().put("attached", false)
                } else {
                    capture.toJson()
                        .put("attached", true)
                        .put("mime_type", image.mimeType)
                        .put("bytes", image.bytes)
                        .put("width", image.width)
                        .put("height", image.height)
                },
            )
        return json.toString()
    }

    private fun coordinateContractJson(space: RootShellDeviceController.CoordinateSpace?): JSONObject =
        if (space == null) {
            JSONObject()
                .put("note", "坐标工具必须显式填写 coordinate_space：ui_nodes 的 center/bounds 用 screen；本次未附图")
        } else {
            JSONObject()
                .put("recommended_coordinate_space", "normalized")
                .put(
                    "screenshot",
                    JSONObject()
                        .put("width", space.screenshotWidth)
                        .put("height", space.screenshotHeight),
                )
                .put(
                    "screen",
                    JSONObject()
                        .put("width", space.screenWidth)
                        .put("height", space.screenHeight),
                )
                .put(
                    "scale_to_screen",
                    JSONObject()
                        .put("x", space.screenWidth.toDouble() / space.screenshotWidth)
                        .put("y", space.screenHeight.toDouble() / space.screenshotHeight),
                )
                .put(
                    "note",
                    "看截图定位用 normalized（0–999，相对整屏），不受模型侧图片缩放影响；ui_nodes 的 center/bounds 用 screen",
                )
        }

    fun uiNodesJsonArray(
        nodes: List<RootShellDeviceController.UiNode>,
        screenSize: Pair<Int, Int>,
    ): JSONArray = JSONArray().also { array ->
        nodes.forEach { node -> array.put(uiNodeToJson(node, screenSize)) }
    }

    fun uiNodeToJson(
        node: RootShellDeviceController.UiNode,
        screenSize: Pair<Int, Int>,
    ): JSONObject = JSONObject()
        .put("index", node.index)
        .put("text", node.text)
        .put("desc", node.desc)
        .put("class", node.className)
        .put("package", node.packageName)
        .put("view_id", node.viewId)
        .put("bounds", node.bounds.toShortString())
        .put("clickable", node.clickable)
        .put("long_clickable", node.longClickable)
        .put("scrollable", node.scrollable)
        .put("focused", node.focused)
        .put("editable", node.editable)
        .put("password", node.password)
        .put("enabled", node.enabled)
        .apply {
            if (node.centerX in 0 until screenSize.first && node.centerY in 0 until screenSize.second) {
                put("center", JSONObject().put("x", node.centerX).put("y", node.centerY))
            }
            node.checked?.let { put("checked", it) }
            if (node.selected) put("selected", true)
            if (node.hint.isNotBlank()) put("hint", node.hint)
        }

    fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message.take(240))
            .toString()

    fun accessibilityUnavailable(): String = errorJson(
        "ACCESSIBILITY_UNAVAILABLE",
        "Nexo 无障碍服务未连接；请开启服务后重新观察屏幕",
    )

    fun rootRequired(): String = errorJson("ROOT_REQUIRED", "此操作需要设备 Root 权限")

    fun leaseRejectionJson(tool: String, expectedLease: VirtualDisplayLease?): String =
        when (VirtualDisplayController.leaseRejectionCode(expectedLease)) {
            "DISPLAY_VIEW_ONLY" -> errorJson(
                "DISPLAY_VIEW_ONLY",
                "当前虚拟屏处于只读截帧模式（缺少触控权限）；请先开启 Root 或系统辅助保护后再试",
            )
            "DISPLAY_NEEDS_INTERVENTION" -> errorJson(
                "DISPLAY_NEEDS_INTERVENTION",
                "虚拟屏正在等待用户介入处理；$tool 未发送，请待用户完成后继续",
            )
            "DISPLAY_USER_CONTROLLING" -> errorJson("DISPLAY_USER_CONTROLLING", "用户正在操作虚拟屏；$tool 未发送")
            else -> expiredDisplayLease(tool)
        }

    fun expiredDisplayLease(tool: String): String = errorJson(
        "DISPLAY_LEASE_EXPIRED",
        "虚拟屏操作所属会话已变化；$tool 未发送，请重新观察后再操作。",
    )

    fun displayOwnedByAnotherRun(): String = errorJson(
        "DISPLAY_OWNED_BY_ANOTHER_RUN",
        "虚拟屏正由另一个运行使用；本次未观察或操作该屏幕，请等待该运行结束。",
    )

    fun scrollErrorJson(
        tool: String,
        direction: ScrollDirection?,
        code: String,
        message: String,
    ): String = JSONObject()
        .put("ok", false)
        .put("tool", tool)
        .put("direction", direction?.name?.lowercase() ?: JSONObject.NULL)
        .put("moved", false)
        .put("at_boundary", JSONObject.NULL)
        .put("code", code)
        .put("message", message.take(240))
        .toString()

    fun nodeActionJson(
        tool: String,
        result: NodeActionResult,
    ): String {
        val json = JSONObject()
            .put("ok", result.ok)
            .put("tool", tool)
            .put("executor", "accessibility")
        if (result.method.isNotBlank()) json.put("method", result.method)
        if (result.clipboardWritten) json.put("clipboard_written", true)
        result.verified?.let { verified -> json.put("verified", verified) }
        if (!result.ok) {
            json
                .put("code", result.code)
                .put("message", result.message.take(240))
        }
        return json.toString()
    }

    fun scrollActionJson(
        tool: String,
        result: ScrollActionResult,
    ): String {
        val json = JSONObject()
            .put("ok", result.ok)
            .put("tool", tool)
            .put("direction", result.direction.name.lowercase())
            .put("moved", result.moved)
            .put("at_boundary", result.atBoundary ?: JSONObject.NULL)
            .put("executor", "accessibility")
            .put("method", result.method)
            .put("verified_by", result.verifiedBy)
            .put("elapsed_ms", result.elapsedMs)
        result.deltaX?.let { json.put("delta_x", it) }
        result.deltaY?.let { json.put("delta_y", it) }
        result.targetIndex?.let { json.put("target_index", it) }
        if (!result.ok) {
            json
                .put("code", result.code)
                .put("message", result.message.take(240))
        }
        return json.toString()
    }

    fun bridgeOutcomeUnknown(tool: String): String = JSONObject(
        nodeActionJson(tool, NodeActionResult.outcomeUnknown()),
    ).put("executor", "virtual_display_rpc").toString()

    fun okJson(tool: String, executor: String): String =
        JSONObject()
            .put("ok", true)
            .put("tool", tool)
            .put("executor", executor)
            .toString()

    fun rewriteTool(rawJson: String, tool: String): String =
        runCatching { JSONObject(rawJson).put("tool", tool).toString() }.getOrDefault(rawJson)

    fun toElementObservation(
        snapshot: NodeSnapshot,
        maxNodes: Int,
    ): RootShellDeviceController.ElementObservation = RootShellDeviceController.ElementObservation(
        id = snapshot.id,
        source = RootShellDeviceController.ElementSource.ACCESSIBILITY,
        packageName = snapshot.packageName,
        windowId = snapshot.windowId,
        nodes = snapshot.nodes.map(::toUiNode),
        maxNodes = maxNodes,
        truncated = snapshot.truncated,
        accessibilitySnapshot = snapshot,
    )

    fun toUiNode(node: AccessibilityUiNode): RootShellDeviceController.UiNode =
        RootShellDeviceController.UiNode(
            index = node.index,
            text = node.text,
            desc = node.desc,
            className = node.className,
            packageName = node.packageName,
            viewId = node.viewId,
            bounds = node.bounds,
            clickable = node.clickable,
            longClickable = node.longClickable,
            scrollable = node.scrollable,
            focused = node.focused,
            editable = node.editable,
            password = node.password,
            enabled = node.enabled,
            checked = node.checked,
            selected = node.selected,
            hint = node.hint,
        )
}
