package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.json.JSONObject

class SwitchPhoneSettings(
    private val storage: SettingsStorage,
    private val runtimeConfigKey: String,
    private val layout: SwitchPhoneLayout,
) {
    fun dumpSharedPreferences(
        context: Context,
        name: String,
        scrubRuntimeApiKey: Boolean = false,
    ): LogicalPrefsSnapshot = LogicalPreferences.dumpSharedPreferences(
        context,
        name,
        runtimeConfigKey.takeIf { scrubRuntimeApiKey },
    )

    suspend fun captureModelSettings(providerIds: List<String>): ModelSettingsLogicalSnapshot {
        val settings = storage.settings()
        val byProvider = linkedMapOf<String, String>()
        providerIds.forEach { id ->
            storage.selectedModelIdForProvider(id)?.takeIf(String::isNotBlank)?.let { byProvider[id] = it }
        }
        return ModelSettingsLogicalSnapshot(
            selectedProviderId = settings.selectedProviderId,
            selectedModelId = settings.selectedModelId,
            officialModelCatalogRevision = storage.officialModelCatalogRevision(),
            modelRoleSettings = storage.modelRoleSettings(),
            modelCandidateSettings = storage.modelCandidateSettings(),
            modelFallbackSettings = storage.modelFallbackSettings(),
            automationModelSettings = storage.automationModelSettings(),
            selectedModelByProvider = byProvider,
        )
    }

    suspend fun captureAppSettings(): AppSettingsLogicalSnapshot {
        val settings = storage.settings()
        val linuxDist = storage.linuxDistributionFlow().first()
        val linuxBackends = buildMap {
            listOfNotNull(linuxDist, "ubuntu").distinct().forEach { dist ->
                storage.linuxBackendFlow(dist).first()?.let { put(dist, it) }
            }
        }
        return AppSettingsLogicalSnapshot(
            appearance = settings.appearance,
            memoryEnabled = settings.memoryEnabled,
            speechSettings = storage.speechSettings(),
            webToolsSettings = storage.webToolsSettings(),
            cloudToolsSettings = storage.cloudToolsSettings(),
            subagentSettings = storage.subagentSettings(),
            agentPermissionMode = storage.agentPermissionMode(),
            linuxDistribution = linuxDist,
            linuxBackends = linuxBackends,
        )
    }

    suspend fun applyModelSettings(snapshot: ModelSettingsLogicalSnapshot) {
        snapshot.selectedModelByProvider.forEach { (pid, mid) ->
            storage.setSelection(pid, mid)
        }
        storage.setSelection(snapshot.selectedProviderId, snapshot.selectedModelId)
        storage.setOfficialModelCatalogRevision(snapshot.officialModelCatalogRevision)
        storage.setModelRoleSettings(snapshot.modelRoleSettings.normalized())
        storage.setModelCandidateSettings(snapshot.modelCandidateSettings.normalized())
        storage.setModelFallbackSettings(snapshot.modelFallbackSettings.normalized())
        storage.setAutomationModelSettings(snapshot.automationModelSettings)
    }

    suspend fun applyAppSettings(snapshot: AppSettingsLogicalSnapshot) {
        storage.updateSettings { current ->
            current.copy(
                memoryEnabled = snapshot.memoryEnabled,
                appearance = snapshot.appearance.normalized(),
            )
        }
        storage.setSpeechSettings(snapshot.speechSettings)
        storage.setWebToolsSettings(snapshot.webToolsSettings)
        storage.setCloudToolsSettings(snapshot.cloudToolsSettings)
        storage.setSubagentSettings(snapshot.subagentSettings)
        storage.setAgentPermissionMode(snapshot.agentPermissionMode)
        storage.setLinuxDistribution(snapshot.linuxDistribution)
        snapshot.linuxBackends.forEach { (dist, backend) ->
            storage.setLinuxBackend(dist, backend)
        }
    }

    fun hasCachedRuntimeApiKey(context: Context): Boolean {
        val raw = context.applicationContext
            .getSharedPreferences(layout.AGENT_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(runtimeConfigKey, "")
            .orEmpty()
        if (raw.isBlank()) return false
        return try {
            JSONObject(raw).optString("apiKey").isNotBlank()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A malformed runtime configuration cannot rule out a cached key.
            true
        }
    }
}
