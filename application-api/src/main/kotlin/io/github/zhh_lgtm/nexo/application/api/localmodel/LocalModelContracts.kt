package io.github.zhh_lgtm.nexo.application.api.localmodel

import kotlinx.serialization.Serializable

const val LOCAL_MODEL_TEXT_MODALITY = "text"
const val LOCAL_MODEL_IMAGE_MODALITY = "image"

@Serializable
data class LocalModelRecord(
    val id: String,
    val displayName: String,
    val fileName: String,
    val format: LocalModelFormat,
    val sizeBytes: Long,
    val sha256: String,
    val sourceUrl: String? = null,
    val license: String? = null,
    val installedAt: Long = System.currentTimeMillis(),
    val lastVerifiedAt: Long? = null,
    val runtime: LocalModelRuntime = LocalModelRuntime.EXTERNAL_OPENAI_COMPATIBLE,
    val serviceEndpoint: String = DEFAULT_LOCAL_SERVICE_ENDPOINT,
    val serverModelId: String = displayName,
    val contextWindow: Int = 4_096,
    val inputModalities: List<String> = listOf(LOCAL_MODEL_TEXT_MODALITY),
    val outputModalities: List<String> = listOf(LOCAL_MODEL_TEXT_MODALITY),
    val supportsTools: Boolean = false,
    val supportsReasoning: Boolean = false,
    val boundProviderId: String? = null,
    val boundModelSelectionId: String? = null,
    val runtimeSettings: LocalModelRuntimeSettings = LocalModelRuntimeSettings(),
    val lastBenchmark: LocalModelPerformanceResult? = null,
    val archiveSha256: String? = null,
) {
    val supportsVision: Boolean
        get() = LOCAL_MODEL_IMAGE_MODALITY in inputModalities || LOCAL_MODEL_IMAGE_MODALITY in outputModalities

    companion object {
        const val DEFAULT_LOCAL_SERVICE_ENDPOINT = "http://127.0.0.1:11434/v1"
    }
}

@Serializable
enum class LocalModelFormat(val extensions: Set<String>) {
    LITERT_LM(setOf("litertlm")),
    GGUF(setOf("gguf")),
    MNN(emptySet()),
    TASK(setOf("task")),
    ONNX(setOf("onnx")),
    TFLITE(setOf("tflite", "litert")),
    SAFETENSORS(setOf("safetensors")),
    OTHER(setOf("bin", "pt", "pth"));

    companion object {
        fun fromFileName(name: String): LocalModelFormat? {
            val extension = name.substringAfterLast('.', "").lowercase()
            return entries.firstOrNull { extension in it.extensions }
        }

        val supportedExtensions: Set<String> = entries.flatMapTo(mutableSetOf()) { it.extensions }
    }
}

@Serializable
enum class LocalModelRuntime {
    EXTERNAL_OPENAI_COMPATIBLE,
    BUILT_IN_PENDING,
    BUILT_IN_LITERT_LM,
    BUILT_IN_LLAMA_CPP,
    BUILT_IN_MNN,
}

@Serializable
enum class LocalRuntimeBackendPolicy {
    AUTO,
    NPU,
    CPU,
    GPU,
}

@Serializable
enum class LocalRuntimeThermalPolicy {
    BALANCED,
    STABILITY_FIRST,
    PAUSE_WHEN_SEVERE,
}

@Serializable
enum class LocalRuntimePowerPolicy {
    FOLLOW_SYSTEM,
    PAUSE_IN_BATTERY_SAVER,
}

@Serializable
data class LocalModelRuntimeSettings(
    val autoConnect: Boolean = true,
    val autoStart: Boolean = false,
    val backend: LocalRuntimeBackendPolicy = LocalRuntimeBackendPolicy.AUTO,
    val threads: Int = 4,
    val contextWindow: Int = 4_096,
    val maxOutputTokens: Int = 1_024,
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val idleUnloadMinutes: Int = 10,
    val thermalPolicy: LocalRuntimeThermalPolicy = LocalRuntimeThermalPolicy.BALANCED,
    val powerPolicy: LocalRuntimePowerPolicy = LocalRuntimePowerPolicy.PAUSE_IN_BATTERY_SAVER,
    val thinkingEnabled: Boolean = false,
    val imageInputEnabled: Boolean = false,
    val lightweightChatTools: Boolean = true,
) {
    fun validated(): LocalModelRuntimeSettings = copy(
        threads = threads.coerceIn(1, 8),
        contextWindow = contextWindow.coerceIn(1_024, 131_072),
        maxOutputTokens = maxOutputTokens.coerceIn(64, 8_192),
        temperature = temperature.coerceIn(0f, 2f),
        topK = topK.coerceIn(1, 128),
        topP = topP.coerceIn(0.01f, 1f),
        idleUnloadMinutes = idleUnloadMinutes.coerceIn(1, 120),
    )
}

@Serializable
data class LocalModelRuntimeSnapshot(
    val recordId: String? = null,
    val state: LocalModelRuntimeState = LocalModelRuntimeState.STOPPED,
    val backend: String = "",
    val message: String = "",
    val loadedAt: Long? = null,
    val lastTokenCount: Int? = null,
    val liveTokensPerSecond: Double? = null,
    val liveFirstTokenMs: Long? = null,
    val liveGeneratedTokens: Int? = null,
)

@Serializable
enum class LocalModelRuntimeState {
    STOPPED,
    STARTING,
    READY,
    GENERATING,
    FAILED,
}

@Serializable
data class LocalModelPerformanceResult(
    val latencyMs: Long,
    val completionTokens: Int?,
    val tokensPerSecond: Double?,
    val measuredAt: Long = System.currentTimeMillis(),
    val requestedBackend: String? = null,
    val actualBackend: String? = null,
    val firstTokenMs: Long? = null,
    val prefillMs: Long? = null,
    val decodeMs: Long? = null,
    val engineLoadMs: Long? = null,
    val temperatureBeforeC: Float? = null,
    val temperatureAfterC: Float? = null,
)
