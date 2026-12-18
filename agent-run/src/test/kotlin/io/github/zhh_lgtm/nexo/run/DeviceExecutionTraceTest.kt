package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

class DeviceExecutionTraceTest {
    @Test
    fun observationsAreDeduplicatedInFirstObservedOrderAndSnapshotIsIsolated() {
        val trace = DeviceExecutionTrace()
        trace.record(DeviceExecutionChannel.ROOT, DeviceExecutionStage.ROOT_VERIFIED)
        trace.record(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.SERVICE_ENTERED)
        trace.record(DeviceExecutionChannel.ROOT, DeviceExecutionStage.ROOT_VERIFIED)

        val snapshot = trace.snapshot()
        assertEquals(
            listOf(
                DeviceExecutionTrace.Observation(DeviceExecutionChannel.ROOT, DeviceExecutionStage.ROOT_VERIFIED),
                DeviceExecutionTrace.Observation(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.SERVICE_ENTERED),
            ),
            snapshot,
        )
        assertNotSame(snapshot, trace.snapshot())
        assertEquals("wireless_adb", DeviceExecutionChannel.WIRELESS_ADB.wireName)
        assertEquals("reply_received", DeviceExecutionStage.REPLY_RECEIVED.wireName)
    }
}
