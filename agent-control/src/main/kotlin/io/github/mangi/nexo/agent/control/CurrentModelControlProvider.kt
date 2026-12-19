package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.datastore.ModelOrderSnapshot
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.enabledModel
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject

class ControlModelCatalog(
    val ensureBuiltInsMerged: suspend () -> Unit,
    val allProviders: suspend () -> List<ProviderSetting>,
    val providerByModelId: suspend (String) -> ProviderSetting?,
    val providerById: suspend (String) -> ProviderSetting?,
    val currentRuntimeConfig: suspend () -> ModelConfig?,
    val primaryRuntimeConfig: suspend () -> ModelConfig?,
    val credentialReady: (ProviderSetting) -> Boolean,
    val configFor: (ProviderSetting, Model) -> ModelConfig,
)

class CurrentModelControlProvider(
    private val storage: SettingsStorage,
    private val catalog: ControlModelCatalog,
) : NexoControlProvider {
    override val providerId = "current_model"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.current_model",
                    title = "切换当前模型",
                    category = "模型",
                    summary = "选择已启用且属于指定提供商的模型作为当前默认模型",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("modelId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 256))
                                .put("providerId", JSONObject().put("type", JSONArray().put("string").put("null"))),
                        )
                        .put("required", JSONArray().put("modelId"))
                        .put("additionalProperties", false),
                    canRead = true,
                ),
                read = { currentModelJson() },
                snapshot = { _, _ -> storage.modelOrderSnapshot().auditJson() },
                prepare = { parameters, restore ->
                    if (restore == null) prepareSelection(parameters) else storage.prepareRestore(restore)
                },
            ),
        )
    }

    private suspend fun prepareSelection(parameters: JSONObject): PreparedControlMutation {
        val modelId = parameters.getString("modelId").trim()
        val requestedProviderId = if (parameters.isNull("providerId")) null else {
            parameters.optString("providerId").trim().takeIf(String::isNotEmpty)
        }
        catalog.ensureBuiltInsMerged()
        val allEnabledProviders = catalog.allProviders().filter { it.isEnabled }
        val matchedById = catalog.providerByModelId(modelId)?.takeIf { it.isEnabled }
            ?.let { provider -> provider.models.firstOrNull { it.id == modelId }?.let { provider to it } }
        val resolvedPair = matchedById ?: run {
            val scopeProviders = if (requestedProviderId != null) {
                allEnabledProviders.filter { it.id == requestedProviderId }
            } else {
                allEnabledProviders
            }
            val wireHits = scopeProviders.flatMap { p ->
                p.models.filter { it.modelId.equals(modelId, ignoreCase = true) }.map { p to it }
            }
            when {
                wireHits.size > 1 -> throw NexoControlException("AMBIGUOUS_MODEL_ID", "存在多个同名模型，请指定 providerId 或使用内部模型 ID")
                else -> wireHits.singleOrNull()
            }
        } ?: throw NexoControlException("MODEL_NOT_FOUND", "模型不存在、已停用或不属于任何已启用提供商")
        val (provider, resolvedModel) = resolvedPair
        if (requestedProviderId != null && requestedProviderId != provider.id) {
            throw NexoControlException("PROVIDER_MODEL_MISMATCH", "模型不属于指定提供商")
        }
        require(listOf(provider).enabledModel(resolvedModel.id, provider.id) != null) { "模型未启用、不支持对话或缺少可用连接" }
        val config = catalog.configFor(provider, resolvedModel)
        val observed = storage.modelOrderSnapshot(setOf(provider.id), includePrevious = true)
        val warmup = currentCoroutineContext()[SettingsWarmupRevision]
            ?.takeIf { it.settingId == "settings.current_model" }?.expected
        return PreparedControlMutation(observed.auditJson()) {
            val written = if (warmup != null && warmup != observed.revision) null else {
                storage.promoteCurrentModel(observed, provider.id, resolvedModel.id)
            }
            if (written == null) {
                check(warmup != null) { "SETTINGS_CHANGED_SINCE_AUDIT" }
                ControlCommit(JSONObject().put("selected", false).put("warmupSkipped", true), observed.auditJson())
            } else {
                ControlCommit(modelJson(config).put("selected", true), written.auditJson())
            }
        }
    }

    private suspend fun currentModelJson(): JSONObject {
        val config = catalog.currentRuntimeConfig()
            ?: throw NexoControlException("MODEL_NOT_CONFIGURED", "尚未配置可用模型")
        return modelJson(config)
    }

    private fun modelJson(config: ModelConfig): JSONObject {
        return JSONObject()
            .put("providerId", config.providerId)
            .put("providerName", config.providerName)
            .put("modelId", config.model)
            .put("modelName", config.modelDisplayName.ifBlank { config.model })
            .put("supportsTools", config.supportsTools)
            .put("contextWindow", config.contextWindow ?: JSONObject.NULL)
    }
}

/** Caller already owns the registry mutation lock. Do not acquire it recursively via applyJson. */
internal suspend fun SettingsStorage.promoteCurrentModel(
    observed: ModelOrderSnapshot,
    providerId: String,
    modelId: String,
): ModelOrderSnapshot? {
    val target = requireNotNull(ModelCandidateBinding(providerId, modelId).normalized())
    val order = observed.order
    val existing = order.candidates.firstOrNull { it.providerId == providerId && it.modelId == modelId }
    val promoted = listOf(existing?.copy(enabled = true) ?: target) + order.candidates.filterNot { it == existing }
    require(promoted.size <= ModelCandidateSettings.MAX_CANDIDATES) { "请先从全局顺序移除一个模型" }
    return commitModelOrder(observed, order.copy(candidates = promoted), providerId, modelId)
}
