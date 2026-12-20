package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.db.ProviderDao
import io.github.mangi.nexo.data.db.ProviderWithModelsSeed
import io.github.mangi.nexo.data.db.ProviderWithModels
import io.github.mangi.nexo.data.db.toDomain
import io.github.mangi.nexo.data.db.toEntity
import io.github.mangi.nexo.data.db.toModelEntities
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.Settings
import io.github.mangi.nexo.data.model.selectedOrFirstModel
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.withApiKey
import io.github.mangi.nexo.data.model.withModels
import io.github.mangi.nexo.data.model.withSortOrder
import io.github.mangi.nexo.data.provider.BuiltinProviders
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

abstract class ProviderStore<C : Any>(
    internal val preferences: SettingsStorage,
    private val openDao: (Context) -> ProviderDao,
    private val initializeCredentials: (Context) -> Unit,
    private val clearCredentials: (String) -> Unit,
    private val cancelDiscovery: (String) -> Unit,
    private val catalog: (List<ProviderSetting>, () -> List<ProviderSetting>) -> C,
) {
    fun deletedBuiltInProviderIdsFlow(): Flow<Set<String>> = preferences.deletedBuiltInProviderIdsFlow()

    /** 配置与模型共用修改锁，避免旧连接的目录在认证方式切换后落库。 */
    val mutationMutex = Mutex()
    /** Selection repair is serialized so a startup repair cannot restore a stale model. */
    private val selectionMutex = Mutex()

    @Volatile
    private lateinit var applicationContext: Context
    @Volatile
    private lateinit var providerApiKeyCipher: ProviderApiKeyCipher

    /** Last observed provider snapshot, used to render the first settings frame without a
     *  loading-to-content Scaffold replacement. The live flow still overwrites this value. */
    @Volatile
    private var latestProviderSnapshot: List<ProviderSetting>? = null
    private data class SettingsObserver<C : Any>(
        val scope: CoroutineScope,
        val snapshots: StateFlow<Result<C>?>,
    )
    private var settingsObserver: SettingsObserver<C>? = null

    @Synchronized
    fun init(context: Context, cipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context)) {
        settingsObserver?.scope?.cancel()
        settingsObserver = null
        latestProviderSnapshot = null
        initializeCredentials(context)
        providerApiKeyCipher = cipher
        applicationContext = context.applicationContext
    }

    fun isInitialized(): Boolean = ::applicationContext.isInitialized

    @Synchronized
    fun initIfNeeded(context: Context) {
        if (!isInitialized()) init(context)
    }

    private fun isRetiredPackageProvider(id: String): Boolean = id.startsWith("package-ai-")

    fun providersFlow(): Flow<List<ProviderSetting>> =
        dao().providersFlow().distinctUntilChanged().map { providers ->
            providers
                .filterNot { isRetiredPackageProvider(it.provider.id) }
                .map { it.toStoredDomain() }
                .also { latestProviderSnapshot = it }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    fun cachedProviders(): List<ProviderSetting>? = latestProviderSnapshot

    @Synchronized
    fun settingsCatalog(): StateFlow<Result<C>?> {
        settingsObserver?.let { return it.snapshots }
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val snapshots = dao().providersFlow().distinctUntilChanged()
            .map { rawRows ->
                val rows = rawRows.filterNot { isRetiredPackageProvider(it.provider.id) }
                val display = rows.map { row ->
                    row.copy(
                        provider = row.provider.copy(
                            apiKeyCiphertext = "",
                            apiKey = "",
                            systemPrompt = null,
                            customHeadersJson = "[]",
                            customBodyJson = "[]",
                        ),
                        models = row.models.map { it.copy(customHeadersJson = "[]", customBodyJson = "[]") },
                    ).toDomain()
                }
                Result.success(catalog(display) { rows.map { it.toStoredDomain() } })
            }
            .catch { emit(Result.failure(it)) }
            .stateIn(observerScope, SharingStarted.WhileSubscribed(5_000), initialValue = null)
        settingsObserver = SettingsObserver(observerScope, snapshots)
        return snapshots
    }

    fun settingsFlow(): Flow<Settings> =
        preferences.settingsFlow()

    suspend fun settings(): Settings =
        preferences.settings()

    suspend fun allProviders(): List<ProviderSetting> =
        dao().providers()
            .filterNot { isRetiredPackageProvider(it.provider.id) }
            .map { it.readAndMigrateKey() }
            .sortedBy(ProviderSetting::sortOrder)

    suspend fun providerById(id: String): ProviderSetting? = readProvider(id, requireReadableKey = false)

    // An unavailable secret may be displayed as empty, but must never be saved as a cleared key.
    private suspend fun readProvider(id: String, requireReadableKey: Boolean): ProviderSetting? =
        if (isRetiredPackageProvider(id)) null else dao().providerById(id)?.readAndMigrateKey(requireReadableKey)

    private suspend fun ProviderWithModels.readAndMigrateKey(requireReadableKey: Boolean = false): ProviderSetting {
        val value = toStoredDomain(requireReadableKey)
        val old = provider.apiKeyCiphertext
        if (value.apiKey.isNotEmpty() && old.startsWith(ProviderApiKeyCipher.LEGACY_PREFIX)) {
            try {
                dao().migrateApiKey(provider.id, old, providerApiKeyCipher.encrypt(provider.id, value.apiKey))
            } catch (failure: Exception) {
                if (failure is java.util.concurrent.CancellationException || failure is InterruptedException) throw failure
                io.github.mangi.nexo.core.AndroidAgentLogger.warnThrottled("provider_migration") {
                    "供应商密钥升级失败，保留原值并等待重试"
                }
            }
        }
        return value
    }

    private suspend fun existingForEdit(updated: ProviderSetting): ProviderSetting =
        requireNotNull(readProvider(updated.id, requireReadableKey =
            updated.authMode == ProviderAuthModes.API_KEY && updated.apiKey.isBlank())) { "Provider 不存在" }

    fun providerByIdSync(id: String): ProviderSetting? {
        if (isRetiredPackageProvider(id)) return null
        latestProviderSnapshot?.firstOrNull { it.id == id }?.let { return it }
        return dao().providerByIdSync(id)?.toStoredDomain()
    }

    fun providerByIdFlow(id: String): Flow<ProviderSetting?> =
        dao().providerByIdFlow(id).distinctUntilChanged()
            .map { it?.takeUnless { row -> isRetiredPackageProvider(row.provider.id) }?.toStoredDomain() }
            .flowOn(Dispatchers.IO)

    suspend fun providerByModelId(modelId: String): ProviderSetting? =
        dao().providerByModelId(modelId)
            ?.takeUnless { isRetiredPackageProvider(it.provider.id) }
            ?.toStoredDomain()

    suspend fun addProvider(provider: ProviderSetting): ProviderSetting {
        val added = mutationMutex.withLock {
            require(dao().providerById(provider.id) == null) { "提供商编号已存在" }
            val nextOrder = (allProviders().maxOfOrNull { it.sortOrder } ?: -1) + 1
            provider.withSortOrder(nextOrder).also {
                replaceProvider(it)
                if (BuiltinProviders.providerById(provider.id) != null) {
                    preferences.clearDeletedBuiltInProvider(provider.id)
                }
            }
        }
        repairSelection()
        return added
    }

    suspend fun updateProvider(provider: ProviderSetting) {
        mutationMutex.withLock {
            val previous = existingForEdit(provider)
            val updated = provider.toStoredEntity()
            if (previous.authMode != provider.authMode) {
                forgetCredentials(provider.id)
            }
            require(dao().updateProvider(updated) == 1) { "Provider 不存在" }
        }
        repairSelection()
    }

    /** Generic configuration edits leave models alone. Explicit additions use the latest rows. */
    suspend fun updateConnection(
        expected: ProviderSetting,
        updated: ProviderSetting,
        requestedModelIds: List<String>,
    ): ProviderSetting {
        val saved = mutationMutex.withLock {
            require(expected.id == updated.id)
            val current = existingForEdit(updated)
            check(expected.withModels(emptyList()) == current.withModels(emptyList())) { "提供商配置已变化，请重新打开" }
            require(updated.authMode == current.authMode)
            requireSafeConnectionUpdate(current, updated)
            val additions = newProviderModels(current.models, requestedModelIds)
            dao().updateConnection(updated.toStoredEntity(), updated.withModels(additions).toModelEntities())
            requireNotNull(providerById(current.id))
        }
        repairSelection()
        return saved
    }

    suspend fun replaceModels(providerId: String, models: List<Model>) {
        mutationMutex.withLock { replaceModelsLocked(providerId, models) }
    }

    internal suspend fun replaceModelsLocked(providerId: String, models: List<Model>) {
        val provider = requireNotNull(providerById(providerId)) { "Provider 不存在" }
        dao().replaceModels(
            providerId = providerId,
            models = provider.withModels(models).toModelEntities(),
        )
    }

    suspend fun deleteProvider(id: String) {
        val deleted = mutationMutex.withLock {
            val provider = providerById(id) ?: return@withLock false
            cancelDiscovery(id)
            forgetCredentials(id)
            if (provider.isBuiltIn || BuiltinProviders.providerById(id) != null) {
                preferences.markBuiltInProviderDeleted(id)
            }
            dao().deleteProvider(id)
            true
        }
        if (!deleted) return
        preferences.clearSelectedModelIdForProvider(id)
        repairSelection()
    }

    suspend fun copyProvider(id: String): ProviderSetting? {
        val copy = mutationMutex.withLock {
            val source = providerById(id) ?: return@withLock null
            val nextOrder = (allProviders().maxOfOrNull { it.sortOrder } ?: -1) + 1
            source.deepCopy(
                id = newId(),
                name = "${source.name} 副本",
                sortOrder = nextOrder,
                builtIn = false,
            ).also { replaceProvider(it) }
        } ?: return null
        repairSelection()
        return copy
    }

    suspend fun resetBuiltIn(id: String) {
        val builtIn = BuiltinProviders.providerById(id) ?: return
        mutationMutex.withLock {
            val current = readProvider(id, requireReadableKey = true)
            forgetCredentials(id)
            preferences.clearDeletedBuiltInProvider(id)
            val nextOrder = current?.sortOrder ?: ((allProviders().maxOfOrNull { it.sortOrder } ?: -1) + 1)
            val restored = seedOfficialModelsIfEmpty(
                current
                    ?.let { existing ->
                        builtIn.withApiKey(existing.apiKey.takeIf { existing.authMode == ProviderAuthModes.API_KEY }.orEmpty())
                            .withSortOrder(existing.sortOrder)
                    }
                    ?: builtIn.withSortOrder(nextOrder)
            )
            replaceProvider(restored)
        }
        repairSelection()
    }

    suspend fun restoreAllDeletedBuiltIns(): Int {
        val dismissed = preferences.deletedBuiltInProviderIds()
        if (dismissed.isEmpty()) return 0
        preferences.clearAllDeletedBuiltInProviders()
        ensureBuiltInsMerged()
        return dismissed.count { BuiltinProviders.providerById(it) != null }
    }

    suspend fun ensureBuiltInsMerged() {
        mutationMutex.withLock { mergeBuiltInsLocked() }
        repairSelection()
    }

    suspend fun repairSelection(): Settings = selectionMutex.withLock {
        val providers = allProviders()
        val (settings, revision) = preferences.settingsWithModelSelectionRevision()
        val selectedProvider = providers.firstOrNull { it.id == settings.selectedProviderId && it.isEnabled }
            ?: providers.firstOrNull { it.isEnabled }
        val activeModel = selectedProvider
            ?.takeIf { it.id == settings.selectedProviderId }
            ?.models
            ?.firstOrNull { it.id == settings.selectedModelId && it.isEnabled && it.isChatModel() }
        val rememberedModelId = selectedProvider?.let {
            preferences.selectedModelIdForProvider(it.id)
        }
        val selectedModel = activeModel ?: selectedProvider?.selectedOrFirstModel(rememberedModelId)
        val repaired = settings.copy(
            selectedProviderId = selectedProvider?.id,
            selectedModelId = selectedModel?.id,
        )
        val selectionChanged = repaired.selectedProviderId != settings.selectedProviderId ||
            repaired.selectedModelId != settings.selectedModelId
        val providerMemoryNeedsMigration = repaired.selectedProviderId != null &&
            repaired.selectedModelId != null &&
            rememberedModelId != repaired.selectedModelId
        if (selectionChanged || providerMemoryNeedsMigration) {
            val applied = preferences.setSelectionIfRevision(repaired.selectedProviderId, repaired.selectedModelId, revision)
            if (!applied) return@withLock preferences.settings()
        }
        repaired
    }

    fun newId(): String = UUID.randomUUID().toString()

    private suspend fun forgetCredentials(providerId: String) = withContext(Dispatchers.IO) {
        clearCredentials(providerId)
    }

    internal fun dao(): ProviderDao = openDao(appContext())

    private fun appContext(): Context {
        check(::applicationContext.isInitialized) {
            "ProviderRepository.init(context) must be called in Application.onCreate()"
        }
        return applicationContext
    }

    internal suspend fun insertProviders(providers: List<ProviderSetting>) {
        dao().insertProvidersWithModels(
            providers.map { provider ->
                ProviderWithModelsSeed(
                    provider = provider.toStoredEntity(),
                    models = provider.toModelEntities(),
                )
            }
        )
    }

    private suspend fun replaceProvider(provider: ProviderSetting) {
        dao().replaceProvider(
            provider = provider.toStoredEntity(),
            models = provider.toModelEntities(),
        )
    }

    private fun ProviderWithModels.toStoredDomain(requireReadableKey: Boolean = false): ProviderSetting {
        val key = if (provider.authMode == ProviderAuthModes.API_KEY) {
            try {
                providerApiKeyCipher.decrypt(provider.id, provider.apiKeyCiphertext)
            } catch (failure: ProviderApiKeyUnavailable) {
                if (requireReadableKey) throw failure
                io.github.mangi.nexo.core.AndroidAgentLogger.warnThrottled("provider_api_key_unavailable") {
                    "Provider API key is unavailable"
                }
                ""
            }
        } else ""
        return toDomain(key)
    }

    private fun ProviderSetting.toStoredEntity() = toEntity(
        if (authMode == ProviderAuthModes.API_KEY) providerApiKeyCipher.encrypt(id, apiKey) else "",
    ).let { entity ->
        val healedName = normalizeGatewayDisplayName(entity.id, entity.endpointMode, entity.name)
        if (healedName == entity.name) entity else entity.copy(name = healedName)
    }

    private fun ProviderSetting.deepCopy(
        id: String,
        name: String,
        sortOrder: Int,
        builtIn: Boolean,
    ): ProviderSetting {
        val copiedModels = models.mapIndexed { index, model ->
            model.copy(id = newId(), isBuiltIn = builtIn, sortOrder = index)
        }
        return when (this) {
            is OpenAiCompatibleProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )

            is GeminiProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )

            is AnthropicProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )

            is CustomProviderSetting -> copy(
                id = id,
                name = name,
                sortOrder = sortOrder,
                isBuiltIn = builtIn,
                models = copiedModels,
            )
        }
    }
}
