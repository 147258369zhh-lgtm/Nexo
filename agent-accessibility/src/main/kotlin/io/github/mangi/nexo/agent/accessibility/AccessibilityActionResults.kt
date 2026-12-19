package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.device.ScrollDirection

data class ClipboardReadResult(
    val ok: Boolean,
    val text: String = "",
    val code: String = "",
) {
    companion object {
        fun failure(code: String = "CLIPBOARD_UNAVAILABLE_OR_EMPTY"): ClipboardReadResult =
            ClipboardReadResult(ok = false, code = code)
    }
}

data class ScrollActionResult(
    val ok: Boolean,
    val direction: ScrollDirection,
    val moved: Boolean,
    val atBoundary: Boolean?,
    val code: String = "",
    val message: String = "",
    val method: String = "",
    val deltaX: Int? = null,
    val deltaY: Int? = null,
    val verifiedBy: String = "",
    val elapsedMs: Long = 0L,
    val targetIndex: Int? = null,
) {
    companion object {
        fun boundary(
            direction: ScrollDirection,
            method: String,
            targetIndex: Int?,
            elapsedMs: Long,
        ): ScrollActionResult = ScrollActionResult(
            ok = true, direction = direction, moved = false, atBoundary = true,
            method = method, verifiedBy = "action_list", elapsedMs = elapsedMs, targetIndex = targetIndex,
        )

        fun failure(
            direction: ScrollDirection,
            code: String,
            message: String,
            method: String = "",
            targetIndex: Int? = null,
            deltaX: Int? = null,
            deltaY: Int? = null,
            elapsedMs: Long = 0L,
        ): ScrollActionResult = ScrollActionResult(
            ok = false, direction = direction, moved = false, atBoundary = null,
            code = code, message = message, method = method,
            targetIndex = targetIndex, deltaX = deltaX, deltaY = deltaY, elapsedMs = elapsedMs,
        )
    }
}
