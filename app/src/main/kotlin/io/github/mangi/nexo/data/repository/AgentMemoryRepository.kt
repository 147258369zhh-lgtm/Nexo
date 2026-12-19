package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import kotlinx.coroutines.flow.Flow

internal object AgentMemoryRepository : ScopedMemoryRepository() {
    internal fun resetForTests(context: Context) = resetStores(context)

    fun enabledFlow(): Flow<Boolean> = SettingsDataStore.memoryEnabledFlow()

    suspend fun isEnabled(): Boolean = SettingsDataStore.settings().memoryEnabled

    suspend fun setEnabled(enabled: Boolean) {
        io.github.mangi.nexo.agent.control.NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.memory.enabled", org.json.JSONObject().put("enabled", enabled),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER)
    }
}
