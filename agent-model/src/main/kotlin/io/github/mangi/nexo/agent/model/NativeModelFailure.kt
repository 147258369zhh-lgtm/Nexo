package io.github.mangi.nexo.agent.model

data class NativeModelFailureProbe(
    val modelSha256: String,
    val engine: NativeModelEngine,
    val runtimeId: String,
    val backend: String,
)

data class NativeModelFailure(
    val recordId: String,
    val modelSha256: String,
    val engine: NativeModelEngine,
    val backend: String,
    val runtimeId: String,
    val consecutiveCount: Int,
    val lastPhase: String,
    val lastCrashAt: Long,
    val lastDescription: String,
    val recordedAt: Long = lastCrashAt,
) {
    fun isWithinCooldown(now: Long): Boolean {
        if (consecutiveCount <= 0) return false
        val referenceAt = recordedAt.takeIf { it > 0L } ?: lastCrashAt
        if (referenceAt <= 0L) return true
        return (now - referenceAt) < NativeModelFailurePolicy.FAILURE_COOLDOWN_MS
    }

    fun matches(
        probe: NativeModelFailureProbe,
        includeBackend: Boolean,
        sameNativeRuntime: Boolean = false,
    ): Boolean = modelSha256 == probe.modelSha256 &&
        engine == probe.engine &&
        (if (sameNativeRuntime) runtimeId.substringAfterLast('/') == probe.engine.runtimeId
        else runtimeId == probe.runtimeId) &&
        (!includeBackend || backend == probe.backend)

    fun matches(
        attempt: NativeAttempt,
        includeBackend: Boolean,
        sameNativeRuntime: Boolean = false,
    ): Boolean = matches(
        probe = NativeModelFailureProbe(
            modelSha256 = attempt.modelSha256,
            engine = attempt.engine,
            runtimeId = attempt.runtimeId,
            backend = attempt.backend,
        ),
        includeBackend = includeBackend,
        sameNativeRuntime = sameNativeRuntime,
    )

    fun backendLabel(): String = when {
        backend.startsWith("npu") -> " NPU "
        backend.startsWith("gpu") -> " GPU "
        else -> " CPU "
    }
}

object NativeModelFailurePolicy {
    const val FAILURE_COOLDOWN_MS = 24L * 60L * 60L * 1_000L
}
