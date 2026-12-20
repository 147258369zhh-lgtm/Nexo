package io.github.mangi.nexo.data.repository

import android.content.Context
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.data.db.ConversationBranchSetupEntity
import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.ConversationMessageOriginEntity
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

private const val EXPORT_PAGE_SIZE = 64

internal suspend fun <DB : RoomDatabase> LogicalBackupStore<DB>.exportLogicalBackup(context: Context, output: OutputStream,
    contents: Set<NexoBackupContent>,
    includeApprovalEvidence: Boolean,
    includeProviderApiKeys: Boolean,
    providerKeyCipher: ProviderApiKeyCipher,
    onProgress: (NexoBackupProgress) -> Unit,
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
        initializeCharacters(appContext)
        val database = databaseFor(appContext)
        val settings = preferences.settings()
        val modelRoles = if (NexoBackupContent.MODELS in contents) preferences.modelRoleSettings() else null
        val catalogRevision = preferences.officialModelCatalogRevision()
        val approvalEvidence = if (includeApprovalEvidence) exportEvidence(appContext) else null
        val summary = NexoBackupJsonStreams.export(
            appContext, output, onPhase = { phase = it }, stageOnDisk = !includeProviderApiKeys,
        ) { writer ->
            database.withTransaction {
                val dao = conversationDao(database)
                val providers = if (NexoBackupContent.MODELS in contents) providerDao(database).providers().map {
                    val provider = it.provider
                    val key = if (includeProviderApiKeys && provider.authMode == ProviderAuthModes.API_KEY) {
                        providerKeyCipher.decrypt(provider.id, provider.apiKeyCiphertext)
                    } else ""
                    NexoBackupProvider(provider.copy(apiKey = key, apiKeyCiphertext = ""), it.models)
                } else emptyList()
                records += providers.size + providers.sumOf { it.models.size }
                reportProgress(force = true)
                val memory = if (NexoBackupContent.MEMORY in contents) memoryFiles.read(AgentMemoryScope.GLOBAL) else ""
                val memoryScopes = if (NexoBackupContent.MEMORY in contents) memoryFiles.listScopes().mapNotNull { scope ->
                    if (scope.type == AgentMemoryScopeType.GLOBAL) return@mapNotNull null
                    NexoBackupMemoryScope(scope.type.path, scope.id.orEmpty(), memoryFiles.read(scope))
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
                writer.value("memoryEntries", ListSerializer(MemoryEntry.serializer()), if (NexoBackupContent.MEMORY in contents) memoryDao(databaseFor(appContext)).entries() else emptyList())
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
                        characters.avatarReference(row)?.let { (id, avatar) ->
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
                val roleplay = if (NexoBackupContent.CHATS in contents) characters.snapshot(appContext, boundAvatars, storyKeys) else null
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
        logLogicalBackupFailure("export", phase, failure)
        throw failure
    }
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
