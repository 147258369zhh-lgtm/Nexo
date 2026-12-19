package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.enabledModel
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject

class ModelCatalogControlProvider(
    private val storage: SettingsStorage,
    private val catalog: ControlModelCatalog,
) : NexoControlProvider {
    override val providerId = "model_catalog"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "state.current_model",
                    title = "当前模型",
                    category = "状态",
                    summary = "读取当前默认模型与工具支持状态，不暴露密钥",
                    danger = NexoControlDanger.SAFE,
                    parameters = JSONObject(),
                    canRead = true,
                ),
                read = {
                    val config = catalog.primaryRuntimeConfig()
                        ?: throw NexoControlException("MODEL_NOT_CONFIGURED", "尚未配置可用模型")
                    val internalId = catalog.providerById(config.providerId)
                        ?.models
                        ?.firstOrNull { it.modelId == config.model }
                        ?.id
                    JSONObject()
                        .put("providerId", config.providerId)
                        .put("providerName", config.providerName)
                        .put("id", internalId ?: config.model)
                        .put("modelId", config.model)
                        .put("modelName", config.modelDisplayName.ifBlank { config.model })
                        .put("supportsTools", config.supportsTools)
                        .put("contextWindow", config.contextWindow ?: JSONObject.NULL)
                },
                execute = { _, _ ->
                    throw NexoControlException("CAPABILITY_READ_ONLY", "当前模型状态只能读取")
                },
            ),
        )
        registerReadOnly(
            id = "state.models",
            title = "模型目录",
            category = "模型",
            summary = "读取已配置提供商及模型能力，不暴露 API 密钥",
        ) { _ ->
            catalog.ensureBuiltInsMerged()
            val providers = catalog.allProviders()
            JSONObject().put(
                "providers",
                JSONArray().also { providerArray ->
                    providers.forEach { provider ->
                        providerArray.put(
                            JSONObject()
                                .put("id", provider.id)
                                .put("name", provider.name)
                                .put("enabled", provider.isEnabled)
                                .put("builtIn", provider.isBuiltIn)
                                .put("sourceType", provider.sourceType)
                                .put(
                                    "models",
                                    JSONArray().also { modelArray ->
                                        provider.models.sortedBy { it.sortOrder }.forEach { model ->
                                            modelArray.put(
                                                JSONObject()
                                                    .put("id", model.id)
                                                    .put("modelId", model.modelId)
                                                    .put("name", model.displayName)
                                                    .put("enabled", model.isEnabled)
                                                    .put("contextWindow", model.contextWindow ?: JSONObject.NULL)
                                                    .put("contextWindowOverride", model.contextWindowOverride ?: JSONObject.NULL)
                                                    .put("supportsTools", model.supportsTools)
                                                    .put("supportsVision", model.supportsVision)
                                                    .put("supportsReasoning", model.supportsReasoning),
                                            )
                                        }
                                    },
                                ),
                        )
                    }
                },
            )
        }
        registerReadOnly(
            id = "state.model_fallback",
            title = "全局顺序中的备用模型",
            category = "模型",
            summary = "从同一条全局模型顺序读取首位之后的条目",
        ) { _ ->
            storage.modelCandidateSettings().let { it.copy(candidates = it.candidates.drop(1)).toJson() }
        }
        registerReadOnly(
            id = "state.model_candidates",
            title = "全局模型顺序",
            category = "模型",
            summary = "读取会话、自动任务与会议共用的模型顺序",
        ) { _ ->
            storage.modelCandidateSettings().toJson()
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.model_candidates",
                    title = "设置全局模型顺序",
                    category = "模型",
                    summary = "按数组顺序设置所有运行共用的主备模型，不修改专用模型绑定",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("globalOrder", JSONObject().put("type", "boolean"))
                                .put("candidates", JSONObject()
                                    .put("type", "array")
                                    .put("maxItems", ModelCandidateSettings.MAX_CANDIDATES)
                                    .put("items", JSONObject()
                                        .put("type", "object")
                                        .put("properties", JSONObject()
                                            .put("providerId", JSONObject().put("type", "string"))
                                            .put("modelId", JSONObject().put("type", "string"))
                                            .put("enabled", JSONObject().put("type", "boolean"))
                                            .put("purpose", JSONObject().put("type", "string"))
                                            .put("requiredTools", JSONObject().put("type", "boolean"))
                                            .put("requiredVision", JSONObject().put("type", "boolean"))
                                            .put("minimumContextWindow", JSONObject()
                                                .put("type", JSONArray().put("integer").put("null")))
                                            .put("priority", JSONObject().put("type", "integer")))
                                        .put("required", JSONArray().put("providerId").put("modelId")))
                                .put("required", JSONArray().put("candidates")))),
                    canRead = true,
                ),
                read = { storage.modelCandidateSettings().toJson() },
                snapshot = { _, _ -> storage.modelOrderSnapshot().auditJson() },
                prepare = { parameters, restore ->
                    if (restore == null) prepareOrder(parameters) else storage.prepareRestore(restore)
                },
            ),
        )
    }

    private suspend fun prepareOrder(parameters: JSONObject): PreparedControlMutation {
        require(parameters.optJSONArray("candidates") != null) { "缺少候选顺序数组" }
        val order = parameters.toModelCandidateSettings().copy(globalOrder = true).normalized()
        val head = selection(order)
        val observed = storage.modelOrderSnapshot(setOfNotNull(head?.providerId), includePrevious = true)
        return PreparedControlMutation(observed.auditJson()) {
            val written = checkNotNull(storage.commitModelOrder(observed, order, head?.providerId, head?.modelId)) {
                "SETTINGS_CHANGED_SINCE_AUDIT"
            }
            ControlCommit(written.order.toJson(), written.auditJson())
        }
    }

    private suspend fun selection(settings: ModelCandidateSettings): ModelCandidateBinding? {
        val first = settings.candidates.firstOrNull { it.enabled } ?: return null
        // The local catalog prefers a usable chat model. Direct agent requests retain their first enabled binding.
        if (currentCoroutineContext()[SettingsControlOrigin]?.actor != SettingsActorKind.LOCAL_USER) return first
        val providers = catalog.allProviders()
        return settings.candidates.firstOrNull {
            it.enabled && providers.enabledModel(it.modelId, it.providerId)?.provider?.let(catalog.credentialReady) == true
        } ?: first
    }
}
