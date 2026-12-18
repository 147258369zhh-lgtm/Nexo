package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.policy.NativeBackendLabelPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeBackendLabelPolicyTest {
    @Test
    fun trimsAndFoldsKnownBackendNamesWithExistingPriority() {
        assertEquals("npu", NativeBackendLabelPolicy.normalize(" Hexagon QNN GPU "))
        assertEquals("npu", NativeBackendLabelPolicy.normalize("QNN GPU"))
        assertEquals("gpu", NativeBackendLabelPolicy.normalize(" OpenCL GPU "))
        assertEquals("cpu-6", NativeBackendLabelPolicy.normalize(" CPU-6 "))
    }

    @Test
    fun unknownAndBlankBackendsKeepExistingFallbacks() {
        assertEquals("mystery-accelerator", NativeBackendLabelPolicy.normalize(" Mystery-Accelerator "))
        assertEquals("unknown", NativeBackendLabelPolicy.normalize(" \t "))
    }
}
