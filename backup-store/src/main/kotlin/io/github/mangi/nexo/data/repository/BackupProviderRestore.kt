package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.ProviderDao
import io.github.mangi.nexo.data.db.ProviderEntity
import io.github.mangi.nexo.data.db.ProviderModelEntity
import io.github.mangi.nexo.data.model.ProviderAuthModes

internal suspend fun mergeProviders(
    providerDao: ProviderDao,
    backupProviders: List<NexoBackupProvider>,
    providerKeyCipher: ProviderApiKeyCipher,
    importedOAuthProviders: MutableList<ProviderEntity>,
    importedCredentialIds: MutableSet<String>,
) {
    val existingProviders = providerDao.providers()
    val existingById = existingProviders.associateBy { it.provider.id }
    val usedModelRowIds = providerDao.allModelRowIds().toMutableSet()
    var nextProviderSort = (existingProviders.maxOfOrNull { it.provider.sortOrder } ?: -1) + 1

    fun allocateUniqueModelRows(targetProviderId: String, models: List<ProviderModelEntity>): List<ProviderModelEntity> =
        models.map { model ->
            val safeRowId = if (usedModelRowIds.add(model.id)) {
                model.id
            } else {
                var candidate = java.util.UUID.randomUUID().toString()
                while (!usedModelRowIds.add(candidate)) {
                    candidate = java.util.UUID.randomUUID().toString()
                }
                candidate
            }
            model.copy(id = safeRowId, providerId = targetProviderId)
        }

    for (backup in backupProviders) {
        val existing = existingById[backup.provider.id]
        if (existing != null) {
            // 保留现有 Nexo 提供商配置与凭据；仅当当前未配置 API Key 时补填导入的明文 Key。
            val existingHasKey = existing.provider.apiKeyCiphertext.isNotBlank() || existing.provider.apiKey.isNotBlank()
            if (!existingHasKey &&
                existing.provider.authMode == ProviderAuthModes.API_KEY &&
                backup.provider.authMode == ProviderAuthModes.API_KEY &&
                backup.provider.apiKey.isNotBlank()
            ) {
                val encrypted = providerKeyCipher.encrypt(existing.provider.id, backup.provider.apiKey)
                if (encrypted.isNotBlank()) {
                    providerDao.setApiKeyCiphertext(existing.provider.id, encrypted)
                }
            }
            val remappedModels = allocateUniqueModelRows(existing.provider.id, backup.models)
            providerDao.appendModelsIfAbsent(existing.provider.id, remappedModels)
        } else {
            val restoredProvider = backup.provider
                .forDatabaseRestore(providerKeyCipher)
                .copy(sortOrder = nextProviderSort++)
            if (ProviderAuthModes.isOAuth(backup.provider.authMode)) {
                importedOAuthProviders += backup.provider
                importedCredentialIds += backup.provider.id
            }
            providerDao.upsertProvider(restoredProvider)
            val remappedModels = allocateUniqueModelRows(restoredProvider.id, backup.models)
            if (remappedModels.isNotEmpty()) {
                providerDao.upsertModels(remappedModels)
            }
        }
    }
}

internal fun ProviderEntity.forDatabaseRestore(cipher: ProviderApiKeyCipher): ProviderEntity =
    if (ProviderAuthModes.isOAuth(authMode)) {
        // 即使提交后进程中断，导入的相同 ID 也不能接上设备中尚未清除的旧授权。
        copy(authMode = ProviderAuthModes.API_KEY, apiKey = "", apiKeyCiphertext = "", isEnabled = false)
    } else copy(
        apiKey = "",
        apiKeyCiphertext = if (authMode == ProviderAuthModes.API_KEY) cipher.encrypt(id, apiKey) else "",
    )
