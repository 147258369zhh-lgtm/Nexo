package io.github.mangi.nexo.agent.model

data class NativeCrashGuardStatus(
    val recordId: String,
    val activeFailureCount: Int,
    val gpuForcedCpuFallback: Boolean,
    val automaticStartBlocked: Boolean,
    val remainingCooldownMs: Long,
    val lastBackend: String,
    val lastPhase: String,
    val lastDescription: String,
) {
    val hasActiveProtection: Boolean
        get() = activeFailureCount > 0 || gpuForcedCpuFallback || automaticStartBlocked
}
