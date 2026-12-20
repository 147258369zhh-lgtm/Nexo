package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope

internal object NexoBackupRepository : LogicalBackupStore<NexoCoreDatabase>(
    databaseFor = { NexoCoreDatabase.get(it) },
    providerDao = NexoCoreDatabase::providerDao,
    conversationDao = NexoCoreDatabase::conversationDao,
    characterDao = NexoCoreDatabase::characterDao,
    memoryDao = NexoCoreDatabase::memoryDao,
    preferences = SettingsDataStore,
    characters = CharacterBackupTransfer,
    initializeCharacters = CharacterRepository::initialize,
    memoryFiles = object : BackupMemoryFiles {
        override fun read(scope: AgentMemoryScope) = AgentMemoryRepository.snapshot(scope).content
        override fun write(scope: AgentMemoryScope, content: String) {
            AgentMemoryRepository.replaceAll(scope, content)
        }
        override fun listScopes() = AgentMemoryRepository.listScopes()
        override fun clearScopedScopes() {
            AgentMemoryRepository.clearScopedScopes()
        }
    },
    exportEvidence = { ApprovalLearningStore(it).exportEvidence() },
    forgetProviderCredentials = { ProviderCredentialRepository.forget(it) },
    providers = { ProviderRepository },
)
