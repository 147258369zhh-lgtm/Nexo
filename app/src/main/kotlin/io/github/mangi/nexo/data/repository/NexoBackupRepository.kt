package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.data.db.ConversationMessageOriginEntity
import io.github.mangi.nexo.data.db.ConversationBranchSetupEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.ProviderEntity
import io.github.mangi.nexo.data.db.ProviderModelEntity
import io.github.mangi.nexo.data.db.ProviderWithModelsSeed
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.ApprovalPreferenceBackup
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import java.io.InputStream
import java.io.OutputStream
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.fork.learning.LearningDatabase

/** Nexo 用户数据备份；旧备份没有角色字段时保留设备上的角色库。 */
@Serializable
internal data class NexoBackupDocument(
    @kotlinx.serialization.Required val format: String = FORMAT,
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAt: Long,
    val providers: List<NexoBackupProvider> = emptyList(),
    val catalogRevision: Int = 0,
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val modelRoles: ModelRoleSettings? = null,
    val agentPermissionMode: AgentPermissionMode = AgentPermissionMode.SMART_APPROVAL,
    val approvalPreferences: ApprovalPreferenceBackup? = null,
    val conversations: List<ConversationEntity> = emptyList(),
    val messages: List<ConversationMessageEntity> = emptyList(),
    val contextCheckpoints: List<ConversationContextCheckpointEntity> = emptyList(),
    val branches: List<ConversationBranchEntity> = emptyList(),
    val messageOrigins: List<ConversationMessageOriginEntity> = emptyList(),
    val branchSetups: List<ConversationBranchSetupEntity> = emptyList(),
    val conversationState: ConversationStateEntity? = null,
    val memoryMd: String = "",
    val memoryScopes: List<NexoBackupMemoryScope> = emptyList(),
    val memoryEntries: List<MemoryEntry> = emptyList(),
    val roleplay: CharacterBackupData? = null,
    val includedContents: Set<NexoBackupContent> = NexoBackupContent.entries.toSet(),
) {
    companion object {
        const val FORMAT = "nexo-backup"
        // 旧版会把未知原生 Provider 当作 OpenAI-compatible，必须通过备份版本阻止错误恢复。
        const val SCHEMA_VERSION = 9
    }
}

@Serializable
internal data class NexoBackupMemoryScope(
    val type: String,
    val id: String,
    val content: String,
)

@Serializable
internal data class NexoBackupProvider(
    val provider: ProviderEntity,
    val models: List<ProviderModelEntity> = emptyList(),
)

internal data class NexoBackupSummary(
    val providerCount: Int,
    val modelCount: Int,
    val conversationCount: Int,
    val messageCount: Int,
    val memoryBytes: Int,
    val characterCount: Int = 0,
    val privateFileCount: Int = 0,
    val privateBytes: Long = 0L,
    val encrypted: Boolean = false,
    val restartRequired: Boolean = false,
    val includedContents: Set<NexoBackupContent> = NexoBackupContent.entries.toSet(),
    val fullArchive: Boolean = false,
    val legacySource: Boolean = false,
    val inspectionOnly: Boolean = false,
    val sourceApplicationId: String? = null,
    val sourceVersionName: String? = null,
    val migrationSchemaVersion: Int? = null,
    val selectedModules: Set<io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId> = emptySet(),
    val moduleItemCounts: Map<io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId, Int> = emptyMap(),
    val moduleBytes: Map<io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId, Long> = emptyMap(),
    val excludedLinuxBytes: Long = 0L,
    val excludedLocalModelBytes: Long = 0L,
)

internal enum class NexoBackupImportMode {
    REPLACE,
    MERGE,
}

internal fun mergeBackupMarkdownMemory(existing: String, incoming: String, maxBytes: Int = 512 * 1024): String {
    val cur = existing.trim()
    val add = incoming.trim()
    if (add.isBlank()) return cur
    if (cur.isBlank()) return add
    if (cur.contains(add)) return cur
    val separator = "\n\n<!-- Eta 导入记忆 -->\n\n"
    val combined = cur + separator + add
    if (combined.toByteArray(Charsets.UTF_8).size <= maxBytes) return combined
    val remaining = (maxBytes - (cur + separator).toByteArray(Charsets.UTF_8).size).coerceAtLeast(0)
    if (remaining < 32) return cur
    val trimmedAdd = add.toByteArray(Charsets.UTF_8).copyOf(remaining).toString(Charsets.UTF_8)
        .dropLastWhile { it == '\uFFFD' }
        .trimEnd()
    return if (trimmedAdd.isBlank()) cur else cur + separator + trimmedAdd
}

internal class NexoBackupException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

internal object NexoBackupRepository {
    private const val EXPORT_PAGE_SIZE = 64

    suspend fun export(context: Context, output: OutputStream,
        contents: Set<NexoBackupContent> = NexoBackupContent.entries.toSet(),
        includeApprovalEvidence: Boolean = false,
        includeProviderApiKeys: Boolean = false,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        onProgress: (NexoBackupProgress) -> Unit = {},
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        require(contents.isNotEmpty()) { "请至少选择一种备份内容" }
        require(!includeProviderApiKeys || output is NexoBackupEncryptedOutputStream) {
            "Provider API keys require encrypted backup output"
        }
        var phase = "prepare_export"
        var records = 0L
        var lastProgressAt = 0L
        fun reportProgress(force: Boolean = false) {
            val now = System.nanoTime()
            if (force || now - lastProgressAt >= 200_000_000L) {
                onProgress(NexoBackupProgress(phase = phase, records = records))
                lastProgressAt = now
            }
        }
        try {
            reportProgress(force = true)
            val appContext = context.applicationContext
            CharacterRepository.initialize(appContext)
            val database = NexoDatabase.get(appContext)
            val settings = SettingsDataStore.settings()
            val modelRoles = if (NexoBackupContent.MODELS in contents) SettingsDataStore.modelRoleSettings() else null
            val catalogRevision = SettingsDataStore.officialModelCatalogRevision()
            val approvalEvidence = if (includeApprovalEvidence) ApprovalLearningStore(appContext).exportEvidence() else null
            val summary = NexoBackupJsonStreams.export(
                appContext, output, onPhase = { phase = it }, stageOnDisk = !includeProviderApiKeys,
            ) { writer ->
                database.withTransaction {
                    val dao = database.conversationDao()
                    val providers = if (NexoBackupContent.MODELS in contents) database.providerDao().providers().map {
                        val provider = it.provider
                        val key = if (includeProviderApiKeys && provider.authMode == ProviderAuthModes.API_KEY) {
                            providerKeyCipher.decrypt(provider.id, provider.apiKeyCiphertext)
                        } else ""
                        NexoBackupProvider(provider.copy(apiKey = key, apiKeyCiphertext = ""), it.models)
                    } else emptyList()
                    records += providers.size + providers.sumOf { it.models.size }
                    reportProgress(force = true)
                    val memory = if (NexoBackupContent.MEMORY in contents) AgentMemoryRepository.snapshot().content else ""
                    val memoryScopes = if (NexoBackupContent.MEMORY in contents) AgentMemoryRepository.listScopes().mapNotNull { scope ->
                        if (scope.type == AgentMemoryScopeType.GLOBAL) return@mapNotNull null
                        NexoBackupMemoryScope(scope.type.path, scope.id.orEmpty(), AgentMemoryRepository.snapshot(scope).content)
                    } else emptyList()
                    writer.value("format", String.serializer(), NexoBackupDocument.FORMAT)
                    writer.value("schemaVersion", Int.serializer(), NexoBackupDocument.SCHEMA_VERSION)
                    writer.value("exportedAt", Long.serializer(), System.currentTimeMillis())
                    writer.value("includedContents", kotlinx.serialization.builtins.SetSerializer(NexoBackupContent.serializer()), contents)
                    writer.value("providers", ListSerializer(NexoBackupProvider.serializer()), providers)
                    if (approvalEvidence != null) writer.value("approvalPreferences", ApprovalPreferenceBackup.serializer(), approvalEvidence)
                    writer.value("catalogRevision", Int.serializer(), catalogRevision)
                    writer.value("selectedProviderId", String.serializer().nullable, settings.selectedProviderId.takeIf { NexoBackupContent.MODELS in contents })
                    writer.value("selectedModelId", String.serializer().nullable, settings.selectedModelId.takeIf { NexoBackupContent.MODELS in contents })
                    writer.value("modelRoles", ModelRoleSettings.serializer().nullable, modelRoles)
                    writer.value("conversationState", ConversationStateEntity.serializer().nullable, if (NexoBackupContent.CHATS in contents) dao.state() else null)
                    writer.value("memoryMd", String.serializer(), memory)
                    writer.value("memoryScopes", ListSerializer(NexoBackupMemoryScope.serializer()), memoryScopes)
                    writer.value("memoryEntries", ListSerializer(MemoryEntry.serializer()), if (NexoBackupContent.MEMORY in contents) LearningDatabase.get(appContext).memoryDao().entries() else emptyList())
                    val boundAvatars = linkedMapOf<String, String?>()
                    val storyKeys = linkedSetOf<String>()
                    var conversationCount = 0
                    var messageCount = 0
                    if (NexoBackupContent.CHATS in contents) {
                    phase = "export_conversations"
                    writer.beginArray(NexoBackupJsonStreams.CONVERSATIONS)
                    exportRows({ dao.conversationEntityRowsPage(EXPORT_PAGE_SIZE, it) }) { raw ->
                        val row = dao.restoreConversation(raw)
                        writer.record(ConversationEntity.serializer(), row)
                        CharacterBackupTransfer.avatarReference(row)?.let { (id, avatar) ->
                            storyKeys += CharacterMemoryRepository.storyKey(row.id)
                            if (id !in boundAvatars) boundAvatars[id] = avatar
                        }
                        conversationCount++
                        records++
                        reportProgress()
                    }
                    writer.endArray()
                    reportProgress(force = true)
                    phase = "export_messages"
                    writer.beginArray(NexoBackupJsonStreams.MESSAGES)
                    exportRows({ dao.allMessageRowsPage(EXPORT_PAGE_SIZE, it) }) { raw ->
                        writer.record(ConversationMessageEntity.serializer(), dao.restoreMessage(raw))
                        messageCount++
                        records++
                        reportProgress()
                    }
                    writer.endArray()
                    reportProgress(force = true)
                    phase = "export_checkpoints"
                    writer.beginArray(NexoBackupJsonStreams.CHECKPOINTS)
                    exportRows({ dao.contextCheckpointRowsPage(EXPORT_PAGE_SIZE, it) }) { raw ->
                        writer.record(ConversationContextCheckpointEntity.serializer(), dao.restoreCheckpoint(raw))
                        records++
                        reportProgress()
                    }
                    writer.endArray()
                    phase = "export_roleplay"
                    writer.beginArray(NexoBackupJsonStreams.BRANCHES)
                    exportRows({ dao.branchesPage(EXPORT_PAGE_SIZE, it) }) {
                        writer.record(ConversationBranchEntity.serializer(), it)
                        records++
                        reportProgress()
                    }
                    writer.endArray()
                    writer.beginArray(NexoBackupJsonStreams.ORIGINS)
                    exportRows({ dao.messageOriginsPage(EXPORT_PAGE_SIZE, it) }) {
                        writer.record(ConversationMessageOriginEntity.serializer(), it)
                        records++
                        reportProgress()
                    }
                    writer.endArray()
                    writer.beginArray(NexoBackupJsonStreams.SETUPS)
                    exportRows({ dao.branchSetupsPage(EXPORT_PAGE_SIZE, it) }) {
                        writer.record(ConversationBranchSetupEntity.serializer(), it)
                        records++
                        reportProgress()
                    }
                    writer.endArray()
                    }
                    val roleplay = if (NexoBackupContent.CHATS in contents) CharacterBackupTransfer.snapshot(appContext, boundAvatars, storyKeys) else null
                    writer.value("roleplay", CharacterBackupData.serializer().nullable, roleplay)
                    NexoBackupSummary(providers.size, providers.sumOf { it.models.size }, conversationCount,
                        messageCount, memory.toByteArray(Charsets.UTF_8).size + memoryScopes.sumOf { it.content.toByteArray(Charsets.UTF_8).size }, roleplay?.characters?.size ?: 0,
                        includedContents = contents)
                }
            }
            phase = "export_complete"
            reportProgress(force = true)
            summary
        } catch (failure: Throwable) {
            logFailure("export", phase, failure)
            throw failure
        }
    }

    suspend fun import(
        context: Context,
        input: InputStream,
        onCommitted: () -> Unit = {},
        forgetCredentials: (String) -> Unit = ProviderCredentialRepository::forget,
        onPhase: (String) -> Unit = {},
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        importMode: NexoBackupImportMode = NexoBackupImportMode.REPLACE,
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        val mergeMode = importMode == NexoBackupImportMode.MERGE
        var phase: String by kotlin.properties.Delegates.observable("stage_import") { _, _, value -> onPhase(value) }
        onPhase(phase)
        try {
            val appContext = context.applicationContext
            NexoBackupJsonStreams.stage(appContext, input) { phase = it }.use { staged ->
                phase = "validate_import"
                val summary = NexoBackupValidation.validate(staged)
                val document = staged.header
                val restoreModels = NexoBackupContent.MODELS in document.includedContents
                val restoreChats = NexoBackupContent.CHATS in document.includedContents
                val restoreMemory = NexoBackupContent.MEMORY in document.includedContents
                val database = NexoDatabase.get(appContext)
                val providerSeeds = if (restoreModels) document.providers.map {
                    ProviderWithModelsSeed(it.provider.forDatabaseRestore(providerKeyCipher), it.models)
                } else emptyList()
                val memoryDatabase = if (restoreMemory) LearningDatabase.get(appContext) else null
                val previousMemory = if (restoreMemory) AgentMemoryRepository.snapshot().content else null
                val previousEntries = memoryDatabase?.memoryDao()?.entries().orEmpty()
                val previousMemoryJobs = memoryDatabase?.memoryDao()?.jobs().orEmpty()
                val previousMemoryScopes = if (restoreMemory) AgentMemoryRepository.listScopes().associate { scope ->
                    scope.key to (scope to AgentMemoryRepository.snapshot(scope).content)
                } else emptyMap()
                val previousRoleMemories = if (restoreChats) document.roleplay?.assets.orEmpty().associate {
                    it.characterId to CharacterMemoryRepository.snapshot(appContext, it.characterId).content
                } else emptyMap()
                phase = "restore_assets"
                val avatarPaths = document.roleplay?.let { CharacterBackupTransfer.restoreAssets(appContext, it) }.orEmpty()
                val cancellation = currentCoroutineContext()
                val oauthProviders = mutableListOf<ProviderEntity>()
                val credentialIds = linkedSetOf<String>()
                if (!mergeMode) {
                    oauthProviders += document.providers.map { it.provider }
                        .filter { ProviderAuthModes.isOAuth(it.authMode) }
                    credentialIds += document.providers.map { it.provider.id }
                }
                // 显式检查原任务取消，使 Room 提交到凭据清理之间不留下被取消打断的空隙。
                withContext(NonCancellable) {
                    var memoryWriteStarted = false
                    var roleMemoryWriteStarted = false
                    try {
                        database.withTransaction {
                            cancellation.ensureActive()
                            phase = "restore_providers"
                            if (restoreModels) {
                                if (mergeMode) {
                                    mergeProviders(
                                        database = database,
                                        backupProviders = document.providers,
                                        providerKeyCipher = providerKeyCipher,
                                        importedOAuthProviders = oauthProviders,
                                        importedCredentialIds = credentialIds,
                                    )
                                } else {
                                    credentialIds += database.providerDao().providers().map { it.provider.id }
                                    database.providerDao().replaceAll(providerSeeds)
                                }
                            }
                            val dao = database.conversationDao()
                            if (restoreChats) {
                                if (mergeMode) {
                                    mergeConversationsAndRoleplay(
                                        database = database,
                                        staged = staged,
                                        document = document,
                                        avatarPaths = avatarPaths,
                                        cancellation = cancellation,
                                        onPhase = { phase = it },
                                    )
                                } else {
                                    phase = "clear_conversations"
                                    dao.deleteMessages()
                                    dao.deleteContextCheckpoints()
                                    dao.deleteConversations()
                                    dao.deleteState()
                                    phase = "restore_conversations"
                                    staged.conversations { row ->
                                        cancellation.ensureActive()
                                        dao.insertConversations(listOf(CharacterBackupTransfer.remapConversation(row, avatarPaths)))
                                    }
                                    phase = "restore_messages"
                                    staged.messages {
                                        cancellation.ensureActive()
                                        dao.insertMessages(listOf(it))
                                    }
                                    phase = "restore_checkpoints"
                                    staged.checkpoints {
                                        cancellation.ensureActive()
                                        dao.insertContextCheckpoints(listOf(it))
                                    }
                                    document.conversationState?.let { dao.insertState(it) }
                                    phase = "restore_branches"
                                    staged.branches { cancellation.ensureActive(); dao.insertBranch(it) }
                                    staged.origins { cancellation.ensureActive(); dao.insertMessageOrigin(it) }
                                    staged.setups {
                                        cancellation.ensureActive()
                                        // 换代次以免复用目标设备旧回执；已经放弃的继承不能因导入重新启用。
                                        val abandoned = it.completionMode == "current_settings"
                                        dao.insertBranchSetup(it.copy(setupId = java.util.UUID.randomUUID().toString(),
                                            completedAt = it.completedAt.takeIf { abandoned },
                                            completionMode = it.completionMode.takeIf { abandoned }, errorCode = null))
                                    }
                                    phase = "restore_roleplay"
                                    document.roleplay?.let { roleplay ->
                                        database.characterDao().replaceAll(
                                            roleplay.characters.map { it.copy(avatarPath = avatarPaths[it.id]) }, roleplay.persona,
                                        )
                                    }
                                }
                            }
                            phase = "restore_memory"
                            cancellation.ensureActive()
                            if (restoreMemory) {
                                memoryWriteStarted = true
                                if (mergeMode) {
                                    val mergedGlobal = mergeBackupMarkdownMemory(previousMemory.orEmpty(), document.memoryMd)
                                    if (mergedGlobal != previousMemory.orEmpty()) {
                                        AgentMemoryRepository.replaceAll(mergedGlobal)
                                    }
                                    document.memoryScopes.forEach { scoped ->
                                        val scope = AgentMemoryScope.fromPath(scoped.type, scoped.id)
                                            ?: throw NexoBackupException("备份中的记忆作用域无效")
                                        val currentScopeContent = previousMemoryScopes[scope.key]?.second.orEmpty()
                                        val mergedScope = mergeBackupMarkdownMemory(currentScopeContent, scoped.content)
                                        if (mergedScope != currentScopeContent) {
                                            AgentMemoryRepository.replaceAll(scope, mergedScope)
                                        }
                                    }
                                    val existingEntryIds = previousEntries.mapTo(hashSetOf()) { it.id }
                                    checkNotNull(memoryDatabase).withTransaction {
                                        document.memoryEntries.forEach { entry ->
                                            if (entry.id !in existingEntryIds) {
                                                memoryDatabase.memoryDao().insert(entry)
                                            }
                                        }
                                    }
                                } else {
                                    AgentMemoryRepository.replaceAll(document.memoryMd)
                                    AgentMemoryRepository.clearScopedScopes()
                                    document.memoryScopes.forEach { scoped ->
                                        val scope = AgentMemoryScope.fromPath(scoped.type, scoped.id)
                                            ?: throw NexoBackupException("备份中的记忆作用域无效")
                                        AgentMemoryRepository.replaceAll(scope, scoped.content)
                                    }
                                    checkNotNull(memoryDatabase).withTransaction {
                                        memoryDatabase.memoryDao().clearEntries()
                                        memoryDatabase.memoryDao().clearJobs()
                                        document.memoryEntries.forEach { memoryDatabase.memoryDao().insert(it) }
                                    }
                                }
                            }
                            if (restoreChats) document.roleplay?.let {
                                roleMemoryWriteStarted = true
                                if (mergeMode) {
                                    CharacterBackupTransfer.mergeMemories(appContext, it)
                                } else {
                                    CharacterBackupTransfer.restoreMemories(appContext, it)
                                }
                            }
                            cancellation.ensureActive()
                        }
                    } catch (failure: Throwable) {
                        if (memoryWriteStarted) {
                            try { checkNotNull(memoryDatabase).withTransaction {
                                memoryDatabase.memoryDao().clearEntries()
                                memoryDatabase.memoryDao().clearJobs()
                                previousEntries.forEach { memoryDatabase.memoryDao().insert(it) }
                                previousMemoryJobs.forEach { memoryDatabase.memoryDao().insertJob(it) }
                            } } catch (restoreFailure: Throwable) { failure.addSuppressed(restoreFailure) }
                            try { AgentMemoryRepository.replaceAll(checkNotNull(previousMemory)) } catch (restoreFailure: Throwable) {
                                failure.addSuppressed(restoreFailure)
                            }
                            try { AgentMemoryRepository.clearScopedScopes() } catch (restoreFailure: Throwable) { failure.addSuppressed(restoreFailure) }
                            previousMemoryScopes.values.forEach { (scope, content) ->
                                try { AgentMemoryRepository.replaceAll(scope, content) } catch (restoreFailure: Throwable) {
                                    failure.addSuppressed(restoreFailure)
                                }
                            }
                        }
                        if (roleMemoryWriteStarted) {
                            previousRoleMemories.forEach { (id, content) ->
                                try { CharacterMemoryRepository.replaceAll(appContext, id, content) } catch (restoreFailure: Throwable) {
                                    failure.addSuppressed(restoreFailure)
                                }
                            }
                        }
                        CharacterBackupTransfer.discardAssets(avatarPaths, failure)
                        throw failure
                    }
                    onCommitted()
                    // 覆盖恢复时清理旧会话草稿与待续请求；合并导入保留当前设备未发送的本地草稿。
                    if (restoreChats && !mergeMode) {
                        NexoBackupFileTree.delete(java.io.File(appContext.noBackupFilesDir, "mcp-continuations"))
                        try {
                            phase = "clear_local_drafts"
                            // Logical JSON does not contain UI drafts. Never attach old local input to
                            // an imported identity; complete private archives restore their own prefs.
                            ConversationDraftRepository.get(appContext).clearAll().await()
                            ConversationAttachmentDrafts.get(appContext).clearAll().await()
                        } catch (failure: Exception) {
                            throw IllegalStateException("数据已导入，但本地草稿清理未完成，请重启后检查草稿。", failure)
                        }
                    }
                    try {
                        phase = "clear_provider_credentials"
                        if (restoreModels && credentialIds.isNotEmpty()) credentialIds.forEach(forgetCredentials)
                        phase = "activate_provider_connections"
                        if (oauthProviders.isNotEmpty()) {
                            database.withTransaction {
                                oauthProviders.forEach { provider ->
                                    check(database.providerDao().activateRestoredOAuthProvider(
                                        provider.id, provider.authMode, provider.isEnabled,
                                    ) == 1)
                                }
                            }
                        }
                    } catch (failure: Exception) {
                        throw IllegalStateException(
                            "数据已导入，但订阅登录清理未完成。订阅连接保持停用，请重新选择登录方式并登录。",
                            failure,
                        )
                    }
                    try {
                        phase = "restore_settings"
                        if (restoreModels) {
                            if (mergeMode) {
                                val currentSettings = SettingsDataStore.settings()
                                if (currentSettings.selectedProviderId.isNullOrBlank() || currentSettings.selectedModelId.isNullOrBlank()) {
                                    SettingsDataStore.setSelection(document.selectedProviderId, document.selectedModelId)
                                }
                                ProviderRepository.ensureBuiltInsMerged()
                                ProviderRepository.repairSelection()
                            } else {
                                SettingsDataStore.setSelection(document.selectedProviderId, document.selectedModelId)
                                SettingsDataStore.setOfficialModelCatalogRevision(document.catalogRevision)
                                document.modelRoles?.let { SettingsDataStore.setModelRoleSettings(it.normalized()) }
                                ProviderRepository.ensureBuiltInsMerged()
                                ProviderRepository.repairSelection()
                            }
                        }
                    } catch (failure: Exception) {
                        throw IllegalStateException("数据已导入，但默认模型设置未完全恢复，请重新选择服务商和模型。", failure)
                    }
                }
                summary
            }
        } catch (failure: Throwable) {
            logFailure("import", phase, failure)
            throw failure
        }
    }

    private suspend fun mergeProviders(
        database: NexoDatabase,
        backupProviders: List<NexoBackupProvider>,
        providerKeyCipher: ProviderApiKeyCipher,
        importedOAuthProviders: MutableList<ProviderEntity>,
        importedCredentialIds: MutableSet<String>,
    ) {
        val providerDao = database.providerDao()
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

    private suspend fun mergeConversationsAndRoleplay(
        database: NexoDatabase,
        staged: NexoBackupJsonStreams.StagedDocument,
        document: NexoBackupDocument,
        avatarPaths: Map<String, String>,
        cancellation: kotlin.coroutines.CoroutineContext,
        onPhase: (String) -> Unit,
    ) {
        val dao = database.conversationDao()
        val existingConversationIds = dao.conversationIdentities().mapTo(hashSetOf()) { it.id }
        val existingMessageIds = dao.allMessageIds().toHashSet()
        val importedConversationIds = hashSetOf<String>()
        val remappedMessageIds = hashMapOf<String, String>()

        onPhase("restore_conversations")
        staged.conversations { row ->
            cancellation.ensureActive()
            if (row.id !in existingConversationIds) {
                dao.insertConversations(listOf(CharacterBackupTransfer.remapConversation(row, avatarPaths)))
                importedConversationIds += row.id
                existingConversationIds += row.id
            }
        }
        onPhase("restore_messages")
        staged.messages { msg ->
            cancellation.ensureActive()
            if (msg.conversationId in importedConversationIds) {
                val safeId = if (existingMessageIds.add(msg.id)) {
                    msg.id
                } else {
                    var candidate = java.util.UUID.randomUUID().toString()
                    while (!existingMessageIds.add(candidate)) {
                        candidate = java.util.UUID.randomUUID().toString()
                    }
                    remappedMessageIds[msg.id] = candidate
                    candidate
                }
                dao.insertMessages(listOf(if (safeId == msg.id) msg else msg.copy(id = safeId)))
            }
        }
        onPhase("restore_checkpoints")
        staged.checkpoints { checkpoint ->
            cancellation.ensureActive()
            if (checkpoint.conversationId in importedConversationIds) {
                dao.insertContextCheckpoints(listOf(checkpoint))
            }
        }
        if (dao.state() == null) {
            document.conversationState?.takeIf {
                it.selectedConversationId.isBlank() || it.selectedConversationId in existingConversationIds
            }?.let { dao.insertState(it) }
        }
        onPhase("restore_branches")
        staged.branches { branch ->
            cancellation.ensureActive()
            if (branch.conversationId in importedConversationIds) {
                dao.insertBranch(branch)
            }
        }
        staged.origins { origin ->
            cancellation.ensureActive()
            if (origin.conversationId in importedConversationIds) {
                val mappedMessageId = remappedMessageIds[origin.messageId] ?: origin.messageId
                dao.insertMessageOrigin(if (mappedMessageId == origin.messageId) origin else origin.copy(messageId = mappedMessageId))
            }
        }
        staged.setups { setup ->
            cancellation.ensureActive()
            if (setup.conversationId in importedConversationIds) {
                val abandoned = setup.completionMode == "current_settings"
                dao.insertBranchSetup(
                    setup.copy(
                        setupId = java.util.UUID.randomUUID().toString(),
                        completedAt = setup.completedAt.takeIf { abandoned },
                        completionMode = setup.completionMode.takeIf { abandoned },
                        errorCode = null,
                    ),
                )
            }
        }
        onPhase("restore_roleplay")
        document.roleplay?.let { roleplay ->
            val characterDao = database.characterDao()
            val existingCharIds = characterDao.characterRows().mapTo(hashSetOf()) { it.id }
            roleplay.characters.forEach { character ->
                if (character.id !in existingCharIds) {
                    characterDao.upsertCharacter(character.copy(avatarPath = avatarPaths[character.id]))
                    existingCharIds += character.id
                }
            }
            if (characterDao.personaRow() == null) {
                roleplay.persona?.let { characterDao.upsertPersona(it) }
            }
        }
    }

    suspend fun inspect(context: Context, input: InputStream): NexoBackupSummary = withContext(Dispatchers.IO) {
        NexoBackupJsonStreams.stage(context.applicationContext, input).use { NexoBackupValidation.validate(it) }
    }

    private suspend fun <T> exportRows(load: suspend (Int) -> List<T>, write: suspend (T) -> Unit) {
        var offset = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = load(offset)
            for (row in page) {
                currentCoroutineContext().ensureActive()
                write(row)
            }
            if (page.size < EXPORT_PAGE_SIZE) return
            offset += page.size
        }
    }

    private fun ProviderEntity.forDatabaseRestore(cipher: ProviderApiKeyCipher): ProviderEntity =
        if (ProviderAuthModes.isOAuth(authMode)) {
            // 即使提交后进程中断，导入的相同 ID 也不能接上设备中尚未清除的旧授权。
            copy(authMode = ProviderAuthModes.API_KEY, apiKey = "", apiKeyCiphertext = "", isEnabled = false)
        } else copy(
            apiKey = "",
            apiKeyCiphertext = if (authMode == ProviderAuthModes.API_KEY) cipher.encrypt(id, apiKey) else "",
        )

    private fun logFailure(operation: String, phase: String, failure: Throwable) {
        if (failure is CancellationException) return
        AndroidAgentLogger.error("Agent backup failed: operation=$operation phase=$phase " +
            "type=${failure.safeLogType()}\n${failure.safeStackTrace()}")
    }
}
