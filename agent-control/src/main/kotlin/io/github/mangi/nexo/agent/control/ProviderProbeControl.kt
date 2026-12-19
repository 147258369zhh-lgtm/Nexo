package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.model.withModels
import io.github.mangi.nexo.data.repository.ProviderModelStore
import io.github.mangi.nexo.data.repository.ProviderStore
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

private const val PROBE_AND_ACTIVATE = "settings.provider.probe_and_activate"

fun probeAndActivateModelRegistration(
    providers: ProviderStore<*>,
    models: ProviderModelStore,
    storage: SettingsStorage,
    account: (String, String) -> ProviderCredentialBinding,
    accountCurrent: (ProviderCredentialBinding) -> Boolean,
    permissionMode: suspend () -> AgentPermissionMode,
    failureMessage: (Throwable) -> String,
    test: suspend (Context, ProviderSetting, Model) -> Result<String>,
): NexoControlRegistration = NexoControlRegistration(
    info = NexoControlCapabilityInfo(
        id = PROBE_AND_ACTIVATE,
        title = "软件管家 · 实测模型连通并设为默认",
        category = "模型",
        summary = "发起轻量对话探测验证模型是否真正调通（区分 401/403/404/429/超时），验证通过后可立即激活为默认对话模型",
        danger = NexoControlDanger.CONFIRM,
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put("providerId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                    .put("modelId", JSONObject().put("type", "string").put("maxLength", 200))
                    .put("activateAsDefault", JSONObject().put("type", "boolean")),
            )
            .put("required", JSONArray(listOf("providerId")))
            .put("additionalProperties", false),
        canRead = false,
    ),
    execute = { context, args ->
        val providerId = args.getString("providerId").trim()
        val requestedModelId = args.optString("modelId").trim()
        val activateAsDefault = args.optBoolean("activateAsDefault", true)
        val (provider, candidate) = models.prepareModelProbe(providerId, requestedModelId)
            ?: throw NexoControlException("PROVIDER_NOT_FOUND", "找不到服务商：$providerId")
        val targetModel = candidate
            ?: throw NexoControlException("NO_CHAT_MODEL", "该服务商尚未配置可用文本模型，请先拉取模型列表或指定 modelId")
        val observed = if (activateAsDefault) storage.modelOrderSnapshot(setOf(providerId), includePrevious = true) else null
        val initialMode = permissionMode()
        val binding = if (activateAsDefault && ProviderAuthModes.isOAuth(provider.authMode)) {
            try { account(providerId, provider.authMode) } catch (_: ProviderAuthException) { null }
        } else null
        val probe = test(context, provider, targetModel)
        probe.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val ok = probe.isSuccess
        val activated = if (!ok || observed == null) false else providers.mutationMutex.withLock {
            val current = providers.providerById(provider.id) ?: return@withLock false
            val row = listOf(current).enabledModel(targetModel.id, provider.id)?.model ?: return@withLock false
            if (current.withModels(emptyList()) != provider.withModels(emptyList()) ||
                row.copy(sortOrder = targetModel.sortOrder) != targetModel) return@withLock false
            checkProbeAuthority(context, permissionMode() == initialMode)
            if (ProviderAuthModes.isOAuth(current.authMode) &&
                (binding == null || binding.providerId != current.id || binding.authMode != current.authMode ||
                    !accountCurrent(binding))) return@withLock false
            storage.promoteCurrentModel(observed, provider.id, row.id) != null
        }
        JSONObject()
            .put("providerId", provider.id)
            .put("providerName", provider.name)
            .put("modelId", targetModel.modelId)
            .put("modelRecordId", targetModel.id)
            .put("verified", ok)
            .put("activatedAsDefault", activated)
            .put(
                "message",
                probe.fold(
                    onSuccess = { if (activated) "模型已验证调通并设为默认对话模型" else it },
                    onFailure = { failureMessage(it) },
                ),
            )
    },
)

private suspend fun checkProbeAuthority(context: Context, sameMode: Boolean) {
    currentCoroutineContext().ensureActive()
    RunExecutionScope.current()?.throwIfStopped()
    val origin = currentCoroutineContext()[SettingsControlOrigin]
    if (origin?.grantId != null && !SettingsGrantStore(context).isLiveFor(origin, PROBE_AND_ACTIVATE)) {
        throw NexoControlException("SETTINGS_GRANT_REVOKED", "该设置授权已失效，请重新申请")
    }
    if (!sameMode) throw NexoControlException("APPROVAL_POLICY_CHANGED", "等待期间审批规则已变化，请按当前规则重新请求")
}
