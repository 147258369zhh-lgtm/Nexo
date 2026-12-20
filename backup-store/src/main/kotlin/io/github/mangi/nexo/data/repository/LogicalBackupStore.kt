package io.github.mangi.nexo.data.repository

import android.content.Context
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.memory.MemoryAutomationDao
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.safeStackTrace
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.db.CharacterDao
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ProviderDao
import io.github.mangi.nexo.data.db.ProviderEntity
import io.github.mangi.nexo.data.db.ProviderWithModelsSeed
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

interface BackupMemoryFiles {
    fun read(scope: AgentMemoryScope): String
    fun write(scope: AgentMemoryScope, content: String)
    fun listScopes(): List<AgentMemoryScope>
    fun clearScopedScopes()
}

abstract class LogicalBackupStore<DB : RoomDatabase>(
    internal val databaseFor: (Context) -> DB,
    internal val providerDao: (DB) -> ProviderDao,
    internal val conversationDao: (DB) -> ConversationDao,
    private val characterDao: (DB) -> CharacterDao,
    internal val memoryDao: (DB) -> MemoryAutomationDao,
    internal val preferences: SettingsStorage,
    internal val characters: CharacterBackupStore<DB>,
    internal val initializeCharacters: (Context) -> Unit,
    internal val memoryFiles: BackupMemoryFiles,
    internal val exportEvidence: (Context) -> ApprovalPreferenceBackup,
    private val forgetProviderCredentials: (String) -> Unit,
    private val providers: () -> ProviderStore<*>,
) {
    private suspend fun stageDocument(context: Context, input: InputStream, onPhase: (String) -> Unit = {}) =
        NexoBackupJsonStreams.stage(
            context, input, NexoBackupDocument.serializer(),
            attachProviders = { document, providers -> document.copy(providers = providers) },
            onPhase = onPhase,
        )

    suspend fun export(context: Context, output: OutputStream,
        contents: Set<NexoBackupContent> = NexoBackupContent.entries.toSet(),
        includeApprovalEvidence: Boolean = false,
        includeProviderApiKeys: Boolean = false,
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        onProgress: (NexoBackupProgress) -> Unit = {},
    ): NexoBackupSummary = exportLogicalBackup(
        context, output, contents, includeApprovalEvidence, includeProviderApiKeys, providerKeyCipher, onProgress,
    )

    suspend fun import(
        context: Context,
        input: InputStream,
        onCommitted: () -> Unit = {},
        forgetCredentials: (String) -> Unit = forgetProviderCredentials,
        onPhase: (String) -> Unit = {},
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
        importMode: NexoBackupImportMode = NexoBackupImportMode.REPLACE,
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        val mergeMode = importMode == NexoBackupImportMode.MERGE
        var phase: String by kotlin.properties.Delegates.observable("stage_import") { _, _, value -> onPhase(value) }
        onPhase(phase)
        try {
            val appContext = context.applicationContext
            stageDocument(appContext, input) { phase = it }.use { staged ->
                phase = "validate_import"
                val summary = NexoBackupValidation.validate(staged, characters, CharacterMemoryRepository)
                val document = staged.header
                val restoreModels = NexoBackupContent.MODELS in document.includedContents
                val restoreChats = NexoBackupContent.CHATS in document.includedContents
                val restoreMemory = NexoBackupContent.MEMORY in document.includedContents
                val database = databaseFor(appContext)
                val providerSeeds = if (restoreModels) document.providers.map {
                    ProviderWithModelsSeed(it.provider.forDatabaseRestore(providerKeyCipher), it.models)
                } else emptyList()
                val memoryDatabase = if (restoreMemory) databaseFor(appContext) else null
                val previousMemory = if (restoreMemory) memoryFiles.read(AgentMemoryScope.GLOBAL) else null
                val previousEntries = memoryDatabase?.let(memoryDao)?.entries().orEmpty()
                val previousMemoryJobs = memoryDatabase?.let(memoryDao)?.jobs().orEmpty()
                val previousMemoryScopes = if (restoreMemory) memoryFiles.listScopes().associate { scope ->
                    scope.key to (scope to memoryFiles.read(scope))
                } else emptyMap()
                val previousRoleMemories = if (restoreChats) document.roleplay?.assets.orEmpty().associate {
                    it.characterId to CharacterMemoryRepository.snapshot(appContext, it.characterId).content
                } else emptyMap()
                phase = "restore_assets"
                val avatarPaths = document.roleplay?.let { characters.restoreAssets(appContext, it) }.orEmpty()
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
                                        providerDao = providerDao(database),
                                        backupProviders = document.providers,
                                        providerKeyCipher = providerKeyCipher,
                                        importedOAuthProviders = oauthProviders,
                                        importedCredentialIds = credentialIds,
                                    )
                                } else {
                                    credentialIds += providerDao(database).providers().map { it.provider.id }
                                    providerDao(database).replaceAll(providerSeeds)
                                }
                            }
                            val dao = conversationDao(database)
                            if (restoreChats) {
                                if (mergeMode) {
                                    mergeConversationsAndRoleplay(
                                        dao = dao,
                                        openCharacterDao = { characterDao(database) },
                                        characters = characters,
                                        staged = staged,
                                        document = document,
                                        avatarPaths = avatarPaths,
                                        cancellation = cancellation,
                                        onPhase = { phase = it },
                                    )
                                } else {
                                    replaceConversationsAndRoleplay(
                                        dao = dao,
                                        openCharacterDao = { characterDao(database) },
                                        characters = characters,
                                        staged = staged,
                                        document = document,
                                        avatarPaths = avatarPaths,
                                        cancellation = cancellation,
                                        onPhase = { phase = it },
                                    )
                                }
                            }
                            phase = "restore_memory"
                            cancellation.ensureActive()
                            if (restoreMemory) {
                                memoryWriteStarted = true
                                if (mergeMode) {
                                    val mergedGlobal = mergeBackupMarkdownMemory(previousMemory.orEmpty(), document.memoryMd)
                                    if (mergedGlobal != previousMemory.orEmpty()) {
                                        memoryFiles.write(AgentMemoryScope.GLOBAL, mergedGlobal)
                                    }
                                    document.memoryScopes.forEach { scoped ->
                                        val scope = AgentMemoryScope.fromPath(scoped.type, scoped.id)
                                            ?: throw NexoBackupException("备份中的记忆作用域无效")
                                        val currentScopeContent = previousMemoryScopes[scope.key]?.second.orEmpty()
                                        val mergedScope = mergeBackupMarkdownMemory(currentScopeContent, scoped.content)
                                        if (mergedScope != currentScopeContent) {
                                            memoryFiles.write(scope, mergedScope)
                                        }
                                    }
                                    val existingEntryIds = previousEntries.mapTo(hashSetOf()) { it.id }
                                    checkNotNull(memoryDatabase).withTransaction {
                                        document.memoryEntries.forEach { entry ->
                                            if (entry.id !in existingEntryIds) {
                                                memoryDao(memoryDatabase).insert(entry)
                                            }
                                        }
                                    }
                                } else {
                                    memoryFiles.write(AgentMemoryScope.GLOBAL, document.memoryMd)
                                    memoryFiles.clearScopedScopes()
                                    document.memoryScopes.forEach { scoped ->
                                        val scope = AgentMemoryScope.fromPath(scoped.type, scoped.id)
                                            ?: throw NexoBackupException("备份中的记忆作用域无效")
                                        memoryFiles.write(scope, scoped.content)
                                    }
                                    checkNotNull(memoryDatabase).withTransaction {
                                        memoryDao(memoryDatabase).clearEntries()
                                        memoryDao(memoryDatabase).clearJobs()
                                        document.memoryEntries.forEach { memoryDao(memoryDatabase).insert(it) }
                                    }
                                }
                            }
                            if (restoreChats) document.roleplay?.let {
                                roleMemoryWriteStarted = true
                                if (mergeMode) {
                                    characters.mergeMemories(appContext, it)
                                } else {
                                    characters.restoreMemories(appContext, it)
                                }
                            }
                            cancellation.ensureActive()
                        }
                    } catch (failure: Throwable) {
                        if (memoryWriteStarted) {
                            try { checkNotNull(memoryDatabase).withTransaction {
                                memoryDao(memoryDatabase).clearEntries()
                                memoryDao(memoryDatabase).clearJobs()
                                previousEntries.forEach { memoryDao(memoryDatabase).insert(it) }
                                previousMemoryJobs.forEach { memoryDao(memoryDatabase).insertJob(it) }
                            } } catch (restoreFailure: Throwable) { failure.addSuppressed(restoreFailure) }
                            try { memoryFiles.write(AgentMemoryScope.GLOBAL, checkNotNull(previousMemory)) } catch (restoreFailure: Throwable) {
                                failure.addSuppressed(restoreFailure)
                            }
                            try { memoryFiles.clearScopedScopes() } catch (restoreFailure: Throwable) { failure.addSuppressed(restoreFailure) }
                            previousMemoryScopes.values.forEach { (scope, content) ->
                                try { memoryFiles.write(scope, content) } catch (restoreFailure: Throwable) {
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
                        characters.discardAssets(avatarPaths, failure)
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
                                    check(providerDao(database).activateRestoredOAuthProvider(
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
                                val currentSettings = preferences.settings()
                                if (currentSettings.selectedProviderId.isNullOrBlank() || currentSettings.selectedModelId.isNullOrBlank()) {
                                    preferences.setSelection(document.selectedProviderId, document.selectedModelId)
                                }
                                providers().ensureBuiltInsMerged()
                                providers().repairSelection()
                            } else {
                                preferences.setSelection(document.selectedProviderId, document.selectedModelId)
                                preferences.setOfficialModelCatalogRevision(document.catalogRevision)
                                document.modelRoles?.let { preferences.setModelRoleSettings(it.normalized()) }
                                providers().ensureBuiltInsMerged()
                                providers().repairSelection()
                            }
                        }
                    } catch (failure: Exception) {
                        throw IllegalStateException("数据已导入，但默认模型设置未完全恢复，请重新选择服务商和模型。", failure)
                    }
                }
                summary
            }
        } catch (failure: Throwable) {
            logLogicalBackupFailure("import", phase, failure)
            throw failure
        }
    }

    suspend fun inspect(context: Context, input: InputStream): NexoBackupSummary = withContext(Dispatchers.IO) {
        stageDocument(context.applicationContext, input).use { NexoBackupValidation.validate(it, characters, CharacterMemoryRepository) }
    }
}

internal fun logLogicalBackupFailure(operation: String, phase: String, failure: Throwable) {
    if (failure is CancellationException) return
    AndroidAgentLogger.error("Agent backup failed: operation=$operation phase=$phase " +
        "type=${failure.safeLogType()}\n${failure.safeStackTrace()}")
}
