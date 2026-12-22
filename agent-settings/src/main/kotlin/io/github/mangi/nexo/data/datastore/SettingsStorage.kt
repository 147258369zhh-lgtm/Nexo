package io.github.mangi.nexo.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import io.github.zhh_lgtm.nexo.application.api.AppearanceSettings
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.SubagentSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.WebToolsSettings
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.AutomationModelSettings
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import kotlinx.serialization.json.Json
import io.github.mangi.nexo.data.model.Settings
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal val settingsJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

abstract class SettingsStorage : LinuxSettingsStorage {
    private val appearanceJsonCache = AppearanceJsonCache()
    private val cliFirstKey = booleanPreferencesKey("agent_cli_first_v1")

    suspend fun cliFirstEnabled(): Boolean {
        ensureInitialized()
        return dataStore.data.first()[cliFirstKey] ?: false
    }

    suspend fun setCliFirstEnabled(enabled: Boolean) {
        ensureInitialized()
        dataStore.edit { it[cliFirstKey] = enabled }
    }

    private val SPEECH_SETTINGS = stringPreferencesKey("speech_settings_v1")
    private val SPEECH_SETTINGS_REVISION = longPreferencesKey("speech_settings_revision_v1")
    private val WEB_TOOLS_SETTINGS = stringPreferencesKey("web_tools_settings_v1")
    private val CLOUD_TOOLS_SETTINGS = stringPreferencesKey("cloud_tools_settings_v1")
    private val SUBAGENT_SETTINGS = stringPreferencesKey("subagent_settings_v1")
    private val AGENT_PERMISSION_MODE = stringPreferencesKey("agent_permission_mode_v1")
    private val DELETED_BUILTIN_PROVIDER_IDS = stringSetPreferencesKey("deleted_builtin_provider_ids_v1")
    private val BUILTINS_SEEDED = booleanPreferencesKey("builtins_seeded_v1")
    fun speechSettingsFlow(): Flow<SpeechSettings> {
        ensureInitialized()
        return dataStore.data.map { prefs ->
            prefs[SPEECH_SETTINGS]?.let { settingsJson.decodeFromString<SpeechSettings>(it) }
                ?: SpeechSettings()
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    suspend fun speechSettings() = speechSettingsFlow().first()

    suspend fun speechSettingsWithRevision(): Pair<SpeechSettings, Long> {
        ensureInitialized()
        val prefs = dataStore.data.first()
        return (prefs[SPEECH_SETTINGS]?.let { settingsJson.decodeFromString<SpeechSettings>(it) }
            ?: SpeechSettings()) to (prefs[SPEECH_SETTINGS_REVISION] ?: 0L)
    }

    suspend fun setSpeechSettings(settings: SpeechSettings) {
        writeSpeechSettings(settings, expectedRevision = null)
    }

    suspend fun setSpeechSettingsIfRevision(settings: SpeechSettings, expectedRevision: Long): Boolean =
        writeSpeechSettings(settings, expectedRevision)

    private suspend fun writeSpeechSettings(settings: SpeechSettings, expectedRevision: Long?): Boolean {
        ensureInitialized()
        return dataStore.editAtRevision(SPEECH_SETTINGS_REVISION, expectedRevision) { prefs ->
            prefs[SPEECH_SETTINGS] = settingsJson.encodeToString(settings)
        }
    }

    fun webToolsSettingsFlow(): Flow<WebToolsSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[WEB_TOOLS_SETTINGS]?.let { raw ->
                    runCatching { settingsJson.decodeFromString<WebToolsSettings>(raw) }.getOrNull()
                } ?: WebToolsSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun webToolsSettings(): WebToolsSettings = webToolsSettingsFlow().first()

    suspend fun setWebToolsSettings(settings: WebToolsSettings) {
        ensureInitialized()
        dataStore.edit { it[WEB_TOOLS_SETTINGS] = settingsJson.encodeToString(settings) }
    }

    fun cloudToolsSettingsFlow(): Flow<CloudToolsSettings> {
        ensureInitialized()
        return dataStore.data.catch { cause ->
            if (cause is IOException) emit(emptyPreferences()) else throw cause
        }.map { prefs ->
            prefs[CLOUD_TOOLS_SETTINGS]?.let { settingsJson.decodeFromString<CloudToolsSettings>(it) }
                ?: CloudToolsSettings()
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    suspend fun cloudToolsSettings(): CloudToolsSettings = cloudToolsSettingsFlow().first()

    suspend fun setCloudToolsSettings(settings: CloudToolsSettings) {
        ensureInitialized()
        dataStore.edit { it[CLOUD_TOOLS_SETTINGS] = settingsJson.encodeToString(settings) }
    }

    suspend fun updateCloudToolsSettings(transform: (CloudToolsSettings) -> CloudToolsSettings) {
        ensureInitialized()
        dataStore.edit { values ->
            val current = values[CLOUD_TOOLS_SETTINGS]?.let { settingsJson.decodeFromString<CloudToolsSettings>(it) }
                ?: CloudToolsSettings()
            values[CLOUD_TOOLS_SETTINGS] = settingsJson.encodeToString(transform(current))
        }
    }

    fun subagentSettingsFlow(): Flow<SubagentSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[SUBAGENT_SETTINGS]?.let { raw ->
                    runCatching { settingsJson.decodeFromString<SubagentSettings>(raw) }.getOrNull()
                } ?: SubagentSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun subagentSettings(): SubagentSettings = subagentSettingsFlow().first()

    suspend fun setSubagentSettings(settings: SubagentSettings) {
        ensureInitialized()
        dataStore.edit { it[SUBAGENT_SETTINGS] = settingsJson.encodeToString(settings) }
    }

    fun modelFallbackSettingsFlow(): Flow<ModelFallbackSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs ->
                prefs[MODEL_FALLBACK_SETTINGS]?.let { raw ->
                    try {
                        settingsJson.decodeFromString<ModelFallbackSettings>(raw).normalized()
                    } catch (_: kotlinx.serialization.SerializationException) {
                        ModelFallbackSettings()
                    }
                } ?: ModelFallbackSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun modelFallbackSettings(): ModelFallbackSettings = modelFallbackSettingsFlow().first()

    suspend fun setModelFallbackSettings(settings: ModelFallbackSettings) {
        ensureInitialized()
        dataStore.edit { it[MODEL_FALLBACK_SETTINGS] = settingsJson.encodeToString(settings.normalized()) }
    }

    fun modelCandidateSettingsFlow(): Flow<ModelCandidateSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { it.globalModelOrder() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun modelCandidateSettings(): ModelCandidateSettings = modelCandidateSettingsFlow().first()

    /** Freeze inherited order after provider selection is repaired, without racing a settings edit. */
    suspend fun persistInheritedModelOrder(primary: ModelCandidateBinding) {
        ensureInitialized()
        dataStore.edit { prefs -> prefs.freezeInheritedOrder(primary) }
    }

    suspend fun setModelCandidateSettings(settings: ModelCandidateSettings) {
        ensureInitialized()
        dataStore.edit { prefs ->
            prefs[MODEL_CANDIDATE_SETTINGS] = settingsJson.encodeToString(settings.normalized())
            prefs[MODEL_SELECTION_REVISION] = (prefs[MODEL_SELECTION_REVISION] ?: 0L) + 1L
        }
    }

    suspend fun modelOrderSnapshot(
        providers: Set<String> = emptySet(),
        includePrevious: Boolean = false,
    ): ModelOrderSnapshot {
        ensureInitialized()
        val prefs = dataStore.data.first()
        val ids = if (includePrevious) providers + listOfNotNull(prefs[SELECTED_PROVIDER_ID]) else providers
        return prefs.modelOrderSnapshot(ids)
    }

    private fun Preferences.modelOrderSnapshot(providers: Set<String>) = ModelOrderSnapshot(
        globalModelOrder(), this[SELECTED_PROVIDER_ID], this[SELECTED_MODEL_ID],
        this[MODEL_SELECTION_REVISION] ?: 0L,
        providers.associateWith { this[selectedModelByProviderKey(it)] },
    )

    /** Return the state produced by this edit, even if another process-local writer commits immediately after it. */
    suspend fun commitModelOrder(
        expected: ModelOrderSnapshot,
        order: ModelCandidateSettings,
        providerId: String?,
        modelId: String?,
        restoreMemory: Map<String, String?>? = null,
    ): ModelOrderSnapshot? {
        ensureInitialized()
        var applied = false
        val committed = dataStore.edit { prefs ->
            if (prefs.modelOrderSnapshot(expected.remembered.keys) != expected) return@edit
            prefs[MODEL_CANDIDATE_SETTINGS] = settingsJson.encodeToString(order.normalized())
            if (restoreMemory == null) {
                updateSelection(prefs, providerId, modelId)
            } else {
                require(restoreMemory.keys == expected.remembered.keys)
                prefs.putOrRemove(SELECTED_PROVIDER_ID, providerId)
                prefs.putOrRemove(SELECTED_MODEL_ID, modelId)
                restoreMemory.forEach { (id, value) -> prefs.putOrRemove(selectedModelByProviderKey(id), value) }
            }
            prefs[MODEL_SELECTION_REVISION] = expected.revision + 1L
            applied = true
        }
        return if (applied) committed.modelOrderSnapshot(expected.remembered.keys) else null
    }

    fun automationModelSettingsFlow(): Flow<AutomationModelSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs ->
                prefs[AUTOMATION_MODEL_SETTINGS]?.let { raw ->
                    runCatching { settingsJson.decodeFromString<AutomationModelSettings>(raw) }.getOrNull()
                } ?: AutomationModelSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun automationModelSettings(): AutomationModelSettings = automationModelSettingsFlow().first()

    suspend fun setAutomationModelSettings(settings: AutomationModelSettings) {
        ensureInitialized()
        dataStore.edit { it[AUTOMATION_MODEL_SETTINGS] = settingsJson.encodeToString(settings) }
    }

    fun modelRoleSettingsFlow(): Flow<ModelRoleSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs ->
                prefs[MODEL_ROLE_SETTINGS]?.let { raw ->
                    runCatching {
                        settingsJson.decodeFromString<ModelRoleSettings>(raw).normalized()
                    }.getOrNull()
                } ?: ModelRoleSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun modelRoleSettings(): ModelRoleSettings = modelRoleSettingsFlow().first()

    suspend fun setModelRoleSettings(settings: ModelRoleSettings) {
        ensureInitialized()
        dataStore.edit { it[MODEL_ROLE_SETTINGS] = settingsJson.encodeToString(settings.normalized()) }
    }

    internal suspend fun pruneRemovedModelBindings(providerId: String, removed: Set<String>) {
        ensureInitialized()
        dataStore.edit { prefs -> prefs.pruneRemovedModelBindings(providerId, removed) }
    }

    fun agentPermissionModeFlow(): Flow<AgentPermissionMode> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs -> AgentPermissionMode.fromWireValue(prefs[AGENT_PERMISSION_MODE]) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun agentPermissionMode(): AgentPermissionMode = agentPermissionModeFlow().first()

    suspend fun setAgentPermissionMode(mode: AgentPermissionMode) {
        ensureInitialized()
        dataStore.edit {
            val revision = (it[AGENT_PERMISSION_REVISION] ?: 0L) + 1L
            it[AGENT_PERMISSION_MODE] = mode.wireValue
            it[AGENT_PERMISSION_REVISION] = revision
            if (mode == AgentPermissionMode.SMART_APPROVAL) it[AGENT_PERMISSION_SMART_RESTRICTION] = revision
            if (mode == AgentPermissionMode.MANUAL_APPROVAL) it[AGENT_PERMISSION_MANUAL_RESTRICTION] = revision
        }
    }

    suspend fun agentPermissionState(): io.github.zhh_lgtm.nexo.approval.AgentPermissionState {
        ensureInitialized()
        val prefs = dataStore.data.first()
        return io.github.zhh_lgtm.nexo.approval.AgentPermissionState(
            AgentPermissionMode.fromWireValue(prefs[AGENT_PERMISSION_MODE]), prefs[AGENT_PERMISSION_REVISION] ?: 0L,
            prefs[AGENT_PERMISSION_SMART_RESTRICTION] ?: 0L, prefs[AGENT_PERMISSION_MANUAL_RESTRICTION] ?: 0L,
        )
    }

    fun agentProtectedPackagesFlow(): Flow<Set<String>> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs -> prefs.protectedPackages() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    /** Authorization must not substitute the UI's empty fallback when the file is unreadable. */
    suspend fun agentProtectedPackages(): Set<String> {
        ensureInitialized()
        return dataStore.data.readProtectedPackages()
    }

    suspend fun setAgentProtectedPackages(packages: Set<String>) {
        ensureInitialized()
        val normalized = packages.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()
        dataStore.edit { it[AGENT_PROTECTED_PACKAGES] = normalized }
    }

    private val AGENT_PERMISSION_REVISION = androidx.datastore.preferences.core.longPreferencesKey("agent_permission_revision_v1")
    private val AGENT_PERMISSION_SMART_RESTRICTION = androidx.datastore.preferences.core.longPreferencesKey("agent_permission_smart_restriction_v1")
    private val AGENT_PERMISSION_MANUAL_RESTRICTION = androidx.datastore.preferences.core.longPreferencesKey("agent_permission_manual_restriction_v1")

    private val STORE_NAME = "nexo_settings"

    private val OFFICIAL_MODEL_CATALOG_REVISION = intPreferencesKey("official_model_catalog_revision")
    private val MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")
    private val LINUX_DISTRIBUTION = stringPreferencesKey("linux_distribution")
    private val SELECTED_MODEL_BY_PROVIDER_PREFIX = "selected_model_id_by_provider."

    @Volatile
    private lateinit var dataStore: DataStore<Preferences>
    @Volatile private lateinit var appContext: Context
    private var storePath: String? = null
    private var storeScope: CoroutineScope? = null

    fun applicationContextOrNull(): Context? = if (::appContext.isInitialized) appContext else null

    fun applicationContext(): Context {
        ensureInitialized()
        return appContext
    }

    /** Called only by the main-process host, which also owns the relay and startup snapshot. */
    @Synchronized
    protected fun initializeStorage(application: Context): Boolean {
        val file = application.preferencesDataStoreFile(STORE_NAME)
        val path = file.absolutePath
        if (storePath == path && ::dataStore.isInitialized) {
            appContext = application
            return false
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val replacement = try {
            PreferenceDataStoreFactory.create(scope = scope) { file }
        } catch (failure: Throwable) {
            scope.cancel()
            throw failure
        }
        val previous = storeScope
        appContext = application
        storeScope = scope
        storePath = path
        dataStore = replacement
        LinuxSettingsStorage.bind(this)
        previous?.cancel()
        return true
    }

    fun settingsFlow(): Flow<Settings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .map { preferences -> preferences.toSettings() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun settings(): Settings = settingsFlow().first()

    suspend fun settingsWithModelSelectionRevision(): Pair<Settings, Long> {
        ensureInitialized()
        val prefs = dataStore.data.first()
        return prefs.toSettings() to (prefs[MODEL_SELECTION_REVISION] ?: 0L)
    }

    suspend fun officialModelCatalogRevision(): Int {
        ensureInitialized()
        return dataStore.data.first()[OFFICIAL_MODEL_CATALOG_REVISION] ?: 0
    }

    suspend fun setOfficialModelCatalogRevision(revision: Int) {
        ensureInitialized()
        dataStore.edit { preferences ->
            preferences[OFFICIAL_MODEL_CATALOG_REVISION] = revision
        }
    }

    suspend fun updateSettings(transform: (Settings) -> Settings) {
        ensureInitialized()
        dataStore.edit { prefs ->
            val current = prefs.toSettings()
            val updated = transform(current)
            if (current.selectedProviderId != updated.selectedProviderId || current.selectedModelId != updated.selectedModelId) {
                prefs[MODEL_SELECTION_REVISION] = (prefs[MODEL_SELECTION_REVISION] ?: 0L) + 1
            }
            prefs.putOrRemove(SELECTED_PROVIDER_ID, updated.selectedProviderId)
            prefs.putOrRemove(SELECTED_MODEL_ID, updated.selectedModelId)
            prefs[MEMORY_ENABLED] = updated.memoryEnabled
            prefs.putAppearance(updated.appearance.normalized())
        }
    }

    fun selectedProviderIdFlow(): Flow<String?> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { preferences -> preferences[SELECTED_PROVIDER_ID] }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    fun selectedModelIdFlow(): Flow<String?> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { preferences -> preferences[SELECTED_MODEL_ID] }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun selectedModelIdForProvider(providerId: String): String? {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .map { prefs -> prefs[selectedModelByProviderKey(providerId)] }
            .first()
    }

    fun memoryEnabledFlow(): Flow<Boolean> =
        settingsFlow().map { it.memoryEnabled }

    override fun linuxDistributionFlow(): Flow<String?> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { preferences -> preferences[LINUX_DISTRIBUTION] }
    }

    override fun linuxBackendFlow(distribution: String): Flow<String?> {
        ensureInitialized()
        return dataStore.data.catch { cause ->
            if (cause is IOException) emit(emptyPreferences()) else throw cause
        }.map { it[stringPreferencesKey("linux_backend.$distribution")] }
    }

    override suspend fun setLinuxBackend(distribution: String, backend: String?) {
        ensureInitialized()
        dataStore.edit { preferences ->
            val key = stringPreferencesKey("linux_backend.$distribution")
            if (backend == null) preferences.remove(key) else preferences[key] = backend
        }
    }

    fun deletedBuiltInProviderIdsFlow(): Flow<Set<String>> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs -> prefs[DELETED_BUILTIN_PROVIDER_IDS].orEmpty() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun deletedBuiltInProviderIds(): Set<String> = deletedBuiltInProviderIdsFlow().first()

    suspend fun markBuiltInProviderDeleted(id: String) {
        if (id.isBlank()) return
        ensureInitialized()
        dataStore.edit { prefs ->
            prefs[DELETED_BUILTIN_PROVIDER_IDS] = prefs[DELETED_BUILTIN_PROVIDER_IDS].orEmpty() + id
            prefs[BUILTINS_SEEDED] = true
        }
    }

    suspend fun clearDeletedBuiltInProvider(id: String) {
        if (id.isBlank()) return
        ensureInitialized()
        dataStore.edit { prefs ->
            val next = prefs[DELETED_BUILTIN_PROVIDER_IDS].orEmpty() - id
            if (next.isEmpty()) prefs.remove(DELETED_BUILTIN_PROVIDER_IDS) else prefs[DELETED_BUILTIN_PROVIDER_IDS] = next
        }
    }

    suspend fun clearAllDeletedBuiltInProviders() {
        ensureInitialized()
        dataStore.edit { prefs -> prefs.remove(DELETED_BUILTIN_PROVIDER_IDS) }
    }

    suspend fun isBuiltInsSeeded(): Boolean {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs -> prefs[BUILTINS_SEEDED] == true || prefs[DELETED_BUILTIN_PROVIDER_IDS]?.isNotEmpty() == true }
            .first()
    }

    suspend fun markBuiltInsSeeded() {
        ensureInitialized()
        dataStore.edit { prefs -> prefs[BUILTINS_SEEDED] = true }
    }

    fun appearanceSettingsFlow(): Flow<AppearanceSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { it.toAppearanceSettings(appearanceJsonCache) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun setSelectedProviderId(id: String?) {
        updateSettings { it.copy(selectedProviderId = id) }
    }

    suspend fun setSelectedModelId(id: String?) {
        updateSettings { it.copy(selectedModelId = id) }
    }

    suspend fun setSelection(providerId: String?, modelId: String?) {
        writeSelection(providerId, modelId, expectedRevision = null)
    }

    suspend fun setSelectionIfRevision(providerId: String?, modelId: String?, expectedRevision: Long): Boolean =
        writeSelection(providerId, modelId, expectedRevision)

    private suspend fun writeSelection(providerId: String?, modelId: String?, expectedRevision: Long?): Boolean {
        ensureInitialized()
        return dataStore.editAtRevision(MODEL_SELECTION_REVISION, expectedRevision) { prefs ->
            updateSelection(prefs, providerId, modelId)
        }
    }

    private fun updateSelection(prefs: MutablePreferences, providerId: String?, modelId: String?) {
        val previousProviderId = prefs[SELECTED_PROVIDER_ID]
        val previousModelId = prefs[SELECTED_MODEL_ID]
        val currentMemory = providerId?.let { prefs[selectedModelByProviderKey(it)] }
        if (previousProviderId == providerId && previousModelId == modelId &&
            (providerId == null || modelId == null || currentMemory == modelId)
        ) {
            return
        }
        if (previousProviderId != null && previousModelId != null) {
            prefs[selectedModelByProviderKey(previousProviderId)] = previousModelId
        }

        prefs.putOrRemove(SELECTED_PROVIDER_ID, providerId)
        prefs.putOrRemove(SELECTED_MODEL_ID, modelId)
        if (providerId != null && modelId != null) {
            prefs[selectedModelByProviderKey(providerId)] = modelId
        }
    }

    suspend fun clearSelectedModelIdForProvider(providerId: String) {
        ensureInitialized()
        dataStore.edit { prefs ->
            if (prefs.remove(selectedModelByProviderKey(providerId)) != null) {
                prefs[MODEL_SELECTION_REVISION] = (prefs[MODEL_SELECTION_REVISION] ?: 0L) + 1L
            }
        }
    }

    suspend fun setMemoryEnabled(enabled: Boolean) {
        updateSettings { it.copy(memoryEnabled = enabled) }
    }

    override suspend fun setLinuxDistribution(value: String?) {
        ensureInitialized()
        dataStore.edit { preferences -> preferences.putOrRemove(LINUX_DISTRIBUTION, value) }
    }

    suspend fun setAppearanceSettings(settings: AppearanceSettings) {
        updateSettings { it.copy(appearance = settings.normalized()) }
    }

    suspend fun updateAppearanceSettings(transform: (AppearanceSettings) -> AppearanceSettings) {
        updateSettings { settings ->
            settings.copy(appearance = transform(settings.appearance).normalized())
        }
    }

    private fun ensureInitialized() {
        check(::dataStore.isInitialized) {
            "SettingsDataStore.init(context) must be called in Application.onCreate()"
        }
    }

    private fun selectedModelByProviderKey(providerId: String): Preferences.Key<String> =
        stringPreferencesKey("$SELECTED_MODEL_BY_PROVIDER_PREFIX$providerId")

    private fun MutablePreferences.putOrRemove(key: Preferences.Key<String>, value: String?) {
        if (value.isNullOrBlank()) {
            remove(key)
        } else {
            this[key] = value
        }
    }

    private fun Preferences.toSettings(): Settings = Settings(
        selectedProviderId = this[SELECTED_PROVIDER_ID],
        selectedModelId = this[SELECTED_MODEL_ID],
        memoryEnabled = this[MEMORY_ENABLED] ?: true,
        appearance = toAppearanceSettings(appearanceJsonCache),
    )
}

private val AGENT_PROTECTED_PACKAGES = stringSetPreferencesKey("agent_protected_packages_v1")

private fun Preferences.protectedPackages(): Set<String> =
    this[AGENT_PROTECTED_PACKAGES].orEmpty().mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()

internal suspend fun Flow<Preferences>.readProtectedPackages(): Set<String> = first().protectedPackages()
