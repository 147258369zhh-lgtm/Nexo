package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeModelMemoryBudgetTest {
    @Test
    fun engineIdsRemainStableAndWorkingSetCostsMatchEachRuntime() {
        assertEquals("LITERT_LM", NativeModelEngine.LITERT_LM.name)
        assertEquals("litert-lm@0.19.1", NativeModelEngine.LITERT_LM.runtimeId)
        assertEquals("llama.cpp@iris-2.4.5", NativeModelEngine.LLAMA_CPP.runtimeId)
        assertEquals("mnn@iris-2.4.5", NativeModelEngine.MNN.runtimeId)

        assertEquals(
            134_481_052L,
            NativeModelMemoryBudget.estimateWorkingSetBytes(1_000L, 4, NativeModelEngine.LITERT_LM),
        )
        assertEquals(
            268_764_186L,
            NativeModelMemoryBudget.estimateWorkingSetBytes(1_000L, 4, NativeModelEngine.LLAMA_CPP),
        )
        assertEquals(
            268_731_718L,
            NativeModelMemoryBudget.estimateWorkingSetBytes(1_000L, 4, NativeModelEngine.MNN),
        )
    }

    @Test
    fun trimsContextToAvailableBudgetAndKeepsReserve() {
        val available = 1_200L * 1024 * 1024
        val plan = NativeModelMemoryBudget.plan(
            recordSizeBytes = 1L,
            requestedContextWindow = 32_768,
            maxContextWindow = 32_768,
            availableRamBytes = available,
            totalMemoryBytes = 4_000L * 1024 * 1024,
            lowMemory = false,
            engine = NativeModelEngine.LITERT_LM,
        )

        assertEquals(8_959, plan.contextWindow)
        assertTrue(plan.reducedContextWindow)
        assertEquals(available, plan.availableRamBytes)
        assertEquals(NativeModelMemoryBudget.DEFAULT_RESERVE_BYTES, plan.reserveBytes)
        assertTrue(plan.estimatedWorkingSetBytes + plan.reserveBytes <= plan.availableRamBytes)
    }

    @Test
    fun unpopulatedMemoryInfoKeepsRequestedContextForTestShadows() {
        val plan = NativeModelMemoryBudget.plan(
            recordSizeBytes = 3_000_000_000L,
            requestedContextWindow = 8_192,
            maxContextWindow = 8_192,
            availableRamBytes = 0L,
            totalMemoryBytes = 0L,
            lowMemory = false,
            engine = NativeModelEngine.LITERT_LM,
        )

        assertEquals(8_192, plan.contextWindow)
        assertFalse(plan.reducedContextWindow)
        assertEquals(0L, plan.availableRamBytes)
    }

    @Test
    fun rejectsWhenMinimumContextAndSystemReserveCannotFit() {
        val failure = runCatching {
            NativeModelMemoryBudget.plan(
                recordSizeBytes = 1_000L,
                requestedContextWindow = 8_192,
                maxContextWindow = 8_192,
                availableRamBytes = 600L * 1024 * 1024,
                totalMemoryBytes = 4_000L * 1024 * 1024,
                lowMemory = true,
                engine = NativeModelEngine.LITERT_LM,
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(
            "当前可用内存不足：预计还需 768 MiB，当前可用 600 MiB。请关闭大型应用、缩短上下文或更换更小模型",
            failure?.message,
        )
    }
}
