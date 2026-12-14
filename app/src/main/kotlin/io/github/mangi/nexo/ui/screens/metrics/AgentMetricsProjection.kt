package io.github.mangi.nexo.ui.screens.metrics

import io.github.mangi.nexo.agent.model.LocalEngineKind

internal fun isBuiltInLocalMetricProvider(providerId: String): Boolean =
    LocalEngineKind.fromProviderId(providerId) != null

internal fun metricProviderDisplayName(providerId: String, configuredNames: Map<String, String> = emptyMap()): String =
    when (LocalEngineKind.fromProviderId(providerId)) {
        LocalEngineKind.LITERT_TEXT -> "本地模型 · LiteRT-LM"
        LocalEngineKind.GGUF_TEXT -> "本地模型 · GGUF"
        LocalEngineKind.MNN_TEXT -> "本地模型 · MNN"
        LocalEngineKind.EMBEDDING -> "本地嵌入模型"
        null -> configuredNames[providerId]?.takeIf(String::isNotBlank) ?: providerId
    }
