package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAccountSummary
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.ProviderLoginPrompt
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.catalogAcceptsChat
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Publish only a catalog verified against the same live account before and after inference. */
internal class SoftwareAccountConnection<C : ModelCallControl>(
    private val load: suspend (String) -> ProviderSetting?,
    private val authorize: (String, String, C, (ProviderLoginPrompt) -> Unit) -> ProviderAccountSummary,
    private val fetch: suspend (ProviderSetting) -> RemoteModelCatalog,
    private val probe: suspend (OpenAiCompatibleProviderSetting, Model) -> Unit,
    private val bindingCurrent: (ProviderCredentialBinding) -> Boolean,
    private val publish: suspend (ProviderSetting) -> Unit,
    private val forget: (String) -> Unit,
    private val recordVerification: suspend (String, Model, ProviderCredentialBinding) -> Unit,
) {
    private val publicationLocks = Array(32) { Mutex() }

    suspend fun connect(
        provider: ProviderSetting,
        controller: C,
        onPrompt: (ProviderLoginPrompt) -> Unit,
        chooseTestModel: suspend (List<SoftwareTestCandidate>) -> String,
    ): SoftwareConnectionResult = publicationLocks[provider.id.hashCode() and (publicationLocks.size - 1)].withLock {
        val profile = ProviderConnectionProfile.forAuthMode(provider.authMode)
        controller.throwIfCancelled()
        require(provider is OpenAiCompatibleProviderSetting && profile != null && provider.isEnabled && !provider.isBuiltIn &&
            provider.id.isNotBlank() && provider.authMode == profile.authMode && provider.baseUrl == profile.baseUrl && provider.endpointMode == profile.endpointMode &&
            provider.sourceType == profile.sourceType && provider.apiKey.isEmpty() && provider.models.isEmpty() &&
            provider.customHeaders.isEmpty() && provider.customBody.isEmpty()) { "软件账号连接参数无效" }
        check(load(provider.id) == null) { "账号已存在，请在对应账号中管理" }
        try {
            val account = authorize(provider.id, provider.authMode, controller, onPrompt)
            controller.throwIfCancelled()
            if (account.needsReauthentication || !account.planEnabled) {
                throw ProviderAuthException("software_account_no_scope", "授权未授予模型调用权限，未添加账号")
            }
            val catalog = try { fetch(provider) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (cancelled: AgentRunCancelledException) { throw cancelled }
            catch (_: Exception) {
                throw ProviderAuthException("software_catalog_unavailable", "授权已返回，但未能读取该账号的模型目录，未添加账号")
            }
            val binding = catalog.accountBinding
            if (!catalog.matches(provider) || binding == null || binding.providerId != provider.id ||
                binding.authMode != provider.authMode || !bindingCurrent(binding)) {
                throw ProviderAuthException("software_session_changed", "授权已失效或更换，请重新接入")
            }
            val models = reconcileRemoteModels(emptyList(), catalog.models, catalog.models.mapTo(mutableSetOf()) { it.modelId },
                provider.authMode).models
            val candidates = models.filter { it.isEnabled && it.catalogAcceptsChat() }
            if (candidates.isEmpty()) {
                throw ProviderAuthException("software_catalog_empty", "该账号没有返回可用的对话模型，未添加账号")
            }
            val selectedId = withTimeoutOrNull(120_000L) {
                chooseTestModel(candidates.map { SoftwareTestCandidate(it.id, it.displayName.ifBlank { it.modelId }) })
            } ?: throw ProviderAuthException("software_confirmation_expired", "试跑确认已超时，未添加账号")
            val tested = candidates.singleOrNull { it.id == selectedId }
                ?: throw ProviderAuthException("software_invalid_test_model", "选择的模型不在当前账号目录中，未添加账号")
            controller.throwIfCancelled()
            currentCoroutineContext().ensureActive()
            if (!bindingCurrent(binding)) {
                throw ProviderAuthException("software_session_changed", "授权已失效或更换，请重新接入")
            }
            try {
                probe(provider, tested)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (cancelled: AgentRunCancelledException) { throw cancelled }
            catch (_: Exception) {
                throw ProviderAuthException("software_inference_unverified", "目录已同步，但模型试跑未通过，未添加账号")
            }
            controller.throwIfCancelled()
            currentCoroutineContext().ensureActive()
            if (!bindingCurrent(binding)) {
                throw ProviderAuthException("software_session_changed", "授权已失效或更换，请重新接入")
            }
            // Preserve the catalog, but do not expose untested models to global selectors by default.
            publish(provider.copy(models = models.map { it.copy(isEnabled = it.id == tested.id) }))
            try { recordVerification(provider.id, tested, binding) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // A failed advisory health write cannot undo a durable publication.
                return@withLock SoftwareConnectionResult(account, models.size, tested.id)
            }
            SoftwareConnectionResult(account, models.size, tested.id)
        } catch (failure: Exception) {
            // Cancellation can occur after a durable publish; never remove credentials from a saved row.
            withContext(NonCancellable) {
                runCatching { if (load(provider.id) == null) forget(provider.id) }
            }
            throw failure
        }
    }
}
