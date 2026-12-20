package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.data.db.ProviderDao
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.storage.DatabaseTableStats
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.BackupScanReport
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fast (<1s) pre-backup scanner producing per-module item counts, byte estimates, live secret
 * presence flags, and excluded Linux rootfs / local LLM weight totals.
 */
abstract class SwitchPhonePreflight(
    private val layout: SwitchPhoneLayout,
    private val settings: SwitchPhoneSettings,
    private val mediaCount: (Context) -> Int,
    private val connectorCount: (Context) -> Int,
    private val databaseStats: (Context) -> Map<String, DatabaseTableStats>,
    private val coreOpen: () -> Boolean,
    private val providers: (Context) -> ProviderDao,
    private val speechCredentials: suspend (Context) -> SpeechCredentials,
    private val cloudCredentials: suspend (Context) -> CloudToolsCredentials,
    private val mcpPreferences: String,
    private val protectedMcpPreferences: String,
    private val hasInboundToken: (Context) -> Boolean,
    private val hasConnectorCredentials: (Context) -> Boolean,
) {
    suspend fun scan(
        context: Context,
        includeNotepad: Boolean = true,
        nowMillis: () -> Long = System::currentTimeMillis,
    ): BackupScanReport = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        SwitchPhoneScan(
            layout = layout,
            mediaCount = mediaCount(appContext),
            connectors = runCatching { connectorCount(appContext) }.getOrDefault(0),
            mailAccounts = countMailAccounts(appContext),
            cloudDrives = countCloudDriveGrants(appContext),
            mcpOAuth = countMcpOAuthCredentials(appContext),
        ).scan(appContext.filesDir, databaseStats(appContext), includeNotepad, nowMillis) {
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
        if (settings.hasCachedRuntimeApiKey(context)) return true
        val hasDbApiKey = runCatching {
            val dbFile = context.getDatabasePath(ProcessOwnership.CORE_DB_NAME)
            if (!dbFile.isFile && !coreOpen()) return@runCatching false
            providers(context).providers().any {
                it.provider.authMode == ProviderAuthModes.API_KEY && it.provider.apiKeyCiphertext.isNotEmpty()
            }
        }.getOrElse { if (it is CancellationException || it is Error) throw it else false }
        if (hasDbApiKey) return true
        val credDir = File(context.noBackupFilesDir, "provider_credentials")
        if (credDir.isDirectory && credDir.listFiles().orEmpty().any { it.isFile && it.length() > 0L }) {
            return true
        }
        val speechHas = runCatching {
            PortableSecretsBundle(speechCredentials = speechCredentials(context)).hasCredentials()
        }.getOrElse { if (it is CancellationException || it is Error) throw it else false }
        if (speechHas) return true
        return runCatching {
            PortableSecretsBundle(cloudToolsCredentials = cloudCredentials(context)).hasCredentials()
        }.getOrElse { if (it is CancellationException || it is Error) throw it else false }
    }

    private fun hasPlugin2Secrets(context: Context): Boolean {
        val prefs = context.getSharedPreferences(layout.PLUGIN2_SECRETS_NAME, Context.MODE_PRIVATE)
        // Any stored value requires encryption, even if the device key is currently unavailable.
        return prefs.all.isNotEmpty()
    }

    private fun hasSkillsMcpA2ASecrets(context: Context): Boolean {
        val mcpPrefs = context.getSharedPreferences(mcpPreferences, Context.MODE_PRIVATE)
        if (mcpPrefs.all.isNotEmpty()) return true
        val mcpProtectedPrefs = context.getSharedPreferences(
            protectedMcpPreferences,
            Context.MODE_PRIVATE,
        )
        if (mcpProtectedPrefs.all.keys.any { it.startsWith("protected_") || it.startsWith("oauth_binding_") }) {
            return true
        }
        val mcpOAuthDir = File(context.noBackupFilesDir, layout.MCP_OAUTH_DIR_NAME)
        if (mcpOAuthDir.isDirectory && mcpOAuthDir.listFiles().orEmpty().any { it.isFile && it.length() > 0L }) {
            return true
        }
        val a2aPrefs = context.getSharedPreferences(
            layout.A2A_SECRETS_PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        if (a2aPrefs.all.isNotEmpty()) return true
        val hasInbound = runCatching { hasInboundToken(context) }.getOrDefault(false)
        if (hasInbound) return true
        return runCatching { hasConnectorCredentials(context) }.getOrDefault(false)
    }

    fun countMailAccounts(context: Context): Int = runCatching {
        val prefs = context.getSharedPreferences(layout.A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.all.keys.mapNotNullTo(linkedSetOf()) { key ->
            when {
                key.startsWith("nexo-mail.") -> key.removePrefix("nexo-mail.")
                key.startsWith("eta-mail.") -> key.removePrefix("eta-mail.")
                else -> null
            }?.takeIf(String::isNotBlank)
        }.size
    }.getOrDefault(0)

    fun countCloudDriveGrants(context: Context): Int = runCatching {
        val prefs = context.getSharedPreferences(layout.A2A_SECRETS_PREFS_NAME, Context.MODE_PRIVATE)
        val keys = prefs.all.keys
        var count = 0
        if ("nexo-drive.115" in keys || "eta-drive.115" in keys) count++
        if ("nexo-drive.123" in keys || "eta-drive.123" in keys) count++
        count
    }.getOrDefault(0)

    fun countMcpOAuthCredentials(context: Context): Int = runCatching {
        val serverIds = linkedSetOf<String>()
        val protectedPrefs = context.getSharedPreferences(
            protectedMcpPreferences,
            Context.MODE_PRIVATE,
        )
        protectedPrefs.all.keys.forEach { key ->
            if (key.startsWith("oauth_binding_")) {
                key.removePrefix("oauth_binding_").takeIf(String::isNotBlank)?.let(serverIds::add)
            }
        }
        val mcpPrefs = context.getSharedPreferences(mcpPreferences, Context.MODE_PRIVATE)
        mcpPrefs.all.keys.forEach { key ->
            if (key.startsWith(layout.BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)) {
                key.removePrefix(layout.BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)
                    .takeIf(String::isNotBlank)
                    ?.let(serverIds::add)
            }
        }
        val oauthDir = File(context.noBackupFilesDir, layout.MCP_OAUTH_DIR_NAME)
        val fileCount = if (oauthDir.isDirectory) {
            oauthDir.listFiles().orEmpty().count { it.isFile && it.length() > 0L }
        } else {
            0
        }
        maxOf(serverIds.size, fileCount)
    }.getOrDefault(0)
}
