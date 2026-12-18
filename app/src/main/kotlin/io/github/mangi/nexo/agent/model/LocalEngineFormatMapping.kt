package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.LocalModelFormat

internal fun LocalEngineKind.Companion.fromFormat(
    format: LocalModelFormat,
    isEmbedding: Boolean = false,
): LocalEngineKind? = when {
    isEmbedding && format == LocalModelFormat.LITERT_LM -> LocalEngineKind.EMBEDDING
    format == LocalModelFormat.LITERT_LM -> LocalEngineKind.LITERT_TEXT
    format == LocalModelFormat.GGUF -> LocalEngineKind.GGUF_TEXT
    format == LocalModelFormat.MNN -> LocalEngineKind.MNN_TEXT
    else -> null
}
