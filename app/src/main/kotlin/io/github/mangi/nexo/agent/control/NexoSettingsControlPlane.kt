package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class NexoSettingsControlPlane(context: Context) : SettingsControlService(context, NexoAppControlRegistry) {
    suspend fun updateAppearance(transform: (AppearanceSettings) -> AppearanceSettings): JSONObject =
        withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, "appearance_settings")) {
            NexoAppControlRegistry.updateAppearance(appContext, transform)
        }

    suspend fun saveModel(providerId: String, draft: io.github.mangi.nexo.data.model.Model): io.github.mangi.nexo.data.model.Model =
        withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, "model_settings")) {
            NexoAppControlRegistry.saveModel(appContext, providerId, draft)
        }

    suspend fun setRuntimePreferenceFromUi(key: String, enabled: Boolean): JSONObject =
        withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, "runtime_settings")) {
            NexoAppControlRegistry.setRuntimePreferenceFromUi(appContext, key, enabled)
        }

    internal suspend fun mutateOwnedSettingsFromUi(
        id: String, parameters: JSONObject, source: String, execute: suspend () -> JSONObject,
    ): JSONObject = applyOwnedUiMutation(id, parameters, source, execute)

    companion object {
        @Volatile private var instance: NexoSettingsControlPlane? = null
        fun get(context: Context): NexoSettingsControlPlane = synchronized(this) {
            instance?.takeIf { it.appContext === context.applicationContext }
                ?: NexoSettingsControlPlane(context).also { instance = it }
        }
    }
}
