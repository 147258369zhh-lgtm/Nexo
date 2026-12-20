package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAccountSummary
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.ProviderLoginPrompt
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

class ProviderAccounts<C : ModelCallControl>(
    private val providers: ProviderStore<*>,
    private val models: ProviderModelStore,
    private val saveProvider: suspend (ProviderSetting) -> ProviderSetting,
    private val syncPreferences: suspend () -> Unit,
    private val readAccount: (String, String) -> ProviderAccountSummary?,
    private val authorize: (String, String, C, (ProviderLoginPrompt) -> Unit) -> ProviderAccountSummary,
    private val revoke: (String, String, C) -> Boolean?,
    private val fetch: suspend (ProviderSetting) -> RemoteModelCatalog,
    bindingCurrent: (ProviderCredentialBinding) -> Boolean,
    forget: (String) -> Unit,
    probe: ProviderProbe<C>,
    health: ProviderConnectionHealthStore,
) : ProviderLoginOperations<C> {
    private val connection = SoftwareAccountConnection(
        load = providers::providerById,
        authorize = authorize,
        fetch = fetch,
        probe = { provider, model -> probe.testDraft(provider.copy(models = listOf(model))).getOrThrow() },
        bindingCurrent = bindingCurrent,
        publish = { saveProvider(it) },
        forget = forget,
        recordVerification = { providerId, model, binding ->
            providers.mutationMutex.withLock {
                val saved = providers.providerById(providerId)
                if (saved?.authMode == binding.authMode && saved.models.any { it.id == model.id && it.modelId == model.modelId && it.isEnabled } &&
                    bindingCurrent(binding)) {
                    val context = providers.preferences.applicationContext()
                    health.recordCatalogSuccess(context, providerId)
                    health.recordModel(context, providerId, model, true, "文本试跑已通过")
                }
            }
        },
    )

    fun draft(profile: ProviderConnectionProfile, label: String, id: String = providers.newId()) =
        OpenAiCompatibleProviderSetting(
            id = id, name = label, baseUrl = profile.baseUrl, sourceType = profile.sourceType,
            endpointMode = profile.endpointMode, authMode = profile.authMode,
        )

    override suspend fun connectNew(provider: ProviderSetting, controller: C,
        onPrompt: (ProviderLoginPrompt) -> Unit,
        chooseTestModel: suspend (List<SoftwareTestCandidate>) -> String,
    ): SoftwareConnectionResult =
        connection.connect(provider, controller, onPrompt, chooseTestModel).also {
            try { syncPreferences() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // Publication is durable. The next runtime refresh can retry the preference sync.
                return@also
            }
        }

    override suspend fun save(provider: ProviderSetting) {
        saveProvider(provider)
        syncPreferences()
    }

    override fun account(providerId: String, authMode: String): ProviderAccountSummary? =
        readAccount(providerId, authMode)

    override fun login(
        providerId: String,
        authMode: String,
        controller: C,
        onPrompt: (ProviderLoginPrompt) -> Unit,
    ): ProviderAccountSummary = authorize(providerId, authMode, controller, onPrompt)

    override suspend fun syncModels(providerId: String, authMode: String): Int {
        val provider = requireNotNull(providers.providerById(providerId)) { "服务商连接不存在" }
        if (provider.authMode != authMode) {
            throw ProviderAuthException("oauth_session_changed", "服务商登录方式已变更，请重新拉取模型")
        }
        val catalog = fetch(provider)
        val result = models.syncRemoteCatalog(catalog)
        syncPreferences()
        return result.fetchedCount
    }

    override fun disconnect(providerId: String, authMode: String, controller: C): Boolean? =
        revoke(providerId, authMode, controller)
}
