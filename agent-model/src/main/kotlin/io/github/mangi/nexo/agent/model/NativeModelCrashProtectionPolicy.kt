package io.github.mangi.nexo.agent.model

/** Pure decisions over persisted native failures. Android persistence and process inspection stay in the host. */
object NativeModelCrashProtectionPolicy {
    fun shouldForceCpuFallback(
        attempt: NativeAttempt,
        failures: List<NativeModelFailure>,
        now: Long,
    ): Boolean = failures.any { failure ->
        failure.matches(attempt, includeBackend = true, sameNativeRuntime = true) && failure.isWithinCooldown(now)
    }

    fun automaticStartBlocked(
        attempt: NativeAttempt,
        failures: List<NativeModelFailure>,
        now: Long,
    ): Boolean = failures.any { failure ->
        failure.matches(attempt, includeBackend = true) &&
            failure.isWithinCooldown(now) && failure.consecutiveCount >= 2
    }

    fun recentAutomaticBlockReason(
        attempt: NativeAttempt,
        failures: List<NativeModelFailure>,
        now: Long,
    ): String? = failures
        .filter { failure ->
            failure.matches(attempt, includeBackend = false) &&
                failure.isWithinCooldown(now) && failure.consecutiveCount >= 2
        }
        .maxByOrNull { it.lastCrashAt }
        ?.let {
            "上次自动启动在${it.backendLabel()}上连续发生原生崩溃；已停止自动重试，请改为手动启动或更换模型"
        }
}
