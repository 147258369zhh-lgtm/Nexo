package io.github.mangi.nexo.agent.device

import io.github.mangi.nexo.agent.device.privileged.PrivilegedRpcFraming
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbEndpointPolicy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentDeviceModuleTest {
    @Test
    fun privilegedRpcFramingAndEndpointPolicyWorkCleanly() {
        val token = PrivilegedRpcFraming.generateTokenHex()
        assertEquals(64, token.length)
        assertTrue(PrivilegedRpcFraming.constantTimeTokenEquals(token, token))
        assertFalse(PrivilegedRpcFraming.constantTimeTokenEquals(token, "wrong"))

        val out = ByteArrayOutputStream()
        val payload = "{\"op\":\"ping\"}".toByteArray(Charsets.UTF_8)
        PrivilegedRpcFraming.writeFrame(out, payload)
        val decoded = PrivilegedRpcFraming.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals("{\"op\":\"ping\"}", decoded?.toString(Charsets.UTF_8))

        assertTrue(WirelessAdbEndpointPolicy.serviceMatchesDeviceGuid("adb-guid-123", "adb-guid"))
        assertFalse(WirelessAdbEndpointPolicy.serviceMatchesDeviceGuid("other-guid", "adb-guid"))
    }
}
