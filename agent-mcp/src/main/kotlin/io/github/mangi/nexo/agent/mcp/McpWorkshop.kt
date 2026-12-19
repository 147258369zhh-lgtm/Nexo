package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.mangi.nexo.data.repository.McpCredentialStatus
import io.github.mangi.nexo.data.repository.McpServerStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Both installation routes re-read the directory if another writer added the same preset. */
class McpWorkshop(private val store: McpServerStore<*>) {
    private suspend fun install(
        lookup: (List<McpServerSetting>) -> McpServerSetting?,
        add: suspend () -> McpServerSetting,
    ): McpServerSetting = lookup(store.servers()) ?: try {
        add()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        lookup(store.servers()) ?: throw failure
    }

    suspend fun installRemote(preset: McpWorkshopPreset): McpServerSetting {
        val draft = preset.draft(enabled = preset.opensAuthorization)
        return install(preset::installedIn) { store.addUnconfigured(draft) }
    }

    suspend fun installedStdio(id: String): McpServerSetting? = withContext(Dispatchers.IO) {
        McpPresetServerIds.installedStdio(store.servers(), id)
    }

    suspend fun loadStdio(context: Context, id: String): Pair<StdioPreset, String> = withContext(Dispatchers.IO) {
        val recipe = requireNotNull(StdioPresets.read(context)[id])
        val backend = runCatching {
            LinuxEnvironmentSettingsRepository.executionSelection(context).backend.wireName
        }.getOrElse { McpExecutionProcess.activeLinuxBackendWireName(context) }
        recipe to backend
    }

    suspend fun installStdio(
        id: String,
        draft: McpServerSetting,
        credential: McpCredential.StdioEnvironment?,
    ): McpServerSetting = withContext(Dispatchers.IO) {
        install({ McpPresetServerIds.installedStdio(it, id) }) {
            if (credential == null) store.addUnconfigured(draft)
            else store.addWithCredential(draft, credential)
        }
    }

    fun requiresCredential(server: McpServerSetting): Boolean = server.transportType == McpTransportType.HTTP &&
        (server.authorizationType != McpAuthorizationType.NONE || McpConnectorAuthorization.officialCredentialPage(server) != null)

    suspend fun displayCredentialStatus(server: McpServerSetting): McpCredentialStatus? =
        if (!requiresCredential(server) || !server.enabled) null else withContext(Dispatchers.IO) {
            runCatching { store.credentialStatus(server.id) }.getOrDefault(McpCredentialStatus.UNAVAILABLE)
        }

    suspend fun needsAuthorization(preset: McpWorkshopPreset, saved: McpServerSetting): Boolean {
        if (!preset.opensAuthorization || !(McpConnectorAuthorization.acceptsOAuthRegistration(saved) ||
                McpConnectorAuthorization.officialCredentialPage(saved) != null)) return false
        val status = withContext(Dispatchers.IO) {
            runCatching { store.credentialStatus(saved.id) }.getOrElse {
                if (it is CancellationException) throw it
                McpCredentialStatus.UNAVAILABLE
            }
        }
        if (status != McpCredentialStatus.MISSING) return false
        if (!saved.enabled) withContext(Dispatchers.IO) {
            // The authorization dialog re-reads and enables the current target before launch.
            runCatching { store.update(saved, saved.copy(enabled = true)) }
                .onFailure { if (it is CancellationException) throw it }
        }
        return true
    }
}
