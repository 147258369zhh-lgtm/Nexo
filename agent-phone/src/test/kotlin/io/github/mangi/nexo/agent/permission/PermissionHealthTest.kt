package io.github.mangi.nexo.agent.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PermissionHealthTest {
    @Test fun pairingInputRetainsLeadingZeroAndUsesFirstSixDigits() {
        assertEquals("012345", normalizePairingCode("01-23 4567"))
        assertNull(normalizePairingCode("123 45"))
        assertNull(normalizePairingCode(""))
    }
}
