package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderModel
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.repository.LocalModelRecord
import org.json.JSONArray
import org.json.JSONObject

class ModelRoleControlProvider(
    private val storage: SettingsStorage,
    private val catalog: ControlModelCatalog,
    private val localModels: () -> List<LocalModelRecord>,
    private val resolveEntryTextModel: (EntryTextModelRole, ModelRoleBinding, List<ProviderSetting>) -> ProviderModel?,
) : NexoControlProvider {
    override val providerId = "model_roles"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.model_roles",
            title = "模型角色",
            category = "模型",
            summary = "读取辅助、压缩、记忆、自学习和语音整理模型",
        ) { _ -> storage.modelRoleSettings().toJson() }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.model_roles",
                    title = "设置模型角色",
                    category = "模型",
                    summary = "更新指定的模型角色字段；传 null 可清除。记事本和软件管家未指定时跟随全局顺序",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("auxiliaryProviderId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("auxiliaryModelId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("compactionProviderId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("compactionModelId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("memoryProviderId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("memoryModelId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("learningProviderId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("learningModelId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("transcriptProviderId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("transcriptModelId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("promptOptimizationProviderId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("promptOptimizationModelId", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .put("longMessageOptimizationEnabled", JSONObject().put("type", "boolean"))
                                .put("longMessageOptimizationThreshold", JSONObject().put("type", "integer")
                                    .put("minimum", ModelRoleSettings.MIN_LONG_MESSAGE_THRESHOLD)
                                    .put("maximum", ModelRoleSettings.MAX_LONG_MESSAGE_THRESHOLD))
                                .put("floatingAssistantEffort", JSONObject().put("type", JSONArray().put("string").put("null")))
                                .apply {
                                    EntryTextModelRole.entries.forEach { role ->
                                        put(role.providerKey, JSONObject().put("type", JSONArray().put("string").put("null")))
                                        put(role.modelKey, JSONObject().put("type", JSONArray().put("string").put("null")))
                                    }
                                    ModelRoleRoutingControlSupport.appendSchemaProperties(this)
                                },
                        )
                        .put("additionalProperties", false),
                    canRead = true,
                ),
                read = { storage.modelRoleSettings().toJson() },
                snapshot = { _, _ -> storage.modelRoleSettings().toJson() },
                rollback = { _, before ->
                    val settings = before.toModelRoleSettings().normalized()
                    storage.setModelRoleSettings(settings)
                    settings.toJson().put("rolledBack", true)
                },
                execute = { _, parameters ->
                    // Preserve omitted fields so a picker or an older client cannot clear other roles.
                    val before = storage.modelRoleSettings()
                    val patched = before.toJson()
                    patched.keys().asSequence().toList().forEach { key ->
                        if (parameters.has(key)) patched.put(key, parameters.get(key))
                    }
                    val settings = patched.toModelRoleSettings().normalized()
                    catalog.ensureBuiltInsMerged()
                    val providers = catalog.allProviders()
                    fun validate(modelId: String?, providerId: String?, oldModelId: String?, oldProviderId: String?, label: String) {
                        if (modelId == null || (modelId == oldModelId && providerId == oldProviderId)) return
                        requireNotNull(providers.enabledModel(modelId, providerId)) { "${label}模型不存在、已停用或不属于指定提供商" }
                    }
                    validate(settings.auxiliaryModelId, settings.auxiliaryProviderId, before.auxiliaryModelId, before.auxiliaryProviderId, "辅助")
                    validate(settings.compactionModelId, settings.compactionProviderId, before.compactionModelId, before.compactionProviderId, "压缩")
                    validate(settings.memoryModelId, settings.memoryProviderId, before.memoryModelId, before.memoryProviderId, "记忆")
                    validate(settings.learningModelId, settings.learningProviderId, before.learningModelId, before.learningProviderId, "自学习")
                    validate(settings.transcriptModelId, settings.transcriptProviderId, before.transcriptModelId, before.transcriptProviderId, "语音整理")
                    validate(settings.promptOptimizationModelId, settings.promptOptimizationProviderId,
                        before.promptOptimizationModelId, before.promptOptimizationProviderId, "提示词优化")
                    ModelRoleRoutingControlSupport.validateExtendedRoles(settings, before, providers, localModels())
                    EntryTextModelRole.entries.forEach { role ->
                        val binding = settings.entryBinding(role) ?: return@forEach
                        if (binding != before.entryBinding(role)) {
                            requireNotNull(resolveEntryTextModel(role, binding, providers)) {
                                when (role) {
                                    EntryTextModelRole.NOTEBOOK -> "记事本模型不可用，请选择已启用的文本模型"
                                    EntryTextModelRole.FLOATING_ASSISTANT -> "悬浮助手模型不可用"
                                    EntryTextModelRole.APP_MANAGER -> "软件管家模型不可用，请选择支持工具调用的文本模型"
                                }
                            }
                        }
                    }
                    storage.setModelRoleSettings(settings)
                    settings.toJson()
                },
            ),
        )
    }

    private fun ModelRoleSettings.toJson(): JSONObject = ModelRoleRoutingControlSupport.toJson(this)

    private fun JSONObject.toModelRoleSettings(): ModelRoleSettings = ModelRoleRoutingControlSupport.fromJson(this)
}
