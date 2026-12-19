package io.github.mangi.nexo.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo

interface AccessibilityNodeHost {
    val platformService: AccessibilityService
    val serviceToken: Long
    fun isCurrentInstance(): Boolean
    fun windowContentGeneration(windowId: Int): Long
    fun cacheSnapshot(snapshot: NodeSnapshot)
    fun displaySize(displayId: Int = Display.DEFAULT_DISPLAY): Pair<Int, Int>?
    fun <T> runOnMainSync(block: () -> T): T?
}

data class TextWaitSample(val revision: Long, val allowShellFallback: Boolean, val match: UiNode?)

data class NodeActionResult(
    val ok: Boolean,
    val code: String = "",
    val message: String = "",
    val method: String = "",
    val clipboardWritten: Boolean = false,
    val verified: Boolean? = null,
) {
    companion object {
        fun success(method: String, verified: Boolean? = null): NodeActionResult =
            NodeActionResult(ok = true, method = method, verified = verified)

        fun failure(code: String, message: String): NodeActionResult =
            NodeActionResult(ok = false, code = code, message = message)

        fun outcomeUnknown(): NodeActionResult = failure(
            code = "ACTION_OUTCOME_UNKNOWN",
            message = "动作可能已执行，但系统未在时限内返回结果；请先重新观察，避免重复操作",
        )
    }
}

data class ScreenshotCaptureResult(
    val bitmap: Bitmap?,
    val complete: Boolean,
    val expectedWindows: Int,
    val capturedWindows: Int,
    val missingWindowIds: List<Int>,
    val failureCodes: Map<Int, Int>,
    val timedOut: Boolean,
    val criticalWindowMissing: Boolean,
) {
    val partial: Boolean get() = bitmap != null && !complete

    companion object {
        fun unavailable(): ScreenshotCaptureResult = ScreenshotCaptureResult(
            bitmap = null, complete = false, expectedWindows = 0, capturedWindows = 0,
            missingWindowIds = emptyList(), failureCodes = emptyMap(), timedOut = false, criticalWindowMissing = false,
        )

        fun blockedByUnknownWindow(expectedWindows: Int, windowIds: List<Int>): ScreenshotCaptureResult =
            ScreenshotCaptureResult(
                bitmap = null, complete = false, expectedWindows = expectedWindows, capturedWindows = 0,
                missingWindowIds = windowIds, failureCodes = emptyMap(), timedOut = false, criticalWindowMissing = true,
            )
    }
}

class NodeSnapshot(
    val id: String,
    val serviceToken: Long,
    val packageName: String,
    val windowId: Int,
    val contentGeneration: Long,
    val capturedAtElapsedMs: Long,
    val truncated: Boolean,
    internal val indexedNodes: List<IndexedNode>,
    val displayId: Int = Display.DEFAULT_DISPLAY,
    prebuiltNodes: List<UiNode>? = null,
) {
    val nodes: List<UiNode> = prebuiltNodes ?: indexedNodes.map(IndexedNode::toUiNode)

    internal fun hasUnambiguousIdentity(target: IndexedNode): Boolean {
        if (!target.hasStrongIdentity()) return false
        val hasUniqueId = target.uniqueId.isNotBlank()
        val matches = if (hasUniqueId) {
            indexedNodes.count { candidate -> candidate.uniqueId == target.uniqueId }
        } else {
            indexedNodes.count(target::sameSemanticIdentity)
        }
        return AccessibilityIdentityFreshnessPolicy.canBypassContentChange(
            hasUniqueId = hasUniqueId,
            snapshotTruncated = truncated,
            identityMatchCount = matches,
        )
    }
}

data class UiNode(
    val index: Int,
    val text: String,
    val desc: String,
    val className: String,
    val packageName: String,
    val viewId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val enabled: Boolean,
    val checked: Boolean? = null,
    val selected: Boolean = false,
    val hint: String = "",
)

data class IndexedNode(
    val index: Int,
    val node: AccessibilityNodeInfo,
    val uniqueId: String,
    val windowId: Int,
    val text: String,
    val desc: String,
    val className: String,
    val packageName: String,
    val viewId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val enabled: Boolean,
    val checked: Boolean?,
    val selected: Boolean,
    val hint: String,
    val clickTarget: NodeActionTarget?,
    val longClickTarget: NodeActionTarget?,
    val scrollTarget: NodeActionTarget?,
) {
    fun hasStrongIdentity(): Boolean = identity().strong

    fun sameSemanticIdentity(other: IndexedNode): Boolean =
        windowId == other.windowId && packageName == other.packageName &&
            className == other.className && viewId == other.viewId &&
            text == other.text && desc == other.desc

    fun identityMatches(refreshed: AccessibilityNodeInfo): Boolean =
        identity().matches(refreshed.toIdentity())

    private fun identity(): AccessibilityNodeIdentity = AccessibilityNodeIdentity(
        uniqueId, windowId, packageName, className, viewId, text, desc, password,
    )

    private fun AccessibilityNodeInfo.toIdentity(): AccessibilityNodeIdentity = AccessibilityNodeIdentity(
        uniqueId = uniqueId.orEmpty(),
        windowId = windowId,
        packageName = packageName?.toString().orEmpty(),
        className = className?.toString().orEmpty(),
        viewId = viewIdResourceName.orEmpty(),
        text = (if (isShowingHintText) "" else text?.toString().orEmpty()).take(120),
        description = contentDescription?.toString().orEmpty().take(120),
        password = isPassword,
    )

    fun toUiNode(): UiNode = UiNode(
        index, text, desc, className, packageName, viewId, bounds,
        clickable, longClickable, scrollable, focused, editable, password, enabled, checked, selected, hint,
    )
}

data class NodeActionTarget(
    val node: AccessibilityNodeInfo,
    val identity: AccessibilityNodeIdentity,
) {
    fun resolveFor(descendant: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!runCatching { node.refresh() }.getOrDefault(false)) return null
        if (!node.isVisibleToUser || !node.isEnabled) return null
        val refreshedIdentity = AccessibilityNodeIdentity(
            uniqueId = node.uniqueId.orEmpty(),
            windowId = node.windowId,
            packageName = node.packageName?.toString().orEmpty(),
            className = node.className?.toString().orEmpty(),
            viewId = node.viewIdResourceName.orEmpty(),
            text = node.text?.toString().orEmpty().take(120),
            description = node.contentDescription?.toString().orEmpty().take(120),
            password = node.isPassword,
        )
        if (!identity.matches(refreshedIdentity)) return null
        var current: AccessibilityNodeInfo? = descendant
        var depth = 0
        while (current != null && depth <= AccessibilityNodeTreeCollector.MAX_UI_TREE_DEPTH) {
            if (current == node) return node
            current = current.parent
            depth++
        }
        return null
    }

    companion object {
        fun capture(node: AccessibilityNodeInfo): NodeActionTarget = NodeActionTarget(
            node = node,
            identity = AccessibilityNodeIdentity(
                uniqueId = node.uniqueId.orEmpty(),
                windowId = node.windowId,
                packageName = node.packageName?.toString().orEmpty(),
                className = node.className?.toString().orEmpty(),
                viewId = node.viewIdResourceName.orEmpty(),
                text = node.text?.toString().orEmpty().take(120),
                description = node.contentDescription?.toString().orEmpty().take(120),
                password = node.isPassword,
            ),
        )
    }
}
