package io.github.mangi.nexo.agent.model

import org.json.JSONObject

data class NativeAttempt(
    val recordId: String,
    val modelSha256: String,
    val engine: NativeModelEngine,
    val backend: String,
    val phase: String,
    val startedAt: Long,
    val runtimeId: String,
    val processId: Int = 0,
    val processName: String? = null,
    val attemptId: String? = null,
) {
    val host get() = processId to processName

    fun signature(): String = "$modelSha256|${engine.runtimeId}|$runtimeId|$backend"

    fun backendLabel(): String = when {
        backend.startsWith("npu") -> "NPU"
        backend.startsWith("gpu") -> "GPU"
        else -> "CPU"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("recordId", recordId)
        .put("modelSha256", modelSha256)
        .put("engine", engine.name)
        .put("backend", backend)
        .put("phase", phase)
        .put("startedAt", startedAt)
        .put("runtimeId", runtimeId)
        .put("processId", processId)
        .put("processName", processName)
        .put("attemptId", attemptId)
}
