package io.github.mangi.nexo.agent.model

/** Shared thresholds for model admission and host memory relief. */
object LocalMemoryPressure {
    private const val LOW_MEMORY_MIN_AVAIL_BYTES = 1_024L * 1024L * 1024L
    private const val LOW_MEMORY_RATIO_PERCENT = 12L
    private const val TIGHT_MEMORY_THRESHOLD_BYTES = 1_500L * 1024L * 1024L
    private const val TIGHT_MEMORY_RATIO_PERCENT = 15L

    fun isLowMemoryInfo(
        lowMemory: Boolean,
        availMem: Long,
        totalMem: Long,
        threshold: Long = 0L,
    ): Boolean {
        if (lowMemory) return true
        if (availMem <= 0L) return false
        if (threshold > 0L && availMem <= threshold * 2L) return true
        if (availMem < LOW_MEMORY_MIN_AVAIL_BYTES) return true
        if (totalMem > 0L && availMem * 100L < totalMem * LOW_MEMORY_RATIO_PERCENT) return true
        return false
    }

    fun isTightMemoryInfo(
        lowMemory: Boolean,
        availMem: Long,
        totalMem: Long,
        threshold: Long = 0L,
    ): Boolean {
        if (isLowMemoryInfo(lowMemory, availMem, totalMem, threshold)) return true
        if (availMem <= 0L) return false
        if (availMem < TIGHT_MEMORY_THRESHOLD_BYTES) return true
        if (totalMem > 0L && availMem * 100L < totalMem * TIGHT_MEMORY_RATIO_PERCENT) return true
        return false
    }
}
