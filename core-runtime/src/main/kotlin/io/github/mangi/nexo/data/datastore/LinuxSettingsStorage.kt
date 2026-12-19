package io.github.mangi.nexo.data.datastore

import kotlinx.coroutines.flow.Flow

interface LinuxSettingsStorage {
    fun linuxDistributionFlow(): Flow<String?>
    fun linuxBackendFlow(distribution: String): Flow<String?>
    suspend fun setLinuxDistribution(value: String?)
    suspend fun setLinuxBackend(distribution: String, backend: String?)

    companion object {
        @Volatile private var source: LinuxSettingsStorage? = null

        @Synchronized
        fun bind(value: LinuxSettingsStorage) {
            check(source == null || source === value)
            source = value
        }

        fun current(): LinuxSettingsStorage = checkNotNull(source) { "SettingsDataStore.init(context) required" }
    }
}
