package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.ProviderWithModelsSeed
import io.github.mangi.nexo.data.db.ProviderWithModels
import io.github.mangi.nexo.data.db.toDomain
import io.github.mangi.nexo.data.db.toEntity
import io.github.mangi.nexo.data.db.toModelEntities
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.Settings
import io.github.mangi.nexo.data.model.selectedOrFirstModel
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.withApiKey
import io.github.mangi.nexo.data.model.withModels
import io.github.mangi.nexo.data.model.withSortOrder
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.model.ProviderSourceTypes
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

internal object ProviderRepository {
    fun deletedBuiltInProviderIdsFlow(): Flow<Set<String>> = SettingsDataStore.deletedBuiltInProviderIdsFlow()

    /** 配置与模型共用修改锁，避免旧连接的目录在认证方式切换后落库。 */
    internal val mutationMutex = Mutex()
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
    private data class SettingsObserver(
        val scope: CoroutineScope,
        val snapshots: StateFlow<Result<SettingsCatalog>?>,
    )
    private var settingsObserver: SettingsObserver? = null

    @Synchronized
    fun init(context: Context, cipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context)) {
        settingsObserver?.scope?.cancel()
        settingsObserver = null
        latestProviderSnapshot = null
        providerApiKeyCipher = cipher
        applicationContext = context.applicationContext
        ProviderCredentialRepository.init(context)
    }

    fun isInitialized(): Boolean = ::applicationContext.isInitialized

    fun initIfNeeded(context: Context) {
        if (!isInitialized()) init(context)
    }

    private const val RETIRED_PACKAGE_PROVIDER_PREFIX = "package-ai-"
    private fun isRetiredPackageProvider(id: String): Boolean = id.startsWith(RETIRED_PACKAGE_PROVIDER_PREFIX)

    fun providersFlow(): Flow<List<ProviderSetting>> =
        dao().providersFlow().distinctUntilChanged().map { providers ->
            providers
                .filterNot { isRetiredPackageProvider(it.provider.id) }
                .map { it.toStoredDomain() }
                .also { latestProviderSnapshot = it }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    internal fun cachedProviders(): List<ProviderSetting>? = latestProviderSnapshot

    /** Display state excludes keys and all custom request values, including model overrides. */
    internal class SettingsCatalog(
        val providers: List<ProviderSetting>,
        private val resolveConfiguration: () -> List<ProviderSetting>,
    ) {
        suspend fun <T> checkConfiguration(project: suspend (List<ProviderSetting>) -> T): T =
            withContext(Dispatchers.IO) { project(resolveConfiguration()) }
    }

    @Synchronized
    fun settingsCatalog(): StateFlow<Result<SettingsCatalog>?> {
        settingsObserver?.let { return it.snapshots }
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val snapshots = dao().providersFlow().distinctUntilChanged()
            .map { rawRows ->
                val rows = rawRows.filterNot { isRetiredPackageProvider(it.provider.id) }
                val display = rows.map { row ->
                    val normalizedName = normalizeGatewayDisplayName(
                        id = row.provider.id,
                        endpointMode = row.provider.endpointMode,
                        rawName = row.provider.name,
                    )
                    row.copy(
                        provider = row.provider.copy(
                            name = normalizedName,
                            apiKeyCiphertext = "",
                            apiKey = "",
                            systemPrompt = null,
                            customHeadersJson = "[]",
                            customBodyJson = "[]",
                        ),
                        models = row.models.map { it.copy(customHeadersJson = "[]", customBodyJson = "[]") },
                    ).toDomain()
                }
                Result.success(SettingsCatalog(display) { rows.map { it.toStoredDomain() } })
            }
            .catch { emit(Result.failure(it)) }
            .stateIn(observerScope, SharingStarted.WhileSubscribed(5_000), initialValue = null)
        settingsObserver = SettingsObserver(observerScope, snapshots)
        return snapshots
    }

    fun settingsFlow(): Flow<Settings> =
        SettingsDataStore.settingsFlow()

    suspend fun settings(): Settings =
        SettingsDataStore.settings()

    suspend fun allProviders(): List<ProviderSetting> =
        dao().providers()
            .filterNot { isRetiredPackageProvider(it.provider.id) }
            .map { it.toStoredDomain() }
            .sortedBy(ProviderSetting::sortOrder)

    suspend fun providerById(id: String): ProviderSetting? =
        if (isRetiredPackageProvider(id)) null else dao().providerById(id)?.toStoredDomain()

    internal fun providerByIdSync(id: String): ProviderSetting? {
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
            val nextOrder = (allProviders().maxOfOrNull { it.sortOrder } ?: -1) + 1
            provider.withSortOrder(nextOrder).also { replaceProvider(it) }
        }
        repairSelection()
        return added
    }

    suspend fun updateProvider(provider: ProviderSetting) {
        mutationMutex.withLock {
            val previous = requireNotNull(providerById(provider.id)) { "Provider 不存在" }
            val updated = provider.toStoredEntity()
            if (previous.authMode != provider.authMode) {
                forgetCredentials(provider.id)
            }
            require(dao().updateProvider(updated) == 1) { "Provider 不存在" }
        }
        repairSelection()
    }

    internal suspend fun replaceModels(providerId: String, models: List<Model>) {
        val provider = requireNotNull(providerById(providerId)) { "Provider 不存在" }
        dao().replaceModels(
            providerId = providerId,
            models = provider.withModels(models).toModelEntities(),
        )
    }

    suspend fun deleteProvider(id: String) {
        val deleted = mutationMutex.withLock {
            val provider = providerById(id) ?: return@withLock false
            ProviderSettingsService.cancelDiscovery(id)
            forgetCredentials(id)
            if (provider.isBuiltIn || BuiltinProviders.providerById(id) != null) {
                SettingsDataStore.markBuiltInProviderDeleted(id)
            }
            dao().deleteProvider(id)
            true
        }
        if (!deleted) return
        SettingsDataStore.clearSelectedModelIdForProvider(id)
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
            val current = providerById(id)
            forgetCredentials(id)
            SettingsDataStore.clearDeletedBuiltInProvider(id)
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
        val dismissed = SettingsDataStore.deletedBuiltInProviderIds()
        if (dismissed.isEmpty()) return 0
        SettingsDataStore.clearAllDeletedBuiltInProviders()
        ensureBuiltInsMerged()
        return dismissed.count { BuiltinProviders.providerById(it) != null }
    }

    suspend fun ensureBuiltInsMerged() {
        mutationMutex.withLock {
            val current = allProviders()
            val dismissed = SettingsDataStore.deletedBuiltInProviderIds()
            val alreadySeeded = SettingsDataStore.isBuiltInsSeeded() || SettingsDataStore.officialModelCatalogRevision() > 0
            if (current.isEmpty()) {
                if (alreadySeeded && dismissed.isNotEmpty()) {
                    return@withLock
                }
                val initial = BuiltinProviders.PROVIDERS
                    .filterNot { it.id in dismissed }
                    .map(::seedOfficialModelsIfEmpty)
                if (initial.isNotEmpty()) {
                    insertProviders(initial)
                }
                SettingsDataStore.markBuiltInsSeeded()
                SettingsDataStore.setOfficialModelCatalogRevision(OfficialModelCatalog.CURRENT_REVISION)
                return@withLock
            }

            val existingIds = current.mapTo(mutableSetOf()) { it.id }
            healPersistedGatewayNames()
            val missing = BuiltinProviders.PROVIDERS.filterNot { it.id in existingIds || it.id in dismissed }
            if (missing.isNotEmpty()) {
                val nextOrder = (current.maxOfOrNull { it.sortOrder } ?: -1) + 1
                insertProviders(missing.mapIndexed { index, provider ->
                    seedOfficialModelsIfEmpty(provider.withSortOrder(nextOrder + index))
                })
            }
            SettingsDataStore.markBuiltInsSeeded()
            val appliedRevision = SettingsDataStore.officialModelCatalogRevision()
            if (appliedRevision < OfficialModelCatalog.CURRENT_REVISION) {
                if (appliedRevision < 2) {
                    current.filter(::isBuiltInOfficialOpenAiProvider)
                        .forEach { refreshOpenAiPresets(it, appliedRevision) }
                }
                current.filter {
                    it.isBuiltIn && it.authMode == ProviderAuthModes.API_KEY && BuiltinProviders.providerById(it.id) != null
                }.forEach { provider ->
                    val additions = if (ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.OPENAI) {
                        emptyList()
                    } else OfficialModelCatalog.modelsAddedSince(provider, appliedRevision)
                    dao().appendModelsIfAbsent(
                        providerId = provider.id,
                        candidates = provider.withModels(additions).toModelEntities(),
                    )
                    if (appliedRevision < 1) {
                        refreshLegacyCatalogReasoningCapabilities(provider)
                    }
                }
                if (appliedRevision < 6) {
                    current.forEach { provider ->
                        fillKnownCatalogCapabilities(requireNotNull(providerById(provider.id)))
                    }
                }
                SettingsDataStore.setOfficialModelCatalogRevision(OfficialModelCatalog.CURRENT_REVISION)
            }
        }
        repairSelection()
    }

    private suspend fun refreshOpenAiPresets(provider: ProviderSetting, revision: Int) {
        val currentPresets = OfficialModelCatalog.modelsForProvider(provider)
        val currentIds = currentPresets.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
        val retained = provider.models.filter { it.source != ModelSource.CATALOG || it.modelId.normalizedModelId() in currentIds }
        // 已有远端目录或用户清空的连接不能再由预设填充。
        val additions = if (provider.models.any { it.source == ModelSource.CATALOG } &&
            provider.models.none { it.source == ModelSource.REMOTE }
        ) OfficialModelCatalog.modelsAddedSince(provider, revision) else emptyList()
        val existingIds = retained.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
        val nextOrder = (retained.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val updated = retained + additions.filterNot { it.modelId.normalizedModelId() in existingIds }
            .mapIndexed { index, model -> model.copy(id = newId(), sortOrder = nextOrder + index) }
        if (updated != provider.models) replaceModels(provider.id, updated)
    }

    /**
     * Catalog migrations are owned by the bundled official providers. A custom or OAuth
     * provider may also resolve to the OpenAI API format, but its model IDs belong to the user
     * (or the signed-in account) and must never be replaced by the bundled catalog.
     */
    private fun isBuiltInOfficialOpenAiProvider(provider: ProviderSetting): Boolean =
        provider.isBuiltIn &&
            BuiltinProviders.providerById(provider.id) != null &&
            ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.OPENAI

    private suspend fun fillKnownCatalogCapabilities(provider: ProviderSetting) {
        val presets = OfficialModelCatalog.modelsForProvider(provider).associateBy { it.modelId.normalizedModelId() }
        val updated = provider.models.map { model ->
            val preset = presets[model.modelId.normalizedModelId()] ?: return@map model
            if (model.source == ModelSource.MANUAL) return@map model
            val catalogWindow = if (model.source == ModelSource.REMOTE) {
                model.contextWindow
            } else {
                preset.contextWindow ?: model.contextWindow
            }
            val useCatalogCapabilities = model.source == ModelSource.CATALOG && model.attachment == null &&
                model.inputModalities.map(String::lowercase) == listOf(Model.TEXT_MODALITY)
            val repaired = model.copy(
                contextWindow = model.contextWindow ?: catalogWindow,
                inputModalities = if (useCatalogCapabilities) preset.inputModalities else model.inputModalities,
                outputModalities = if (model.source == ModelSource.CATALOG &&
                    model.outputModalities.map(String::lowercase) == listOf(Model.TEXT_MODALITY)
                ) preset.outputModalities else model.outputModalities,
                attachment = model.attachment ?: preset.attachment.takeIf { model.source == ModelSource.CATALOG },
                toolCall = model.toolCall ?: preset.toolCall.takeIf { model.source == ModelSource.CATALOG },
                reasoning = model.reasoning ?: preset.reasoning.takeIf { model.source == ModelSource.CATALOG },
                reasoningCapabilities = if (model.reasoning == false) {
                    null
                } else {
                    model.reasoningCapabilities ?: preset.reasoningCapabilities.takeIf { model.source == ModelSource.CATALOG }
                },
                structuredOutput = model.structuredOutput
                    ?: preset.structuredOutput.takeIf { model.source == ModelSource.CATALOG },
                supportsTemperature = model.supportsTemperature
                    ?: preset.supportsTemperature.takeIf { model.source == ModelSource.CATALOG },
            )
            if (repaired == model) model else repaired
        }
        if (updated != provider.models) replaceModels(provider.id, updated)
    }

    suspend fun repairSelection(): Settings = selectionMutex.withLock {
        val providers = allProviders()
        val (settings, revision) = SettingsDataStore.settingsWithModelSelectionRevision()
        val selectedProvider = providers.firstOrNull { it.id == settings.selectedProviderId && it.isEnabled }
            ?: providers.firstOrNull { it.isEnabled }
        val activeModel = selectedProvider
            ?.takeIf { it.id == settings.selectedProviderId }
            ?.models
            ?.firstOrNull { it.id == settings.selectedModelId && it.isEnabled && it.isChatModel() }
        val rememberedModelId = selectedProvider?.let {
            SettingsDataStore.selectedModelIdForProvider(it.id)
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
            val applied = SettingsDataStore.setSelectionIfRevision(repaired.selectedProviderId, repaired.selectedModelId, revision)
            if (!applied) return@withLock SettingsDataStore.settings()
        }
        repaired
    }

    fun newId(): String = UUID.randomUUID().toString()

    private suspend fun forgetCredentials(providerId: String) = withContext(Dispatchers.IO) {
        ProviderCredentialRepository.forget(providerId)
    }

    private fun dao() =
        NexoDatabase.get(appContext()).providerDao()

    private fun appContext(): Context {
        check(::applicationContext.isInitialized) {
            "ProviderRepository.init(context) must be called in Application.onCreate()"
        }
        return applicationContext
    }

    private suspend fun replaceProvider(provider: ProviderSetting) {
        dao().replaceProvider(
            provider = provider.toStoredEntity(),
            models = provider.toModelEntities(),
        )
    }

    private suspend fun insertProviders(providers: List<ProviderSetting>) {
        dao().insertProvidersWithModels(
            providers.map { provider ->
                ProviderWithModelsSeed(
                    provider = provider.toStoredEntity(),
                    models = provider.toModelEntities(),
                )
            }
        )
    }

    private suspend fun healPersistedGatewayNames() {
        dao().providers().forEach { row ->
            val healed = normalizeGatewayDisplayName(
                id = row.provider.id,
                endpointMode = row.provider.endpointMode,
                rawName = row.provider.name,
            )
            if (healed != row.provider.name) {
                dao().updateProvider(row.provider.copy(name = healed))
            }
        }
    }

    private fun ProviderWithModels.toStoredDomain(): ProviderSetting {
        val key = if (provider.authMode == ProviderAuthModes.API_KEY) {
            try {
                providerApiKeyCipher.decrypt(provider.id, provider.apiKeyCiphertext)
            } catch (_: ProviderApiKeyUnavailable) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warnThrottled("provider_api_key_unavailable") {
                    "Provider API key is unavailable"
                }
                ""
            }
        } else ""
        val normalizedName = normalizeGatewayDisplayName(
            id = provider.id,
            endpointMode = provider.endpointMode,
            rawName = provider.name,
        )
        return copy(provider = provider.copy(name = normalizedName)).toDomain(key)
    }

    private fun ProviderSetting.toStoredEntity() = toEntity(
        if (authMode == ProviderAuthModes.API_KEY) providerApiKeyCipher.encrypt(id, apiKey) else "",
    ).let { entity ->
        val healedName = normalizeGatewayDisplayName(entity.id, entity.endpointMode, entity.name)
        if (healedName == entity.name) entity else entity.copy(name = healedName)
    }

    private fun seedOfficialModelsIfEmpty(provider: ProviderSetting): ProviderSetting {
        if (provider.models.isNotEmpty() || ProviderAuthModes.isOAuth(provider.authMode)) return provider
        val seededModels = OfficialModelCatalog.modelsForProvider(provider)
        return if (seededModels.isEmpty()) provider else provider.withModels(seededModels)
    }

    private suspend fun refreshLegacyCatalogReasoningCapabilities(provider: ProviderSetting) {
        val legacyCapabilities = when (provider.id) {
            BuiltinProviders.ANTHROPIC_ID -> mapOf("claude-fable-5" to ModelReasoningCapabilities(
                supportedEfforts = listOf(
                    ReasoningEffort.LOW,
                    ReasoningEffort.MEDIUM,
                    ReasoningEffort.HIGH,
                    ReasoningEffort.XHIGH,
                    ReasoningEffort.MAX,
                ),
                defaultEffort = ReasoningEffort.HIGH,
                defaultEnabled = true,
                canDisable = true,
            ))
            BuiltinProviders.STEPFUN_ID -> mapOf("step-3.7-flash" to ModelReasoningCapabilities(
                defaultEnabled = true,
                mandatory = true,
            ))
            else -> return
        }
        val updatedJsonByModelId = provider.withModels(OfficialModelCatalog.modelsForProvider(provider))
            .toModelEntities()
            .associate { it.modelId to it.reasoningCapabilitiesJson }
        val storedRowsById = dao().models(provider.id).associateBy { it.id }
        provider.models.forEach { storedModel ->
            val previousCapabilities = legacyCapabilities[storedModel.modelId] ?: return@forEach
            if (storedModel.source != ModelSource.CATALOG ||
                storedModel.reasoningCapabilities != previousCapabilities
            ) return@forEach
            val updatedJson = updatedJsonByModelId[storedModel.modelId] ?: return@forEach
            val storedRow = storedRowsById[storedModel.id] ?: return@forEach
            if (updatedJson == storedRow.reasoningCapabilitiesJson) return@forEach
            dao().updateCatalogReasoningCapabilitiesIfUnchanged(
                providerId = provider.id,
                modelId = storedModel.id,
                apiModelId = storedModel.modelId,
                previousJson = storedRow.reasoningCapabilitiesJson,
                updatedJson = updatedJson,
            )
        }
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

private val LEGACY_GATEWAY_TOKEN_REGEX = Regex("""喜鹊|magpie""", RegexOption.IGNORE_CASE)
private val LEGACY_PARENTHESIZED_REGEX = Regex(
    """\s*[（(]\s*(?:喜鹊|magpie)(?:\s*(?:多账号)?(?:反代)?(?:账号)?(?:网关|gateway|relay))?\s*[)）]""",
    RegexOption.IGNORE_CASE,
)
private val LEGACY_GATEWAY_PHRASE_REGEX = Regex(
    """喜鹊(?:多账号)?(?:反代)?(?:账号)?网关|magpie\s*(?:multi[- ]?account\s*)?(?:relay\s*)?gateway""",
    RegexOption.IGNORE_CASE,
)
private val LEGACY_RELAY_PHRASE_REGEX = Regex("""magpie\s*relay|喜鹊转接""", RegexOption.IGNORE_CASE)
private val LEGACY_LOCAL_URL_REGEX = Regex("""https?://[^\s/]*magpie\.local(?:/[^\s]*)?""", RegexOption.IGNORE_CASE)
private val REPEATED_GATEWAY_REGEX = Regex("""(?:账号)?网关(?:\s*网关)+""")
private val MULTI_WHITESPACE_REGEX = Regex("""\s{2,}""")

internal const val DEFAULT_GATEWAY_DISPLAY_NAME = "账号网关"
internal const val DEFAULT_LOCAL_GATEWAY_URL_LABEL = "本地账号网关"

/**
 * Rewrites persisted or incoming legacy provider names containing "喜鹊" or "Magpie"
 * (including parenthesized variants) into clean gateway terminology while preserving
 * user-customized names that do not carry legacy branding.
 */
internal fun normalizeGatewayDisplayName(
    id: String,
    endpointMode: String,
    rawName: String,
): String {
    val isGateway = id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID ||
        endpointMode == EmbeddedMagpieConnection.GATEWAY_MODE
    val isRelay = endpointMode == EmbeddedMagpieConnection.MODE
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return if (isGateway) DEFAULT_GATEWAY_DISPLAY_NAME else trimmed
    if (!LEGACY_GATEWAY_TOKEN_REGEX.containsMatchIn(trimmed)) return trimmed

    var cleaned = LEGACY_PARENTHESIZED_REGEX.replace(trimmed, "")
    cleaned = LEGACY_GATEWAY_PHRASE_REGEX.replace(cleaned, DEFAULT_GATEWAY_DISPLAY_NAME)
    cleaned = LEGACY_RELAY_PHRASE_REGEX.replace(cleaned, "网关转接")
    cleaned = LEGACY_GATEWAY_TOKEN_REGEX.replace(cleaned, "网关")
    cleaned = REPEATED_GATEWAY_REGEX.replace(cleaned) { match ->
        if (match.value.startsWith("账号")) DEFAULT_GATEWAY_DISPLAY_NAME else "网关"
    }
    cleaned = MULTI_WHITESPACE_REGEX.replace(cleaned, " ")
        .trim()
        .trim('·', '-', '/', ' ')

    if (cleaned.isEmpty()) {
        return when {
            isGateway -> DEFAULT_GATEWAY_DISPLAY_NAME
            isRelay -> "网关转接"
            else -> DEFAULT_GATEWAY_DISPLAY_NAME
        }
    }
    if (isGateway && (cleaned == "网关" || cleaned == "网关转接" || cleaned == "多账号网关" || cleaned == "多账号反代网关")) {
        return DEFAULT_GATEWAY_DISPLAY_NAME
    }
    return cleaned
}

/** Masks internal `magpie.local` loopback URLs so users never see legacy internal hostnames. */
internal fun maskGatewayDisplayUrl(baseUrl: String): String =
    if (baseUrl.contains("magpie.local", ignoreCase = true)) DEFAULT_LOCAL_GATEWAY_URL_LABEL else baseUrl

/** Sanitizes daemon-originated user-facing labels or status/error strings against legacy branding. */
internal fun sanitizeGatewayLabel(raw: String): String {
    if (raw.isBlank()) return raw
    var text = LEGACY_LOCAL_URL_REGEX.replace(raw, DEFAULT_LOCAL_GATEWAY_URL_LABEL)
    if (!LEGACY_GATEWAY_TOKEN_REGEX.containsMatchIn(text)) return text
    text = LEGACY_PARENTHESIZED_REGEX.replace(text, "")
    text = LEGACY_GATEWAY_PHRASE_REGEX.replace(text, DEFAULT_GATEWAY_DISPLAY_NAME)
    text = LEGACY_RELAY_PHRASE_REGEX.replace(text, "网关转接")
    text = LEGACY_GATEWAY_TOKEN_REGEX.replace(text, "网关")
    text = REPEATED_GATEWAY_REGEX.replace(text) { match ->
        if (match.value.startsWith("账号")) DEFAULT_GATEWAY_DISPLAY_NAME else "网关"
    }
    return MULTI_WHITESPACE_REGEX.replace(text, " ").trim()
}
