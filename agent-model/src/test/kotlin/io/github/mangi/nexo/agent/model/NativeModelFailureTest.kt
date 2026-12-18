package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeModelFailureTest {
    @Test
    fun cooldownUsesRecordedTimeThenCrashTimeAndExpiresAtTheExactBoundary() {
        val failure = failure(recordedAt = 100L, lastCrashAt = 50L)
        assertTrue(failure.isWithinCooldown(100L + NativeModelFailurePolicy.FAILURE_COOLDOWN_MS - 1L))
        assertFalse(failure.isWithinCooldown(100L + NativeModelFailurePolicy.FAILURE_COOLDOWN_MS))
        assertTrue(failure(recordedAt = 0L, lastCrashAt = 100L).isWithinCooldown(101L))
        assertTrue(failure(recordedAt = 0L, lastCrashAt = 0L).isWithinCooldown(1L))
        assertFalse(failure(consecutiveCount = 0).isWithinCooldown(101L))
    }

    @Test
    fun matchingRequiresModelEngineRuntimeAndOptionallyBackend() {
        val probe = NativeModelFailureProbe(
            modelSha256 = "sha-a",
            engine = NativeModelEngine.LLAMA_CPP,
            runtimeId = "0.9.2/123/llama.cpp@iris-2.4.5",
            backend = "gpu",
        )
        val base = failure()

        assertTrue(base.matches(probe, includeBackend = true))
        assertFalse(base.matches(probe.copy(modelSha256 = "sha-b"), includeBackend = true))
        assertFalse(base.matches(probe.copy(engine = NativeModelEngine.MNN), includeBackend = true))
        assertFalse(base.matches(probe.copy(runtimeId = "new-runtime"), includeBackend = true))
        assertFalse(base.matches(probe.copy(backend = "cpu-6"), includeBackend = true))
        assertTrue(base.matches(probe.copy(backend = "cpu-6"), includeBackend = false))
    }

    @Test
    fun sameNativeRuntimeKeepsGpuFallbackAcrossApplicationVersionsOnly() {
        val previous = failure(runtimeId = "0.7.14-debug/2026111707/llama.cpp@iris-2.4.5")
        val currentProbe = NativeModelFailureProbe(
            modelSha256 = "sha-a",
            engine = NativeModelEngine.LLAMA_CPP,
            runtimeId = "0.9.2/123/llama.cpp@iris-2.4.5",
            backend = "gpu",
        )

        assertTrue(previous.matches(currentProbe, includeBackend = true, sameNativeRuntime = true))
        assertFalse(
            previous.matches(
                currentProbe.copy(engine = NativeModelEngine.MNN),
                includeBackend = true,
                sameNativeRuntime = true,
            ),
        )
        assertTrue(
            previous.matches(
                currentProbe.copy(runtimeId = "0.9.2/123/llama.cpp@new-native"),
                includeBackend = true,
                sameNativeRuntime = true,
            ),
        )
    }

    @Test
    fun backendLabelsKeepExistingPaddedText() {
        assertEquals(" GPU ", failure(backend = "gpu").backendLabel())
        assertEquals(" NPU ", failure(backend = "npu-qnn").backendLabel())
        assertEquals(" CPU ", failure(backend = "cpu-6").backendLabel())
    }

    private fun failure(
        recordId: String = "record-a",
        modelSha256: String = "sha-a",
        engine: NativeModelEngine = NativeModelEngine.LLAMA_CPP,
        backend: String = "gpu",
        runtimeId: String = "0.9.2/123/llama.cpp@iris-2.4.5",
        consecutiveCount: Int = 1,
        lastCrashAt: Long = 100L,
        recordedAt: Long = lastCrashAt,
    ) = NativeModelFailure(
        recordId = recordId,
        modelSha256 = modelSha256,
        engine = engine,
        backend = backend,
        runtimeId = runtimeId,
        consecutiveCount = consecutiveCount,
        lastPhase = "load",
        lastCrashAt = lastCrashAt,
        lastDescription = "native crash",
        recordedAt = recordedAt,
    )
}
