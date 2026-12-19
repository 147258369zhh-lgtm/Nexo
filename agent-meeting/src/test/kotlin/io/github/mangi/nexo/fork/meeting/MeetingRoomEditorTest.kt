package io.github.mangi.nexo.fork.meeting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MeetingRoomEditorTest {
    @Test fun temporaryHostRoundTripsOnlyWhenBothFieldsAreValid() {
        val host = MeetingHostOverride("lead", "summarize")
        assertEquals(host, MeetingHostOverride.decode(host.encode()))
        assertNull(MeetingHostOverride.decode(host.copy(instruction = " ").encode()))
        assertNull(MeetingHostOverride.decode(host.copy(displayName = "x".repeat(81)).encode()))
        assertNull(MeetingHostOverride.decode(host.copy(instruction = "x".repeat(16001)).encode()))
    }
}
