package io.github.zhh_lgtm.nexo.voice

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalRuntimeBackendPolicy

data class LocalTtsCacheKey(
    val recordId: String,
    val backend: LocalRuntimeBackendPolicy,
    val speakingRate: Float,
    val voiceId: String,
    val locale: String,
)

enum class LocalSpeechKind(val label: String) { TTS("播报"), ASR("识别") }

enum class LocalSpeechRuntimePhase { STOPPED, STARTING, READY, STOPPING, FAILED }

data class LocalSpeechVoiceInfo(
    val id: String,
    val displayName: String,
    val locale: String,
    val sampleRateHz: Int,
    val downloaded: Boolean,
)

data class LocalSpeechRuntimeSnapshot(
    val kind: LocalSpeechKind,
    val recordId: String?,
    val phase: LocalSpeechRuntimePhase,
    val requestedBackend: String,
    val activeBackend: String,
    val message: String?,
    val updatedAt: Long,
    val metrics: LocalSpeechMetrics? = null,
)
