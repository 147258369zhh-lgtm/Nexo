package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeModelCrashProtectionPolicyTest {
    @Test
    fun gpuFallbackSurvivesAppUpdateButRequiresSameModelBackendAndNativeRuntime() {
        val current = attempt(runtimeId = "2.0/24/${NativeModelEngine.LLAMA_CPP.runtimeId}")
        val priorAppVersion = failure(attempt(runtimeId = "1.9/22/${NativeModelEngine.LLAMA_CPP.runtimeId}"))

        assertTrue(NativeModelCrashProtectionPolicy.shouldForceCpuFallback(current, listOf(priorAppVersion), now))
        assertFalse(NativeModelCrashProtectionPolicy.shouldForceCpuFallback(
            current.copy(modelSha256 = "other"), listOf(priorAppVersion), now,
        ))
        assertFalse(NativeModelCrashProtectionPolicy.shouldForceCpuFallback(
            current.copy(backend = "cpu-6"), listOf(priorAppVersion), now,
        ))
        assertFalse(NativeModelCrashProtectionPolicy.shouldForceCpuFallback(
            current.copy(engine = NativeModelEngine.MNN), listOf(priorAppVersion), now,
        ))
        assertFalse(NativeModelCrashProtectionPolicy.shouldForceCpuFallback(
            current, listOf(priorAppVersion.copy(runtimeId = "1.9/22/llama.cpp@older-native")), now,
        ))
        assertFalse(NativeModelCrashProtectionPolicy.shouldForceCpuFallback(
            current, listOf(priorAppVersion), now + NativeModelFailurePolicy.FAILURE_COOLDOWN_MS,
        ))
    }

    @Test
    fun automaticStartBlocksOnlyRepeatedFailuresForTheExactBackendAndRuntime() {
        val current = attempt(backend = "cpu-6", runtimeId = "2.0/24/${NativeModelEngine.LLAMA_CPP.runtimeId}")
        val repeated = failure(current, consecutiveCount = 2)

        assertTrue(NativeModelCrashProtectionPolicy.automaticStartBlocked(current, listOf(repeated), now))
        assertFalse(NativeModelCrashProtectionPolicy.automaticStartBlocked(
            current, listOf(repeated.copy(consecutiveCount = 1)), now,
        ))
        assertFalse(NativeModelCrashProtectionPolicy.automaticStartBlocked(
            current, listOf(repeated.copy(backend = "cpu-4")), now,
        ))
        assertFalse(NativeModelCrashProtectionPolicy.automaticStartBlocked(
            current, listOf(repeated.copy(runtimeId = "1.0/1/${NativeModelEngine.LLAMA_CPP.runtimeId}")), now,
        ))
        assertFalse(NativeModelCrashProtectionPolicy.automaticStartBlocked(
            current, listOf(repeated), now + NativeModelFailurePolicy.FAILURE_COOLDOWN_MS,
        ))
    }

    @Test
    fun recentAutomaticBlockReasonUsesLatestMatchingFailureAndKeepsDisplayText() {
        val current = attempt(runtimeId = "2.0/24/${NativeModelEngine.LLAMA_CPP.runtimeId}")
        val older = failure(current.copy(backend = "cpu-6"), consecutiveCount = 2).copy(lastCrashAt = now - 10)
        val latest = failure(current.copy(backend = "gpu"), consecutiveCount = 2).copy(lastCrashAt = now)

        assertEquals(
            "上次自动启动在 GPU 上连续发生原生崩溃；已停止自动重试，请改为手动启动或更换模型",
            NativeModelCrashProtectionPolicy.recentAutomaticBlockReason(current, listOf(older, latest), now),
        )
        assertNull(NativeModelCrashProtectionPolicy.recentAutomaticBlockReason(
            current, listOf(latest), now + NativeModelFailurePolicy.FAILURE_COOLDOWN_MS,
        ))
    }

    private fun attempt(
        modelSha256: String = "model-sha",
        engine: NativeModelEngine = NativeModelEngine.LLAMA_CPP,
        backend: String = "gpu",
        runtimeId: String = "2.0/24/${NativeModelEngine.LLAMA_CPP.runtimeId}",
    ) = NativeAttempt("record", modelSha256, engine, backend, "probe", 0, runtimeId)

    private fun failure(attempt: NativeAttempt, consecutiveCount: Int = 1) = NativeModelFailure(
        recordId = attempt.recordId,
        modelSha256 = attempt.modelSha256,
        engine = attempt.engine,
        backend = attempt.backend,
        runtimeId = attempt.runtimeId,
        consecutiveCount = consecutiveCount,
        lastPhase = "native-load",
        lastCrashAt = now,
        lastDescription = "fixture",
    )

    private companion object {
        const val now = 10_000_000L
    }
}
