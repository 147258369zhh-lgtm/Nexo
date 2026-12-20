package io.github.mangi.nexo.agent.accessibility

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AccessibilityConnectionHistoryTest {
    @Test
    fun previousConnectedProcessWithoutDisconnectIsReportedAsUnclassifiedExit() {
        val recovered = recoverPreviousProcessState(
            wasConnected = true,
            disconnectCount = 4,
            previousReason = AccessibilityDisconnectReason.UNBOUND,
            nowElapsedMs = 123_456L,
        )
        assertFalse(recovered.connected)
        assertEquals(5, recovered.disconnectCount)
        assertEquals(123_456L, recovered.lastDisconnectedAtMs)
        assertEquals(AccessibilityDisconnectReason.PROCESS_EXIT_UNREPORTED, recovered.lastDisconnectReason)
    }

    @Test
    fun previousDisconnectedProcessPreservesKnownReasonAndCount() {
        val recovered = recoverPreviousProcessState(
            wasConnected = false,
            disconnectCount = 2,
            previousReason = AccessibilityDisconnectReason.DESTROYED,
            nowElapsedMs = 123_456L,
        )
        assertFalse(recovered.connected)
        assertEquals(2, recovered.disconnectCount)
        assertEquals(AccessibilityDisconnectReason.DESTROYED, recovered.lastDisconnectReason)
        assertEquals(null, recovered.lastDisconnectedAtMs)
    }

    @Test fun historyCarriesBootAndDisconnectStateWithoutInventingMissingTimestamps() {
        val state = AccessibilityConnectionHistory(false, 42L, 57L, 0, 3, AccessibilityDisconnectReason.UNBOUND)
        val encoded = AgentAccessibilityBridgeCodec.encodeHistory(state)
        assertEquals(state, AgentAccessibilityBridgeCodec.decodeHistory(JSONObject(encoded.toString())))
        val legacy = JSONObject().put("lastDisconnectReason", "FUTURE").put("lastConnectedAtMs", JSONObject.NULL)
        assertEquals(AccessibilityConnectionHistory(), AgentAccessibilityBridgeCodec.decodeHistory(legacy))
        assertNull(AgentAccessibilityBridgeCodec.decodeHistory(legacy).connectionBootCount)
    }
}
