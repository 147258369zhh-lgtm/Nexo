package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.device.ScrollDirection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccessibilityActionReceiptTest {
    private val codec = AgentAccessibilityBridgeCodec

    @Test fun onlyCompleteFailureReceiptsCanPermitFallback() {
        val rejected = NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "rejected")
        fun encoded() = codec.encodeNodeActionResult(rejected)
        assertEquals(rejected, codec.decodeNodeActionResult(encoded()))
        for (key in listOf("ok", "code", "method", "message", "clipboardWritten")) {
            assertNull(codec.decodeNodeActionResult(encoded().apply { remove(key) }))
        }
        assertNull(codec.decodeNodeActionResult(encoded().put("ok", "false")))
        assertNull(codec.decodeNodeActionResult(encoded().put("code", "")))
        assertNull(codec.decodeNodeActionResult(encoded().put("verified", JSONObject.NULL)))
        assertNull(codec.decodeNodeActionResult(encoded().put("method", "GESTURE_TAP")))
        assertNull(codec.decodeNodeActionResult(encoded().put("ok", true)))
    }

    @Test fun scrollReceiptsRejectCoercionOverflowAndInvalidDirection() {
        val result = ScrollActionResult.boundary(ScrollDirection.UP, "", 7, 42L)
        fun encoded() = JSONObject(codec.encodeScrollActionResult(result).toString())
        assertEquals(result, codec.decodeScrollActionResult(encoded()))
        assertNull(codec.decodeScrollActionResult(encoded().put("targetIndex", 4294967303L)))
        assertNull(codec.decodeScrollActionResult(encoded().put("moved", "false")))
        assertNull(codec.decodeScrollActionResult(encoded().put("direction", "unknown")))
        assertNull(codec.decodeScrollActionResult(encoded().put("atBoundary", false)))
        assertNull(codec.decodeScrollActionResult(encoded().put("elapsedMs", -1)))
    }
}
