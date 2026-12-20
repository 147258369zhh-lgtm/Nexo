package io.github.mangi.nexo.agent.cli

import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelStore

/** Reads the current store on each lookup so a catalog refresh is visible to the next request. */
class LocalModelDiscovery(
    private val context: Context,
    private val store: LocalModelStore,
) {
    fun initialize() = store.init(context.applicationContext)

    fun listed(): List<LocalModelRecord> = store.models.value.filter { record ->
        present(record) && (Model.TEXT_MODALITY in record.outputModalities || "embedding" in record.outputModalities)
    }

    fun chat(modelHint: String?, requireVision: Boolean): ModelConfig? =
        findLocalChatRecord(store.models.value, modelHint, requireVision, ::present)?.let(::localRecordToModelConfig)

    fun embedding(modelHint: String?): LocalModelRecord? {
        if (modelHint.isNullOrBlank()) return null
        val clean = modelHint.removePrefix("local:")
        return store.recordsForAbility(input = "text", output = "embedding")
            .firstOrNull { (it.id == clean || it.displayName.equals(clean, true)) && present(it) }
    }

    private fun present(record: LocalModelRecord): Boolean =
        runCatching { store.artifactFile(context, record).exists() }.getOrDefault(false)

    fun providerId(format: LocalModelFormat): String = when (format) {
        LocalModelFormat.GGUF -> store.BUILTIN_GGUF_PROVIDER_ID
        LocalModelFormat.MNN -> store.BUILTIN_MNN_PROVIDER_ID
        else -> store.BUILTIN_PROVIDER_ID
    }

    private fun localRecordToModelConfig(record: LocalModelRecord): ModelConfig {
        val providerId = providerId(record.format)
        val endpoint = when (record.format) {
            LocalModelFormat.GGUF -> store.BUILTIN_GGUF_ENDPOINT
            LocalModelFormat.MNN -> store.BUILTIN_MNN_ENDPOINT
            else -> store.BUILTIN_LITERT_ENDPOINT
        }
        return ModelConfig(
            providerId = providerId,
            providerName = "Nexo Local",
            providerType = ProviderTypes.OPENAI_COMPATIBLE,
            baseUrl = endpoint,
            apiKey = "",
            model = record.id,
            modelDisplayName = record.displayName,
            contextWindow = record.contextWindow,
            systemPrompt = "",
            supportsTools = false,
            supportsImageInput = record.supportsVision,
        )
    }
}

internal fun findLocalChatRecord(
    records: List<LocalModelRecord>,
    modelHint: String?,
    requireVision: Boolean,
    present: (LocalModelRecord) -> Boolean,
): LocalModelRecord? {
    val candidates = records.filter { rec ->
        rec.format in setOf(LocalModelFormat.LITERT_LM, LocalModelFormat.GGUF, LocalModelFormat.MNN) &&
            Model.TEXT_MODALITY in rec.outputModalities &&
            "embedding" !in rec.outputModalities &&
            (!requireVision || rec.supportsVision) &&
            present(rec)
    }
    if (modelHint.isNullOrBlank()) return candidates.firstOrNull()
    return candidates.firstOrNull {
        it.id.equals(modelHint, ignoreCase = true) ||
            it.displayName.equals(modelHint, ignoreCase = true) ||
            it.serverModelId.equals(modelHint, ignoreCase = true)
    }
}
