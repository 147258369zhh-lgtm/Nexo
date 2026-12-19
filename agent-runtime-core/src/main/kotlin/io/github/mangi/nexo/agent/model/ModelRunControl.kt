package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.RunDataBoundary

/** The context session and model retry loop share their owning run's privacy and retry state. */
interface ModelRunControl : ModelCallControl {
    val dataBoundary: RunDataBoundary
    val isOnDeviceOnly: Boolean
    fun reserveModelRetry()
    suspend fun awaitRetryDelaySuspend(delayMs: Long)
}
