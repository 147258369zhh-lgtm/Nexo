package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSettings

/** Parameters that require rebuilding the native model/KV cache instead of only the next decode. */
fun LocalModelRuntimeSettings.requiresNativeEngineReload(next: LocalModelRuntimeSettings): Boolean =
    backend != next.backend ||
        threads != next.threads ||
        contextWindow != next.contextWindow ||
        imageInputEnabled != next.imageInputEnabled

/**
 * Applies settings changed while a model is resident without ever exceeding the context or backend
 * that were actually allocated during native load. Sampling, output length and thinking changes
 * still take effect on the next request.
 */
fun LocalModelRuntimeSettings.withLoadedNativeConstraints(
    loaded: LocalModelRuntimeSettings,
): LocalModelRuntimeSettings = copy(
    backend = loaded.backend,
    threads = loaded.threads,
    contextWindow = minOf(contextWindow, loaded.contextWindow),
)

data class NativeGenerationArguments(
    val floats: FloatArray,
    val ints: IntArray,
)

fun LocalModelRuntimeSettings.llamaCppGenerationArguments(outputTokenCeiling: Int? = null): NativeGenerationArguments =
    NativeGenerationArguments(
        floats = floatArrayOf(temperature, topP, 0.05f, 1.1f, 0f, 0f),
        ints = intArrayOf(
            topK,
            64,
            generationOutputBudget(outputTokenCeiling),
            -1,
            if (thinkingEnabled) 0 else 1,
            1,
            1,
            512,
        ),
    )

fun LocalModelRuntimeSettings.mnnGenerationArguments(
    outputTokenCeiling: Int? = null,
    applyCorePolicy: Boolean = false,
): NativeGenerationArguments =
    NativeGenerationArguments(
        floats = floatArrayOf(temperature, topP, 0.05f, 1.1f),
        ints = intArrayOf(
            topK,
            generationOutputBudget(outputTokenCeiling),
            if (thinkingEnabled) 0 else 1,
            if (applyCorePolicy) -4 else 0,
            if (applyCorePolicy) 1 else 0,
        ),
    )

/**
 * LiteRT-LM treats the per-message output limit and the prompt as one KV budget. Keep the
 * configured output as the ceiling, but never let a small memory-constrained context reserve so
 * much of the window for generation that the latest user turn has no room left.
 */
fun LocalModelRuntimeSettings.liteRtOutputBudget(outputTokenCeiling: Int? = null): Int =
    generationOutputBudget(outputTokenCeiling)

/** One output ceiling shared by LiteRT, llama.cpp and MNN so small windows cannot reserve too much. */
fun LocalModelRuntimeSettings.generationOutputBudget(outputTokenCeiling: Int? = null): Int {
    require(outputTokenCeiling == null || outputTokenCeiling > 0)
    val configured = maxOutputTokens.coerceIn(64, (contextWindow / 4).coerceAtLeast(128))
    return minOf(configured, outputTokenCeiling ?: configured)
}
