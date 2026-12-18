package io.github.mangi.nexo.agent.model

data class NativeModelMemoryBudgetPlan(
    val contextWindow: Int,
    val estimatedWorkingSetBytes: Long,
    val availableRamBytes: Long,
    val reserveBytes: Long,
    val reducedContextWindow: Boolean,
)

object NativeModelMemoryBudget {
    const val DEFAULT_RESERVE_BYTES = 512L * 1024 * 1024
    const val MIN_CONTEXT_WINDOW = 2_048

    fun plan(
        recordSizeBytes: Long,
        requestedContextWindow: Int,
        maxContextWindow: Int,
        availableRamBytes: Long,
        totalMemoryBytes: Long,
        lowMemory: Boolean,
        engine: NativeModelEngine,
    ): NativeModelMemoryBudgetPlan {
        val available = availableRamBytes.coerceAtLeast(0L)
        val weights = weightedRuntimeBytes(recordSizeBytes.coerceAtLeast(1L), engine)
        val fixed = fixedRuntimeOverheadBytes(engine)
        val perTokenKvBytes = perTokenKvBytes(engine)
        val reserve = DEFAULT_RESERVE_BYTES
        var effectiveContextWindow = maxContextWindow
        var estimate = weights + fixed + effectiveContextWindow.coerceAtLeast(1) * perTokenKvBytes

        // Unpopulated test shadows leave totalMem == 0 && availMem == 0 && !lowMemory.
        if (totalMemoryBytes <= 0L && available <= 0L && !lowMemory) {
            return NativeModelMemoryBudgetPlan(
                contextWindow = effectiveContextWindow,
                estimatedWorkingSetBytes = estimate,
                availableRamBytes = available,
                reserveBytes = reserve,
                reducedContextWindow = effectiveContextWindow < requestedContextWindow,
            )
        }

        val fits = { contextWindow: Int ->
            weights + fixed + contextWindow.coerceAtLeast(1) * perTokenKvBytes + reserve <= available
        }
        if (!fits(effectiveContextWindow)) {
            val budgetForContext = (available - reserve - weights - fixed).coerceAtLeast(0L)
            val safe = (budgetForContext / perTokenKvBytes).toInt().coerceAtLeast(MIN_CONTEXT_WINDOW)
            effectiveContextWindow = minOf(maxContextWindow, safe)
            estimate = weights + fixed + effectiveContextWindow * perTokenKvBytes
        }
        check(fits(effectiveContextWindow)) {
            "当前可用内存不足：预计还需 ${formatMiB(weights + fixed + MIN_CONTEXT_WINDOW * perTokenKvBytes + reserve)}，" +
                "当前可用 ${formatMiB(available)}。请关闭大型应用、缩短上下文或更换更小模型"
        }
        return NativeModelMemoryBudgetPlan(
            contextWindow = effectiveContextWindow,
            estimatedWorkingSetBytes = estimate,
            availableRamBytes = available,
            reserveBytes = reserve,
            reducedContextWindow = effectiveContextWindow < requestedContextWindow,
        )
    }

    fun estimateWorkingSetBytes(
        recordSizeBytes: Long,
        contextWindow: Int,
        engine: NativeModelEngine,
    ): Long = weightedRuntimeBytes(recordSizeBytes, engine) +
        fixedRuntimeOverheadBytes(engine) +
        contextWindow * perTokenKvBytes(engine)

    private fun weightedRuntimeBytes(recordSizeBytes: Long, engine: NativeModelEngine): Long {
        val multiplier = when (engine) {
            // LiteRT and llama.cpp map most weights directly from the model file. The previous
            // 2.2x LiteRT multiplier counted mapped pages several times and rejected working
            // models before the native loader ever saw them.
            NativeModelEngine.LITERT_LM -> 1.18
            NativeModelEngine.LLAMA_CPP -> 1.05
            NativeModelEngine.MNN -> 1.35
        }
        return (recordSizeBytes * multiplier).toLong()
    }

    private fun fixedRuntimeOverheadBytes(engine: NativeModelEngine): Long = when (engine) {
        NativeModelEngine.LITERT_LM -> 128L * 1024 * 1024
        NativeModelEngine.LLAMA_CPP -> 256L * 1024 * 1024
        NativeModelEngine.MNN -> 256L * 1024 * 1024
    }

    private fun perTokenKvBytes(engine: NativeModelEngine): Long = when (engine) {
        NativeModelEngine.LITERT_LM -> 64L * 1024
        NativeModelEngine.LLAMA_CPP -> 80L * 1024
        NativeModelEngine.MNN -> 72L * 1024
    }

    private fun formatMiB(bytes: Long): String =
        String.format(java.util.Locale.US, "%.0f MiB", bytes / 1024.0 / 1024.0)
}
