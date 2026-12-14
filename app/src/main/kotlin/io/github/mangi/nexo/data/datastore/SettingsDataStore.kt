package io.github.mangi.nexo.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import io.github.mangi.nexo.data.model.AppearanceAccentColor
import io.github.mangi.nexo.data.model.AppearanceFontFamily
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceIconStyle
import io.github.mangi.nexo.data.model.AppearancePaletteStyle
import io.github.mangi.nexo.data.model.AppearancePerformanceMode
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.MessageTypographySettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.model.AppearanceTopBarBlurStyle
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
import io.github.mangi.nexo.data.model.migrateGlobalModelOrder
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

internal object SettingsDataStore {
    private val SPEECH_SETTINGS = stringPreferencesKey("speech_settings_v1")
    private val SPEECH_SETTINGS_REVISION = longPreferencesKey("speech_settings_revision_v1")
    private val MODEL_SELECTION_REVISION = longPreferencesKey("model_selection_revision_v1")
    private val WEB_TOOLS_SETTINGS = stringPreferencesKey("web_tools_settings_v1")
    private val CLOUD_TOOLS_SETTINGS = stringPreferencesKey("cloud_tools_settings_v1")
    private val SUBAGENT_SETTINGS = stringPreferencesKey("subagent_settings_v1")
    private val MODEL_FALLBACK_SETTINGS = stringPreferencesKey("model_fallback_settings_v1")
    private val MODEL_CANDIDATE_SETTINGS = stringPreferencesKey("model_candidate_settings_v1")
    private val AUTOMATION_MODEL_SETTINGS = stringPreferencesKey("automation_model_settings_v1")
    private val MODEL_ROLE_SETTINGS = stringPreferencesKey("model_role_settings_v1")
    private val AGENT_PERMISSION_MODE = stringPreferencesKey("agent_permission_mode_v1")
    private val DELETED_BUILTIN_PROVIDER_IDS = stringSetPreferencesKey("deleted_builtin_provider_ids_v1")
    private val BUILTINS_SEEDED = booleanPreferencesKey("builtins_seeded_v1")
    private val speechJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    fun speechSettingsFlow(): Flow<SpeechSettings> {
        ensureInitialized()
        return dataStore.data.map { prefs ->
            prefs[SPEECH_SETTINGS]?.let { speechJson.decodeFromString<SpeechSettings>(it) }
                ?: SpeechSettings()
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    suspend fun speechSettings() = speechSettingsFlow().first()

    suspend fun speechSettingsWithRevision(): Pair<SpeechSettings, Long> {
        ensureInitialized()
        val prefs = dataStore.data.first()
        return (prefs[SPEECH_SETTINGS]?.let { speechJson.decodeFromString<SpeechSettings>(it) }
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
            prefs[SPEECH_SETTINGS] = speechJson.encodeToString(settings)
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
                    runCatching { speechJson.decodeFromString<WebToolsSettings>(raw) }.getOrNull()
                } ?: WebToolsSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun webToolsSettings(): WebToolsSettings = webToolsSettingsFlow().first()

    suspend fun setWebToolsSettings(settings: WebToolsSettings) {
        ensureInitialized()
        dataStore.edit { it[WEB_TOOLS_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun cloudToolsSettingsFlow(): Flow<CloudToolsSettings> {
        ensureInitialized()
        return dataStore.data.catch { cause ->
            if (cause is IOException) emit(emptyPreferences()) else throw cause
        }.map { prefs ->
            prefs[CLOUD_TOOLS_SETTINGS]?.let { speechJson.decodeFromString<CloudToolsSettings>(it) }
                ?: CloudToolsSettings()
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    suspend fun cloudToolsSettings(): CloudToolsSettings = cloudToolsSettingsFlow().first()

    suspend fun setCloudToolsSettings(settings: CloudToolsSettings) {
        ensureInitialized()
        dataStore.edit { it[CLOUD_TOOLS_SETTINGS] = speechJson.encodeToString(settings) }
    }

    suspend fun updateCloudToolsSettings(transform: (CloudToolsSettings) -> CloudToolsSettings) {
        ensureInitialized()
        dataStore.edit { values ->
            val current = values[CLOUD_TOOLS_SETTINGS]?.let { speechJson.decodeFromString<CloudToolsSettings>(it) }
                ?: CloudToolsSettings()
            values[CLOUD_TOOLS_SETTINGS] = speechJson.encodeToString(transform(current))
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
                    runCatching { speechJson.decodeFromString<SubagentSettings>(raw) }.getOrNull()
                } ?: SubagentSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun subagentSettings(): SubagentSettings = subagentSettingsFlow().first()

    suspend fun setSubagentSettings(settings: SubagentSettings) {
        ensureInitialized()
        dataStore.edit { it[SUBAGENT_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun modelFallbackSettingsFlow(): Flow<ModelFallbackSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs ->
                prefs[MODEL_FALLBACK_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<ModelFallbackSettings>(raw).normalized() }.getOrNull()
                } ?: ModelFallbackSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun modelFallbackSettings(): ModelFallbackSettings = modelFallbackSettingsFlow().first()

    suspend fun setModelFallbackSettings(settings: ModelFallbackSettings) {
        ensureInitialized()
        dataStore.edit { it[MODEL_FALLBACK_SETTINGS] = speechJson.encodeToString(settings.normalized()) }
    }

    fun modelCandidateSettingsFlow(): Flow<ModelCandidateSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { it.globalModelOrder() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    private fun Preferences.globalModelOrder(primaryOverride: ModelCandidateBinding? = null): ModelCandidateSettings {
        val stored = this[MODEL_CANDIDATE_SETTINGS]?.let { raw ->
            runCatching { speechJson.decodeFromString<ModelCandidateSettings>(raw) }.getOrNull()
        } ?: ModelCandidateSettings()
        if (stored.globalOrder) return stored.normalized()
        val backup = this[MODEL_FALLBACK_SETTINGS]?.let { raw ->
            runCatching { speechJson.decodeFromString<ModelFallbackSettings>(raw).normalized() }.getOrNull()
        }
        val automationEnabled = this[AUTOMATION_MODEL_SETTINGS]?.let { raw ->
            runCatching { speechJson.decodeFromString<AutomationModelSettings>(raw).candidateRoutingEnabled }.getOrNull()
        } == true
        return migrateGlobalModelOrder(
            legacy = stored,
            primary = primaryOverride ?: ModelCandidateBinding(this[SELECTED_PROVIDER_ID].orEmpty(), this[SELECTED_MODEL_ID].orEmpty()).normalized(),
            backup = backup?.takeIf { it.enabled }?.let {
                ModelCandidateBinding(it.providerId.orEmpty(), it.modelId.orEmpty()).normalized()
            },
            automationEnabled = automationEnabled,
        )
    }

    suspend fun modelCandidateSettings(): ModelCandidateSettings = modelCandidateSettingsFlow().first()

    /** Freeze inherited order after provider selection is repaired, without racing a settings edit. */
    suspend fun persistInheritedModelOrder(primary: ModelCandidateBinding) {
        ensureInitialized()
        val snapshot = dataStore.data.first()
        val stored = snapshot[MODEL_CANDIDATE_SETTINGS]
        if (stored?.let { raw ->
                runCatching { speechJson.decodeFromString<ModelCandidateSettings>(raw).globalOrder }.getOrNull()
            } == true) return
        dataStore.edit { prefs ->
            if (prefs[MODEL_CANDIDATE_SETTINGS] == stored) {
                prefs[MODEL_CANDIDATE_SETTINGS] = speechJson.encodeToString(prefs.globalModelOrder(primary))
            }
        }
    }

    suspend fun setModelCandidateSettings(settings: ModelCandidateSettings) {
        ensureInitialized()
        dataStore.edit { prefs ->
            prefs[MODEL_CANDIDATE_SETTINGS] = speechJson.encodeToString(settings.normalized())
            prefs[MODEL_SELECTION_REVISION] = (prefs[MODEL_SELECTION_REVISION] ?: 0L) + 1L
        }
    }

    suspend fun promoteGlobalModel(providerId: String, modelId: String, expectedRevision: Long?): Boolean {
        ensureInitialized()
        val binding = requireNotNull(ModelCandidateBinding(providerId, modelId).normalized())
        return dataStore.editAtRevision(MODEL_SELECTION_REVISION, expectedRevision) { prefs ->
            val order = prefs.globalModelOrder()
            val existing = order.candidates.firstOrNull { it.providerId == providerId && it.modelId == modelId }
            val promoted = listOf(existing?.copy(enabled = true) ?: binding) +
                order.candidates.filterNot { it.providerId == providerId && it.modelId == modelId }
            require(promoted.size <= ModelCandidateSettings.MAX_CANDIDATES) { "请先从全局顺序移除一个模型" }
            prefs[MODEL_CANDIDATE_SETTINGS] = speechJson.encodeToString(order.copy(candidates = promoted).normalized())
            prefs[SELECTED_PROVIDER_ID] = providerId
            prefs[SELECTED_MODEL_ID] = modelId
            prefs[selectedModelByProviderKey(providerId)] = modelId
        }
    }

    fun automationModelSettingsFlow(): Flow<AutomationModelSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs ->
                prefs[AUTOMATION_MODEL_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<AutomationModelSettings>(raw) }.getOrNull()
                } ?: AutomationModelSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun automationModelSettings(): AutomationModelSettings = automationModelSettingsFlow().first()

    suspend fun setAutomationModelSettings(settings: AutomationModelSettings) {
        ensureInitialized()
        dataStore.edit { it[AUTOMATION_MODEL_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun modelRoleSettingsFlow(): Flow<ModelRoleSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
            .map { prefs ->
                prefs[MODEL_ROLE_SETTINGS]?.let { raw ->
                    runCatching {
                        speechJson.decodeFromString<ModelRoleSettings>(raw).normalized()
                    }.getOrNull()
                } ?: ModelRoleSettings()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun modelRoleSettings(): ModelRoleSettings = modelRoleSettingsFlow().first()

    suspend fun setModelRoleSettings(settings: ModelRoleSettings) {
        ensureInitialized()
        dataStore.edit { it[MODEL_ROLE_SETTINGS] = speechJson.encodeToString(settings.normalized()) }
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
            .map { prefs ->
                prefs[AGENT_PROTECTED_PACKAGES].orEmpty()
                    .mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }
                    .toSet()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
    }

    suspend fun agentProtectedPackages(): Set<String> = agentProtectedPackagesFlow().first()

    suspend fun setAgentProtectedPackages(packages: Set<String>) {
        ensureInitialized()
        val normalized = packages.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()
        dataStore.edit { it[AGENT_PROTECTED_PACKAGES] = normalized }
    }

    private val AGENT_PERMISSION_REVISION = androidx.datastore.preferences.core.longPreferencesKey("agent_permission_revision_v1")
    private val AGENT_PERMISSION_SMART_RESTRICTION = androidx.datastore.preferences.core.longPreferencesKey("agent_permission_smart_restriction_v1")
    private val AGENT_PERMISSION_MANUAL_RESTRICTION = androidx.datastore.preferences.core.longPreferencesKey("agent_permission_manual_restriction_v1")
    private val AGENT_PROTECTED_PACKAGES = androidx.datastore.preferences.core.stringSetPreferencesKey("agent_protected_packages_v1")

    private const val STORE_NAME = "nexo_settings"

    private val SELECTED_PROVIDER_ID = stringPreferencesKey("selected_provider_id")
    private val SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")
    private val OFFICIAL_MODEL_CATALOG_REVISION = intPreferencesKey("official_model_catalog_revision")
    private val MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")
    private val LINUX_DISTRIBUTION = stringPreferencesKey("linux_distribution")
    private val APPEARANCE_THEME_MODE = stringPreferencesKey("appearance_theme_mode")
    private val APPEARANCE_SKIN = stringPreferencesKey("appearance_skin")
    private val APPEARANCE_MONET_ENABLED = booleanPreferencesKey("appearance_monet_enabled")
    private val APPEARANCE_PALETTE_STYLE = stringPreferencesKey("appearance_palette_style")
    private val APPEARANCE_ACCENT_COLOR = stringPreferencesKey("appearance_accent_color")
    private val APPEARANCE_PURE_BLACK_ENABLED = booleanPreferencesKey("appearance_pure_black_enabled")
    private val APPEARANCE_BLUR_ENABLED = booleanPreferencesKey("appearance_blur_enabled")
    private val APPEARANCE_TOP_BAR_BLUR_STYLE = stringPreferencesKey("appearance_top_bar_blur_style")
    private val APPEARANCE_SWIPE_DISMISS_ENABLED =
        booleanPreferencesKey("appearance_swipe_dismiss_enabled")
    private val APPEARANCE_PREDICTIVE_BACK_ENABLED =
        booleanPreferencesKey("appearance_predictive_back_enabled")
    private val APPEARANCE_INTERFACE_SCALE = floatPreferencesKey("appearance_interface_scale")
    private val APPEARANCE_FONT_FAMILY = stringPreferencesKey("appearance_font_family")
    private val APPEARANCE_GLASS_STYLE = stringPreferencesKey("appearance_glass_style")
    private val APPEARANCE_GLASS_OPACITY_MULTIPLIER = floatPreferencesKey("appearance_glass_opacity_multiplier")
    private val APPEARANCE_GLASS_BLUR_MULTIPLIER = floatPreferencesKey("appearance_glass_blur_multiplier")
    private val APPEARANCE_GLASS_REFRACTION_ENABLED = booleanPreferencesKey("appearance_glass_refraction_enabled")
    private val APPEARANCE_GLASS_BORDER_INTENSITY = floatPreferencesKey("appearance_glass_border_intensity")
    private val APPEARANCE_ATMOSPHERE_INTENSITY = floatPreferencesKey("appearance_atmosphere_intensity")
    private val APPEARANCE_CORNER_RADIUS_SCALE = floatPreferencesKey("appearance_corner_radius_scale")
    private val APPEARANCE_SURFACE_SHADOW_ENABLED = booleanPreferencesKey("appearance_surface_shadow_enabled")
    private val APPEARANCE_PERFORMANCE_MODE = stringPreferencesKey("appearance_performance_mode")
    private val APPEARANCE_PRESS_FEEDBACK_ENABLED = booleanPreferencesKey("appearance_press_feedback_enabled")
    private val APPEARANCE_HOME_MODE_SWIPE_ENABLED = booleanPreferencesKey("appearance_home_mode_swipe_enabled")
    private val APPEARANCE_HOME_MODE_SWIPE_THRESHOLD_DP = floatPreferencesKey("appearance_home_mode_swipe_threshold_dp")
    private val APPEARANCE_CUSTOM_ACCENT_ENABLED = booleanPreferencesKey("appearance_custom_accent_enabled")
    private val APPEARANCE_CUSTOM_ACCENT_HUE = floatPreferencesKey("appearance_custom_accent_hue")
    private val APPEARANCE_CUSTOM_ACCENT_SATURATION = floatPreferencesKey("appearance_custom_accent_saturation")
    private val APPEARANCE_CUSTOM_ACCENT_LIGHTNESS = floatPreferencesKey("appearance_custom_accent_lightness")
    private val APPEARANCE_ICON_STYLE = stringPreferencesKey("appearance_icon_style")
    private val APPEARANCE_ICON_VIBRANCY = floatPreferencesKey("appearance_icon_vibrancy")
    private val APPEARANCE_CARD_SPACING_SCALE = floatPreferencesKey("appearance_card_spacing_scale")
    private val APPEARANCE_DIVIDER_ALPHA_SCALE = floatPreferencesKey("appearance_divider_alpha_scale")
    private val APPEARANCE_FONT_WEIGHT_OFFSET = intPreferencesKey("appearance_font_weight_offset")
    private val APPEARANCE_BOUNCE_INTENSITY = floatPreferencesKey("appearance_bounce_intensity")
    private val APPEARANCE_DIY_SNAPSHOT_JSON = stringPreferencesKey("appearance_diy_snapshot_v2")
    private val MESSAGE_TYPOGRAPHY = stringPreferencesKey("message_typography_v1")
    private val APPEARANCE_DEFAULT_SKIN_VERSION = intPreferencesKey("appearance_default_skin_version")
    private const val SELECTED_MODEL_BY_PROVIDER_PREFIX = "selected_model_id_by_provider."

    @Volatile
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var appContext: Context
    private var storePath: String? = null
    private var storeScope: CoroutineScope? = null

    internal fun applicationContext(): Context {
        ensureInitialized()
        return appContext
    }

    @Synchronized
    fun init(context: Context) {
        val processName = runCatching { android.app.Application.getProcessName() }.getOrNull()
        check(!io.github.mangi.nexo.AppProcessPolicy.isSecondaryProcess(processName)) {
            "SettingsDataStore.init(context) must only be called in the main process (process=$processName)"
        }
        val application = context.applicationContext
        val file = application.preferencesDataStoreFile(STORE_NAME)
        val path = file.absolutePath
        if (storePath == path && ::dataStore.isInitialized) {
            appContext = application
            return
        }
        storeScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        storeScope = scope
        storePath = path
        appContext = application
        io.github.mangi.nexo.data.repository.AppearanceSettingsRepository.invalidateStartupSnapshot()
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

    fun linuxDistributionFlow(): Flow<String?> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { preferences -> preferences[LINUX_DISTRIBUTION] }
    }

    fun linuxBackendFlow(distribution: String): Flow<String?> {
        ensureInitialized()
        return dataStore.data.catch { cause ->
            if (cause is IOException) emit(emptyPreferences()) else throw cause
        }.map { it[stringPreferencesKey("linux_backend.$distribution")] }
    }

    suspend fun setLinuxBackend(distribution: String, backend: String?) {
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
            .map { it.toAppearanceSettings() }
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
            val previousProviderId = prefs[SELECTED_PROVIDER_ID]
            val previousModelId = prefs[SELECTED_MODEL_ID]
            val currentMemory = providerId?.let { prefs[selectedModelByProviderKey(it)] }
            if (previousProviderId == providerId && previousModelId == modelId &&
                (providerId == null || modelId == null || currentMemory == modelId)
            ) {
                return@editAtRevision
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
    }

    suspend fun clearSelectedModelIdForProvider(providerId: String) {
        ensureInitialized()
        dataStore.edit { prefs ->
            prefs.remove(selectedModelByProviderKey(providerId))
        }
    }

    suspend fun setMemoryEnabled(enabled: Boolean) {
        updateSettings { it.copy(memoryEnabled = enabled) }
    }

    suspend fun setLinuxDistribution(value: String?) {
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
        appearance = toAppearanceSettings(),
    )

    private fun Preferences.toAppearanceSettings(): AppearanceSettings {
        val base = this[APPEARANCE_DIY_SNAPSHOT_JSON]?.let { raw ->
            val migratedRaw = raw
                .replace("\"iconStyle\":\"GLASS_BADGE\"", "\"iconStyle\":\"DUOTONE\"")
                .replace("\"iconStyle\":\"SOLID_BADGE\"", "\"iconStyle\":\"DUOTONE\"")
                .replace("\"iconStyle\":\"MINIMAL\"", "\"iconStyle\":\"DUOTONE\"")
                .replace("\"iconStyle\":\"DOPAMINE_CLASH\"", "\"iconStyle\":\"CLASSIC_WARM_HARMONY\"")
                .replace("\"iconStyle\":\"NEON_PRISM\"", "\"iconStyle\":\"CLASSIC_CRYSTAL_RELIEF\"")
                .replace("\"iconStyle\":\"CANDY_POP\"", "\"iconStyle\":\"CLASSIC_CRYSTAL_RELIEF\"")
                .replace("\"NOTO_SERIF_SC\"", "\"OPPO_SANS\"")
                .replace("\"FANGSONG_GB2312\"", "\"OPPO_SANS\"")
                .replace("\"KAITI_GB2312\"", "\"OPPO_SANS\"")
                .replace("\"YOUYUAN\"", "\"OPPO_SANS\"")
                .replace("\"HUMANIST\"", "\"HARMONYOS_SANS\"")
                .replace("\"EDITORIAL\"", "\"OPPO_SANS\"")
            runCatching { speechJson.decodeFromString<AppearanceSettings>(migratedRaw) }.getOrNull()
        } ?: AppearanceSettings()
        return base.copy(
            skin = if (this[APPEARANCE_SKIN] == null && (this[APPEARANCE_DEFAULT_SKIN_VERSION] ?: 0) < CURRENT_APPEARANCE_DEFAULT_SKIN_VERSION) {
                AppearanceSkin.CLASSIC
            } else AppearanceSkin.fromPersistedValue(this[APPEARANCE_SKIN] ?: base.skin.persistedValue),
            themeMode = AppearanceThemeMode.fromPersistedValue(this[APPEARANCE_THEME_MODE] ?: base.themeMode.persistedValue),
            monetEnabled = this[APPEARANCE_MONET_ENABLED] ?: base.monetEnabled,
            paletteStyle = AppearancePaletteStyle.fromPersistedValue(this[APPEARANCE_PALETTE_STYLE] ?: base.paletteStyle.persistedValue),
            accentColor = AppearanceAccentColor.fromPersistedValue(this[APPEARANCE_ACCENT_COLOR] ?: base.accentColor.persistedValue),
            pureBlackEnabled = this[APPEARANCE_PURE_BLACK_ENABLED] ?: base.pureBlackEnabled,
            blurEnabled = this[APPEARANCE_BLUR_ENABLED] ?: base.blurEnabled,
            topBarBlurStyle = AppearanceTopBarBlurStyle.fromPersistedValue(
                this[APPEARANCE_TOP_BAR_BLUR_STYLE] ?: base.topBarBlurStyle.persistedValue,
            ),
            swipeDismissEnabled = this[APPEARANCE_SWIPE_DISMISS_ENABLED] ?: base.swipeDismissEnabled,
            predictiveBackEnabled = this[APPEARANCE_PREDICTIVE_BACK_ENABLED] ?: base.predictiveBackEnabled,
            interfaceScale = this[APPEARANCE_INTERFACE_SCALE] ?: base.interfaceScale,
            fontFamily = AppearanceFontFamily.fromPersistedValue(this[APPEARANCE_FONT_FAMILY] ?: base.fontFamily.persistedValue),
            glassStyle = AppearanceGlassStyle.fromPersistedValue(this[APPEARANCE_GLASS_STYLE] ?: base.glassStyle.persistedValue),
            glassOpacityMultiplier = this[APPEARANCE_GLASS_OPACITY_MULTIPLIER] ?: base.glassOpacityMultiplier,
            glassBlurMultiplier = this[APPEARANCE_GLASS_BLUR_MULTIPLIER] ?: base.glassBlurMultiplier,
            glassRefractionEnabled = this[APPEARANCE_GLASS_REFRACTION_ENABLED] ?: base.glassRefractionEnabled,
            glassBorderIntensity = this[APPEARANCE_GLASS_BORDER_INTENSITY] ?: base.glassBorderIntensity,
            atmosphereIntensity = this[APPEARANCE_ATMOSPHERE_INTENSITY] ?: base.atmosphereIntensity,
            cornerRadiusScale = this[APPEARANCE_CORNER_RADIUS_SCALE] ?: base.cornerRadiusScale,
            surfaceShadowEnabled = this[APPEARANCE_SURFACE_SHADOW_ENABLED] ?: base.surfaceShadowEnabled,
            performanceMode = AppearancePerformanceMode.fromPersistedValue(this[APPEARANCE_PERFORMANCE_MODE] ?: base.performanceMode.persistedValue),
            pressFeedbackEnabled = this[APPEARANCE_PRESS_FEEDBACK_ENABLED] ?: base.pressFeedbackEnabled,
            homeModeSwipeEnabled = this[APPEARANCE_HOME_MODE_SWIPE_ENABLED] ?: base.homeModeSwipeEnabled,
            homeModeSwipeThresholdDp = this[APPEARANCE_HOME_MODE_SWIPE_THRESHOLD_DP] ?: base.homeModeSwipeThresholdDp,
            customAccentEnabled = this[APPEARANCE_CUSTOM_ACCENT_ENABLED] ?: base.customAccentEnabled,
            customAccentHue = this[APPEARANCE_CUSTOM_ACCENT_HUE] ?: base.customAccentHue,
            customAccentSaturation = this[APPEARANCE_CUSTOM_ACCENT_SATURATION] ?: base.customAccentSaturation,
            customAccentLightness = this[APPEARANCE_CUSTOM_ACCENT_LIGHTNESS] ?: base.customAccentLightness,
            iconStyle = AppearanceIconStyle.fromPersistedValue(this[APPEARANCE_ICON_STYLE] ?: base.iconStyle.persistedValue),
            iconVibrancy = this[APPEARANCE_ICON_VIBRANCY] ?: base.iconVibrancy,
            cardSpacingScale = this[APPEARANCE_CARD_SPACING_SCALE] ?: base.cardSpacingScale,
            dividerAlphaScale = this[APPEARANCE_DIVIDER_ALPHA_SCALE] ?: base.dividerAlphaScale,
            fontWeightOffset = this[APPEARANCE_FONT_WEIGHT_OFFSET] ?: base.fontWeightOffset,
            bounceIntensity = this[APPEARANCE_BOUNCE_INTENSITY] ?: base.bounceIntensity,
            messageTypography = this[MESSAGE_TYPOGRAPHY]?.let { raw ->
                runCatching { speechJson.decodeFromString<MessageTypographySettings>(raw).normalized() }.getOrNull()
            } ?: base.messageTypography,
        ).normalized()
    }

    private fun MutablePreferences.putAppearance(settings: AppearanceSettings) {
        val normalized = settings.normalized()
        this[APPEARANCE_DIY_SNAPSHOT_JSON] = speechJson.encodeToString(normalized)
        this[APPEARANCE_SKIN] = normalized.skin.persistedValue
        this[APPEARANCE_THEME_MODE] = normalized.themeMode.persistedValue
        this[APPEARANCE_MONET_ENABLED] = normalized.monetEnabled
        this[APPEARANCE_PALETTE_STYLE] = normalized.paletteStyle.persistedValue
        this[APPEARANCE_ACCENT_COLOR] = normalized.accentColor.persistedValue
        this[APPEARANCE_PURE_BLACK_ENABLED] = normalized.pureBlackEnabled
        this[APPEARANCE_BLUR_ENABLED] = normalized.blurEnabled
        this[APPEARANCE_TOP_BAR_BLUR_STYLE] = normalized.topBarBlurStyle.persistedValue
        this[APPEARANCE_SWIPE_DISMISS_ENABLED] = normalized.swipeDismissEnabled
        this[APPEARANCE_PREDICTIVE_BACK_ENABLED] = normalized.predictiveBackEnabled
        this[APPEARANCE_INTERFACE_SCALE] = normalized.interfaceScale
        this[APPEARANCE_FONT_FAMILY] = normalized.fontFamily.persistedValue
        this[APPEARANCE_GLASS_STYLE] = normalized.glassStyle.persistedValue
        this[APPEARANCE_GLASS_OPACITY_MULTIPLIER] = normalized.glassOpacityMultiplier
        this[APPEARANCE_GLASS_BLUR_MULTIPLIER] = normalized.glassBlurMultiplier
        this[APPEARANCE_GLASS_REFRACTION_ENABLED] = normalized.glassRefractionEnabled
        this[APPEARANCE_GLASS_BORDER_INTENSITY] = normalized.glassBorderIntensity
        this[APPEARANCE_ATMOSPHERE_INTENSITY] = normalized.atmosphereIntensity
        this[APPEARANCE_CORNER_RADIUS_SCALE] = normalized.cornerRadiusScale
        this[APPEARANCE_SURFACE_SHADOW_ENABLED] = normalized.surfaceShadowEnabled
        this[APPEARANCE_PERFORMANCE_MODE] = normalized.performanceMode.persistedValue
        this[APPEARANCE_PRESS_FEEDBACK_ENABLED] = normalized.pressFeedbackEnabled
        this[APPEARANCE_HOME_MODE_SWIPE_ENABLED] = normalized.homeModeSwipeEnabled
        this[APPEARANCE_HOME_MODE_SWIPE_THRESHOLD_DP] = normalized.homeModeSwipeThresholdDp
        this[APPEARANCE_CUSTOM_ACCENT_ENABLED] = normalized.customAccentEnabled
        this[APPEARANCE_CUSTOM_ACCENT_HUE] = normalized.customAccentHue
        this[APPEARANCE_CUSTOM_ACCENT_SATURATION] = normalized.customAccentSaturation
        this[APPEARANCE_CUSTOM_ACCENT_LIGHTNESS] = normalized.customAccentLightness
        this[APPEARANCE_ICON_STYLE] = normalized.iconStyle.persistedValue
        this[APPEARANCE_ICON_VIBRANCY] = normalized.iconVibrancy
        this[APPEARANCE_CARD_SPACING_SCALE] = normalized.cardSpacingScale
        this[APPEARANCE_DIVIDER_ALPHA_SCALE] = normalized.dividerAlphaScale
        this[APPEARANCE_FONT_WEIGHT_OFFSET] = normalized.fontWeightOffset
        this[APPEARANCE_BOUNCE_INTENSITY] = normalized.bounceIntensity
        this[MESSAGE_TYPOGRAPHY] = speechJson.encodeToString(normalized.messageTypography.normalized())
        this[APPEARANCE_DEFAULT_SKIN_VERSION] = CURRENT_APPEARANCE_DEFAULT_SKIN_VERSION
    }

    private const val CURRENT_APPEARANCE_DEFAULT_SKIN_VERSION = 2
}
