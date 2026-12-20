package io.github.mangi.nexo.application.backup

import android.content.Context
import androidx.annotation.VisibleForTesting
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.auth.EncryptedProviderCredentialStorage
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.ApiConnectorCredentialTransfer
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.PortableSecretsRestore
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.IOException

/** Destination-specific credential writers and the rollback fault-injection point. */
internal object SwitchPhoneRestoreRollback {
    @Volatile
    @VisibleForTesting
    internal var beforeSnapshotUnitCopy: ((relativePath: String) -> Unit)? = null

    suspend fun applySecrets(
        context: Context,
        bundle: PortableSecretsBundle,
        secretStores: BackupSecretStores,
    ) {
        val selected = bundle.selectedModules.mapNotNull(BackupModuleId::fromWireId).toSet()
        val effectiveCipher = secretStores.providerKeyCipher
        val providerStorage = EncryptedProviderCredentialStorage(context)
        val mcpStorage = secretStores.mcpSecretStore
        val connectorConfig = secretStores.connectorConfigStore(context)
        val connectorIds = runCatching { connectorConfig.load().map { it.id }.toSet() }.getOrDefault(emptySet())
        val transfer by lazy { secretStores.connectorTransfer(SwitchPhoneModuleLayout) }

        val failures = PortableSecretsRestore.run(
            listOf(
                "providers" to { bundle.providerCredentials.forEach(providerStorage::write) },
                "provider_api_keys" to {
                    val ciphertexts = bundle.providerCiphertextsForRestore(effectiveCipher::encrypt)
                    if (ciphertexts.isNotEmpty()) {
                        val db = NexoCoreDatabase.get(context)
                        db.withTransaction {
                            ciphertexts.forEach { (id, ciphertext) ->
                                db.providerDao().setApiKeyCiphertext(id, ciphertext)
                            }
                        }
                    }
                },
                "mcp" to { bundle.mcpBearerTokens.forEach(mcpStorage::setBearerToken) },
                "mcp_protected" to { bundle.mcpProtectedCredentials.forEach(secretStores::writeProtected) },
                "mcp_oauth" to {
                    bundle.restoreMcpOAuth(SwitchPhoneModuleLayout, secretStores::writeOAuth, mcpStorage::setBearerToken)
                },
                "api_connectors" to {
                    ApiConnectorCredentialTransfer.restore(context, bundle.apiConnectorCredentials, mcpStorage)
                },
                "connectors" to {
                    bundle.connectorCredentials.filterKeys { it in connectorIds }
                        .forEach { (id, token) ->
                            connectorConfig.updateToken(id, token, identityChanged = false)
                        }
                },
                "mail" to { transfer.restoreMail(bundle.mailCredentials) },
                "cloud_drive" to { transfer.restoreDrives(bundle.cloudDriveCredentials) },
                "a2a" to { bundle.restoreA2aSecrets(secretStores.a2aSecretStore::save) },
                "speech" to {
                    bundle.speechCredentials?.takeIf { PortableSecretsBundle(speechCredentials = it).hasCredentials() }
                        ?.let { SpeechSettingsRepository.saveCredentials(context, it) }
                },
                "cloud_tools" to {
                    bundle.cloudToolsCredentials?.takeIf { PortableSecretsBundle(cloudToolsCredentials = it).hasCredentials() }
                        ?.let { CloudToolsSettingsRepository.saveCredentials(context, it) }
                },
                "plugin2" to {
                    if (BackupModuleId.NEXO_PLUGINS in selected || bundle.plugin2Secrets.isNotEmpty()) {
                        secretStores.plugin2SecretStore.replaceFromBackup(bundle.plugin2Secrets)
                    }
                },
            ),
        )
        if (failures.isNotEmpty()) {
            failures.forEach { f ->
                AndroidAgentLogger.warn("Switch-phone secret section failed: section=${f.section} type=${f.error.safeLogType()}")
            }
            throw IOException("备份凭据尚未完整恢复：${failures.joinToString { it.section }}")
        }
    }
}
