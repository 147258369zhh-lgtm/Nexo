package io.github.mangi.nexo.agent.model.policy

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSettings

enum class LocalModelLaunchDecision {
    NONE,
    REGISTER_ONLY,
    START,
}

object LocalModelLaunchPolicy {
    fun supportsBuiltInRuntime(format: LocalModelFormat): Boolean =
        format == LocalModelFormat.LITERT_LM ||
            format == LocalModelFormat.GGUF ||
            format == LocalModelFormat.MNN

    fun decide(
        startAfterDownload: Boolean,
        format: LocalModelFormat?,
        settings: LocalModelRuntimeSettings?,
        supportsChat: Boolean = true,
    ): LocalModelLaunchDecision {
        if (format == null || !supportsBuiltInRuntime(format) || settings == null || !supportsChat) {
            return LocalModelLaunchDecision.NONE
        }
        if (startAfterDownload) return LocalModelLaunchDecision.START
        if (!settings.autoConnect) return LocalModelLaunchDecision.NONE
        return LocalModelLaunchDecision.REGISTER_ONLY
    }
}
