package io.github.mangi.nexo.agent.tool

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolPermissionGateTest {
    @Test
    fun devicePermissionChangesTakeEffectOnTheNextCheck() {
        var directAllowed = false
        var sensitiveReadAllowed = false
        val gate = AgentToolPermissionGate(
            rootAvailable = { false },
            directEnabled = { directAllowed },
            sensitiveReadEnabled = { sensitiveReadAllowed },
            sensitiveActionEnabled = { false },
            memoryPermissionError = { null },
        )

        val direct = requireNotNull(gate.deviceError("device_status"))
        assertEquals("DEVICE_DIRECT_TOOLS_DISABLED", JSONObject(direct.content).getString("code"))
        assertFalse(direct.sensitive)
        directAllowed = true
        assertNull(gate.deviceError("device_status"))

        val denied = requireNotNull(gate.deviceError("get_current_location"))
        assertEquals("DEVICE_SENSITIVE_READ_TOOLS_DISABLED", JSONObject(denied.content).getString("code"))
        assertTrue(denied.sensitive)
        sensitiveReadAllowed = true
        assertNull(gate.deviceError("get_current_location"))
    }
}
