package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.flow.StateFlow

enum class LocalEngineSlotClass {
    TEXT_LLM,
    EMBEDDING,
    VOICE,
}

private const val LITERT_PROVIDER_ID = "nexo-local-model-runtime-builtin"
private const val GGUF_PROVIDER_ID = "nexo-local-model-runtime-gguf"
private const val MNN_PROVIDER_ID = "nexo-local-model-runtime-mnn"
private const val LITERT_CLIENT_ID = "litert_lm_builtin"
private const val GGUF_CLIENT_ID = "llama_cpp_gguf_builtin"
private const val MNN_CLIENT_ID = "mnn_builtin"

enum class LocalEngineKind(
    val processName: String,
    val slotClass: LocalEngineSlotClass,
    val providerId: String?,
    val clientId: String?,
) {
    LITERT_TEXT(
        processName = ":litert",
        slotClass = LocalEngineSlotClass.TEXT_LLM,
        providerId = LITERT_PROVIDER_ID,
        clientId = LITERT_CLIENT_ID,
    ),
    GGUF_TEXT(
        processName = ":gguf",
        slotClass = LocalEngineSlotClass.TEXT_LLM,
        providerId = GGUF_PROVIDER_ID,
        clientId = GGUF_CLIENT_ID,
    ),
    MNN_TEXT(
        processName = ":mnn",
        slotClass = LocalEngineSlotClass.TEXT_LLM,
        providerId = MNN_PROVIDER_ID,
        clientId = MNN_CLIENT_ID,
    ),
    EMBEDDING(
        processName = ":embedding",
        slotClass = LocalEngineSlotClass.EMBEDDING,
        providerId = null,
        clientId = null,
    ),
    ;

    companion object {
        const val BUILTIN_LITERT_PROVIDER_ID = LITERT_PROVIDER_ID
        const val BUILTIN_GGUF_PROVIDER_ID = GGUF_PROVIDER_ID
        const val BUILTIN_MNN_PROVIDER_ID = MNN_PROVIDER_ID
        const val CLIENT_LITERT = LITERT_CLIENT_ID
        const val CLIENT_GGUF = GGUF_CLIENT_ID
        const val CLIENT_MNN = MNN_CLIENT_ID

        val BUILTIN_TEXT_PROVIDER_IDS: Set<String> = setOf(
            BUILTIN_LITERT_PROVIDER_ID,
            BUILTIN_GGUF_PROVIDER_ID,
            BUILTIN_MNN_PROVIDER_ID,
        )

        fun isBuiltInLocalProviderId(providerId: String?): Boolean =
            providerId != null && providerId in BUILTIN_TEXT_PROVIDER_IDS

        fun fromProviderId(id: String?): LocalEngineKind? = when (id) {
            BUILTIN_LITERT_PROVIDER_ID, CLIENT_LITERT -> LITERT_TEXT
            BUILTIN_GGUF_PROVIDER_ID, CLIENT_GGUF -> GGUF_TEXT
            BUILTIN_MNN_PROVIDER_ID, CLIENT_MNN -> MNN_TEXT
            else -> null
        }

    }
}

enum class LocalVoiceSlotMode {
    COOPERATIVE,
    EXCLUSIVE,
}

enum class LocalEnginePhase {
    STOPPED,
    STARTING,
    READY,
    BUSY,
    STOPPING,
    FAILED,
}

data class LocalEngineStatus(
    val kind: LocalEngineKind,
    val phase: LocalEnginePhase = LocalEnginePhase.STOPPED,
    val recordId: String? = null,
    val hostPid: Int? = null,
    val estimatedRamBytes: Long = 0L,
    val lastActivityAtMs: Long = 0L,
    val idleTimeoutMs: Long = 0L,
    val message: String? = null,
) {
    val isAlive: Boolean
        get() = phase in setOf(LocalEnginePhase.STARTING, LocalEnginePhase.READY, LocalEnginePhase.BUSY)
}

data class LocalVoiceReservation(
    val id: String,
    val ownerId: String,
    val mode: LocalVoiceSlotMode,
    val estimatedRamBytes: Long = 0L,
    val reservedAtMs: Long = 0L,
)

data class LocalEngineArbiterState(
    val activeText: LocalEngineStatus? = null,
    val activeEmbedding: LocalEngineStatus? = null,
    val voiceReservations: List<LocalVoiceReservation> = emptyList(),
) {
    val hasExclusiveVoiceReservation: Boolean
        get() = voiceReservations.any { it.mode == LocalVoiceSlotMode.EXCLUSIVE }

    val activeTextCount: Int
        get() = if (activeText?.isAlive == true) 1 else 0

    val activeProcessCount: Int
        get() = (if (activeText?.isAlive == true) 1 else 0) +
            (if (activeEmbedding?.isAlive == true) 1 else 0)

    val estimatedRamBytes: Long
        get() = (activeText?.takeIf { it.isAlive }?.estimatedRamBytes?.coerceAtLeast(0L) ?: 0L) +
            (activeEmbedding?.takeIf { it.isAlive }?.estimatedRamBytes?.coerceAtLeast(0L) ?: 0L) +
            voiceReservations.sumOf { it.estimatedRamBytes.coerceAtLeast(0L) }
}

class LocalEngineSlotRejectedException(
    val code: String,
    message: String,
) : IllegalStateException(message)

/**
 * Uniform contract implemented by each isolated local engine host (`:litert`, `:gguf`, `:mnn`, `:embedding`).
 */
interface LocalEngineHost {
    val kind: LocalEngineKind
    val status: StateFlow<LocalEngineStatus>

    fun activeRecordId(): String?
    fun activeHostPid(): Int?
    fun isBusy(): Boolean
    fun idleTimeoutMs(): Long
    fun estimatedRamBytes(recordId: String? = activeRecordId()): Long = 0L

    suspend fun warmUp(
        recordId: String,
        launchKind: NativeLaunchKind = NativeLaunchKind.USER,
    ): LocalEngineStatus

    suspend fun stop(recordId: String? = null)

    suspend fun releaseForMemory(critical: Boolean)
}
