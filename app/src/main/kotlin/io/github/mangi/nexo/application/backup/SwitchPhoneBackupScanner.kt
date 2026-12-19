package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.agent.connector.ConnectorConfigStore
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.fork.a2a.A2AInboundConfigStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.BackupScanReport
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fast (<1s) pre-backup scanner producing per-module item counts, byte estimates, live secret
 * presence flags, and excluded Linux rootfs / local LLM weight totals.
 */
internal object SwitchPhoneBackupScanner {
    suspend fun scan(
        context: Context,
        includeNotepad: Boolean = true,
        nowMillis: () -> Long = System::currentTimeMillis,
    ): BackupScanReport = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        SwitchPhoneScan(
            layout = SwitchPhoneModuleLayout,
            mediaCount = MediaArtifactStore.stats(appContext).first,
            connectors = runCatching { ConnectorConfigStore(appContext).load().size }.getOrDefault(0),
            mailAccounts = countMailAccounts(appContext),
            cloudDrives = countCloudDriveGrants(appContext),
            mcpOAuth = countMcpOAuthCredentials(appContext),
        ).scan(appContext.filesDir, DatabaseRegistry.snapshotStats(appContext), includeNotepad, nowMillis) {
            detectLiveSecrets(appContext, it)
        }
    }

    suspend fun requiresPasswordForSelection(
        context: Context,
        selectedModules: Set<BackupModuleId>,
    ): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        selectedModules.any { module -> detectLiveSecrets(appContext, module) }
    }

    private suspend fun detectLiveSecrets(context: Context, module: BackupModuleId): Boolean = when (module) {
        BackupModuleId.MODELS_AND_CREDENTIALS -> hasModelOrApiSecrets(context)
        BackupModuleId.NEXO_PLUGINS -> hasPlugin2Secrets(context)
        BackupModuleId.SKILLS_AND_MCP -> hasSkillsMcpA2ASecrets(context)
        else -> false
    }

    private suspend fun hasModelOrApiSecrets(context: Context): Boolean {
        if (SwitchPhoneModuleLayout.hasCachedRuntimeApiKey(context)) return true
        val hasDbApiKey = runCatching {
            val dbFile = context.getDatabasePath(DatabaseRegistry.CORE_DB_NAME)
            if (!dbFile.isFile && !NexoCoreDatabase.isOpen()) return@runCatching false
            NexoCoreDatabase.get(context).providerDao().providers().any {
                it.provider.authMode == ProviderAuthModes.API_KEY && it.provider.apiKeyCiphertext.isNotEmpty()
            }
        }.getOrElse { if (it is CancellationException || it is Error) throw it else false }
        if (hasDbApiKey) return true
        val credDir = File(context.noBackupFilesDir, "provider_credentials")
        if (credDir.isDirectory && credDir.listFiles().orEmpty().any { it.isFile && it.length() > 0L }) {
            return true
        }
        val speechHas = runCatching {
            PortableSecretsBundle(speechCredentials = SpeechSettingsRepository.credentials(context)).hasCredentials()
        }.getOrElse { if (it is CancellationException || it is Error) throw it else false }
        if (speechHas) return true
        return runCatching {
            PortableSecretsBundle(cloudToolsCredentials = CloudToolsSettingsRepository.credentials(context)).hasCredentials()
        }.getOrElse { if (it is CancellationException || it is Error) throw it else false }
    }

    private fun hasPlugin2Secrets(context: Context): Boolean {
        val prefs = context.getSharedPreferences(SwitchPhoneModuleLayout.PLUGIN2_SECRETS_NAME, Context.MODE_PRIVATE)
        // Any stored value requires encryption, even if the device key is currently unavailable.
        return prefs.all.isNotEmpty()
    }

    private fun hasSkillsMcpA2ASecrets(context: Context): Boolean {
        val mcpPrefs = context.getSharedPreferences(McpSecretStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        if (mcpPrefs.all.isNotEmpty()) return true
        val mcpProtectedPrefs = context.getSharedPreferences(
            McpSecretStore.PROTECTED_PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        )
        if (mcpProtectedPrefs.all.keys.any { it.startsWith("protected_") || it.startsWith("oauth_binding_") }) {
            return true
        }
        val mcpOAuthDir = File(context.noBackupFilesDir, SwitchPhoneModuleLayout.MCP_OAUTH_DIR_NAME)
        if (mcpOAuthDir.isDirectory && mcpOAuthDir.listFiles().orEmpty().any { it.isFile && it.length() > 0L }) {
            return true
        }
        val a2aPrefs = context.getSharedPreferences(
            SwitchPhoneModuleLayout.A2A_SECRETS_PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        if (a2aPrefs.all.isNotEmpty()) return true
        val hasInbound = runCatching { !A2AInboundConfigStore(context).loadToken().isNullOrBlank() }.getOrDefault(false)
        if (hasInbound) return true
        return runCatching { ConnectorConfigStore(context).exportCredentials().isNotEmpty() }.getOrDefault(false)
    }

    internal fun countMailAccounts(context: Context): Int = runCatching {
        val prefs = context.getSharedPreferences(SwitchPhoneModuleLayout.A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.all.keys.mapNotNullTo(linkedSetOf()) { key ->
            when {
                key.startsWith("nexo-mail.") -> key.removePrefix("nexo-mail.")
                key.startsWith("eta-mail.") -> key.removePrefix("eta-mail.")
                else -> null
            }?.takeIf(String::isNotBlank)
        }.size
    }.getOrDefault(0)

    internal fun countCloudDriveGrants(context: Context): Int = runCatching {
        val prefs = context.getSharedPreferences(SwitchPhoneModuleLayout.A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE)
        val keys = prefs.all.keys
        var count = 0
        if ("nexo-drive.115" in keys || "eta-drive.115" in keys) count++
        if ("nexo-drive.123" in keys || "eta-drive.123" in keys) count++
        count
    }.getOrDefault(0)

    internal fun countMcpOAuthCredentials(context: Context): Int = runCatching {
        val serverIds = linkedSetOf<String>()
        val protectedPrefs = context.getSharedPreferences(
            McpSecretStore.PROTECTED_PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        )
        protectedPrefs.all.keys.forEach { key ->
            if (key.startsWith("oauth_binding_")) {
                key.removePrefix("oauth_binding_").takeIf(String::isNotBlank)?.let(serverIds::add)
            }
        }
        val mcpPrefs = context.getSharedPreferences(McpSecretStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        mcpPrefs.all.keys.forEach { key ->
            if (key.startsWith(SwitchPhoneModuleLayout.BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)) {
                key.removePrefix(SwitchPhoneModuleLayout.BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)
                    .takeIf(String::isNotBlank)
                    ?.let(serverIds::add)
            }
        }
        val oauthDir = File(context.noBackupFilesDir, SwitchPhoneModuleLayout.MCP_OAUTH_DIR_NAME)
        val fileCount = if (oauthDir.isDirectory) {
            oauthDir.listFiles().orEmpty().count { it.isFile && it.length() > 0L }
        } else {
            0
        }
        maxOf(serverIds.size, fileCount)
    }.getOrDefault(0)
}
