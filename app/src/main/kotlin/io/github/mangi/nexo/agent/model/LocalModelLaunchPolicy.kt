package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings

internal fun LocalModelFormat.supportsBuiltInRuntime(): Boolean =
    this == LocalModelFormat.LITERT_LM ||
        this == LocalModelFormat.GGUF ||
        this == LocalModelFormat.MNN

internal enum class LocalModelLaunchDecision {
    NONE,
    REGISTER_ONLY,
    START,
}

/**
 * Decide whether a finished download should load a text runtime.
 * Only an explicit user action starts the model.
 */
internal fun localModelLaunchDecision(
    startAfterDownload: Boolean,
    format: LocalModelFormat?,
    settings: LocalModelRuntimeSettings?,
    supportsChat: Boolean = true,
): LocalModelLaunchDecision {
    if (format == null || !format.supportsBuiltInRuntime() || settings == null || !supportsChat) {
        return LocalModelLaunchDecision.NONE
    }
    if (startAfterDownload) return LocalModelLaunchDecision.START
    if (!settings.autoConnect) return LocalModelLaunchDecision.NONE
    return LocalModelLaunchDecision.REGISTER_ONLY
}
