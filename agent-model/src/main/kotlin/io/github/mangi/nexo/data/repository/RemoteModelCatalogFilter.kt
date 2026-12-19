package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.DedicatedMediaKind
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.isDedicatedOpenAiImageModel
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object RemoteModelCatalogFilter {
    /**
     * 判断远端目录中的模型是否可用于 Agent 对话。
     *
     * OpenAI 兼容平台的 /models 会混入语音识别、语音合成、图像/视频生成、
     * embedding、rerank 等非对话模型（例如阿里百炼一次返回数百个）。这些模型
     * 无法参与 Agent 的文本工具调用循环。目录可保留已识别的媒体服务，但对话选择不使用它们。
     */
    internal fun isChatCapableModel(model: Model): Boolean {
        if (model.outputModalities.isNotEmpty() &&
            model.outputModalities.none { it.equals(Model.TEXT_MODALITY, ignoreCase = true) }
        ) {
            return false
        }
        val id = model.modelId.lowercase()
        return DedicatedMediaKind.fromId(id) == null && NON_CHAT_MODEL_ID_MARKERS.none { it in id }
    }

    fun catalogModels(provider: ProviderSetting, models: List<Model>, openAiImages: Boolean): List<Model> {
        val source = ProviderSourceRegistry.resolve(provider)
        return models.mapNotNull { model ->
            val kind = DedicatedMediaKind.fromId(model.modelId)
            if (kind != null) return@mapNotNull model.copy(
                inputModalities = if (kind == DedicatedMediaKind.VIDEO &&
                    (model.modelId.contains("-i2v", ignoreCase = true) || model.modelId.contains("-ti2v", ignoreCase = true)))
                    (model.inputModalities + kind.input + Model.IMAGE_MODALITY).distinct() else kind.input,
                outputModalities = kind.output, toolCall = false, tryUnknownCapabilities = false,
            )
            // Keep explicit non-text media metadata even when the API offers no dedicated adapter.
            if (model.outputModalities.any { it.lowercase() in setOf("audio", "video", "music") } &&
                model.outputModalities.none { it.equals(Model.TEXT_MODALITY, true) }
            ) return@mapNotNull model.copy(toolCall = false, tryUnknownCapabilities = false)
            if (openAiImages) {
                when {
                    // These are dedicated Images API models, including manually mislabelled relay rows.
                    model.modelId.isDedicatedOpenAiImageModel() || isGenericDedicatedImageModel(model.modelId) ->
                        model.copy(outputModalities = listOf(Model.IMAGE_MODALITY), toolCall = false, tryUnknownCapabilities = false)
                    model.outputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) } -> model
                    isChatCapableModel(model) -> model
                    else -> null
                }
            } else {
                val nativeImage = isProviderImageModel(provider, source, model.modelId) || isGenericDedicatedImageModel(model.modelId)
                when {
                    nativeImage && source != ProviderSourceTypes.GEMINI ->
                        model.copy(outputModalities = listOf(Model.IMAGE_MODALITY), toolCall = false, tryUnknownCapabilities = false)
                    nativeImage || isChatCapableModel(model) -> model
                    else -> null
                }
            }
        }
    }

    internal fun isProviderImageModel(provider: ProviderSetting, sourceType: String, modelId: String): Boolean {
        if (sourceType == ProviderSourceTypes.GEMINI) return GeminiModelCapabilities.supportsImageOutput(modelId)
        if (sourceType == ProviderSourceTypes.BAILIAN) return modelId in setOf("wan2.6-t2i", "wan2.6-image") || modelId.startsWith("qwen-image")
        if (provider.authMode != ProviderAuthModes.API_KEY) return false
        val url = provider.baseUrl.trim().toHttpUrlOrNull() ?: return false
        if (!url.isHttps || url.port != 443) return false
        return when (url.host) {
            "api.x.ai" -> modelId in setOf("grok-imagine-image", "grok-imagine-image-pro", "grok-imagine-image-2.0")
            "ark.cn-beijing.volces.com" -> modelId.startsWith("doubao-seedream-")
            "api.siliconflow.cn", "api.siliconflow.com" -> modelId in setOf("Qwen/Qwen-Image", "Qwen/Qwen-Image-Edit-2509",
                "Kwai-Kolors/Kolors", "black-forest-labs/FLUX.1-schnell")
            else -> false
        }
    }

    private fun isGenericDedicatedImageModel(modelId: String): Boolean {
        val id = modelId.trim().lowercase()
        return GENERIC_IMAGE_MODEL_MARKERS.any { marker ->
            id == marker || id.startsWith("$marker-") || id.startsWith("$marker.") ||
                id.contains("/$marker") || id.contains("-$marker")
        }
    }

    private val GENERIC_IMAGE_MODEL_MARKERS = listOf(
        "flux", "stable-diffusion", "sdxl", "sd3", "wanx", "hidream", "imagen",
        "midjourney", "ideogram", "recraft", "kolors", "qwen-image", "seedream", "dall-e",
    )

    private val NON_CHAT_MODEL_ID_MARKERS = listOf(
        // 语音识别
        "asr", "whisper", "paraformer", "sensevoice", "gummy",
        // 语音合成与声音模型
        "tts", "speech", "voice", "cosyvoice", "sambert",
        // 向量与排序
        "embedding", "rerank",
        // 图像生成与理解外的图像专用模型
        "image", "dall-e", "flux", "stable-diffusion", "wanx", "hidream",
        // 视频生成
        "video", "veo-",
        // 其他非对话专用模型
        "ocr", "music", "moderation",
    )
}
