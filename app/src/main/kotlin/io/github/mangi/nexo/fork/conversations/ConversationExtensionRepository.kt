package io.github.mangi.nexo.fork.conversations

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.data.db.NexoDatabase
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

internal object ConversationExtensionRepository {
    fun observeArchiveSettings(context: Context): Flow<ConversationArchiveSettings> =
        ConversationExtensionDatabase.get(context).conversationExtensionDao().archiveSettingsFlow()
            .map { it?.toModel() ?: ConversationArchiveSettings() }.distinctUntilChanged()
    suspend fun recordMessageActivity(context: Context, conversationId: String, now: Long) {
        ensureConversations(context, listOf(conversationId), defaultLastActiveAt = now)
        ConversationExtensionDatabase.get(context).conversationExtensionDao().touchMessageActivity(conversationId, now)
    }

    suspend fun initializeBranch(
        context: Context, setup: io.github.mangi.nexo.data.db.ConversationBranchSetupEntity, useCurrent: Boolean,
    ) {
        val db = ConversationExtensionDatabase.get(context)
        db.withTransaction {
            val dao = db.conversationExtensionDao()
            if (dao.hasBranchSetupReceipt(setup.setupId, io.github.mangi.nexo.data.db.BranchSetupReceiptEntity.SCOPE_EXTENSION)) return@withTransaction
            if (!useCurrent) {
                check(setup.folderId == null || dao.folder(setup.folderId) != null) { "FOLDER_UNAVAILABLE" }
                val current = dao.extension(setup.conversationId) ?: ConversationExtensionEntity(
                    conversationId = setup.conversationId, lastActiveAt = setup.createdAt,
                    createdAt = setup.createdAt, updatedAt = setup.createdAt)
                dao.upsertExtension(current.copy(folderId = setup.folderId,
                    folderSortOrder = setup.folderId?.let { dao.maxFolderConversationSortOrder(it) + 1 } ?: 0,
                    contextWindowOverride = setup.contextWindow))
            }
            dao.insertBranchSetupReceipt(
                io.github.mangi.nexo.data.db.BranchSetupReceiptEntity(
                    setupId = setup.setupId,
                    scope = io.github.mangi.nexo.data.db.BranchSetupReceiptEntity.SCOPE_EXTENSION,
                    conversationId = setup.conversationId,
                    createdAt = setup.createdAt,
                ),
            )
        }
    }

    fun snapshot(context: Context): Flow<ConversationExtensionSnapshot> {
        val dao = ConversationExtensionDatabase.get(context).conversationExtensionDao()
        return combine(
            dao.foldersFlow(),
            dao.extensionsFlow(),
            dao.archiveSettingsFlow(),
        ) { folders, extensions, settings ->
            ConversationExtensionSnapshot(
                folders = ConversationFolderOrdering.sortFolders(folders.map { it.toModel() }),
                conversations = extensions.associate { it.conversationId to it.toModel() },
                archiveSettings = settings?.toModel() ?: ConversationArchiveSettings(),
            )
        }.distinctUntilChanged()
    }

    suspend fun ensureConversations(
        context: Context,
        conversationIds: Collection<String>,
        defaultLastActiveAt: Long = System.currentTimeMillis(),
        lastActiveAt: (String) -> Long? = { null },
    ) {
        val ids = conversationIds.filter(String::isNotBlank).distinct()
        if (ids.isEmpty()) return
        ConversationExtensionDatabase.get(context).conversationExtensionDao().insertExtensions(
            ids.map { id ->
                ConversationExtensionEntity(
                    conversationId = id,
                    lastActiveAt = lastActiveAt(id)?.takeIf { it > 0L } ?: defaultLastActiveAt,
                    createdAt = defaultLastActiveAt,
                    updatedAt = defaultLastActiveAt,
                )
            },
        )
    }

    suspend fun touchConversation(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val dao = ConversationExtensionDatabase.get(context).conversationExtensionDao()
        if (dao.extension(conversationId)?.archivedAt != null) return
        dao.touchLastActive(conversationId, now)
    }

    suspend fun createFolder(
        context: Context,
        name: String,
        now: Long = System.currentTimeMillis(),
        parentId: String? = null,
    ): String {
        val normalized = folderName(name)
        val database = ConversationExtensionDatabase.get(context)
        return database.withTransaction {
            val dao = database.conversationExtensionDao()
            val folders = dao.folders()
            requireParent(folders, parentId)
            if (parentId != null && folderTree(folders).ancestors(parentId).size + 2 > MAX_CONVERSATION_FOLDER_DEPTH) {
                throw ConversationFolderException("DEPTH_LIMIT")
            }
            requireUniqueName(folders, normalized, parentId)
            val id = UUID.randomUUID().toString()
            dao.insertFolder(
                ConversationFolderEntity(
                    id = id,
                    name = normalized,
                    sortOrder = dao.maxFolderSortOrder() + 1,
                    createdAt = now,
                    updatedAt = now,
                    parentId = parentId,
                ),
            )
            id
        }
    }

    suspend fun renameFolder(
        context: Context,
        folder: ConversationFolder,
        name: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val normalized = folderName(name)
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            val current = dao.folder(folder.id) ?: throw ConversationFolderException("NOT_FOUND")
            requireUniqueName(dao.folders(), normalized, current.parentId, current.id)
            dao.updateFolderEntity(current.copy(name = normalized, updatedAt = now))
        }
    }

    suspend fun setFolderPinned(
        context: Context,
        folderId: String,
        pinned: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            val current = dao.folder(folderId) ?: throw ConversationFolderException("NOT_FOUND")
            val nextOrder = when {
                pinned && current.sortOrder >= 0L -> {
                    (dao.folders().filter { it.sortOrder < 0L }.minOfOrNull { it.sortOrder } ?: 0L) - 1L
                }
                !pinned && current.sortOrder < 0L -> dao.maxFolderSortOrder() + 1L
                else -> current.sortOrder
            }
            if (nextOrder != current.sortOrder) {
                dao.updateFolderEntity(current.copy(sortOrder = nextOrder, updatedAt = now))
            }
        }
    }

    suspend fun moveFolder(context: Context, folderId: String, parentId: String?, now: Long = System.currentTimeMillis()) {
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            val current = dao.folder(folderId) ?: throw ConversationFolderException("NOT_FOUND")
            val folders = dao.folders()
            requireParent(folders, parentId)
            val tree = folderTree(folders)
            if (parentId in tree.subtreeIds(folderId)) throw ConversationFolderException("CYCLE")
            if (!tree.canMove(folderId, parentId)) throw ConversationFolderException("DEPTH_LIMIT")
            requireUniqueName(folders, current.name, parentId, folderId)
            if (current.parentId != parentId) {
                dao.updateFolderEntity(current.copy(parentId = parentId, sortOrder = dao.maxFolderSortOrder() + 1, updatedAt = now))
            }
        }
    }

    suspend fun deleteFolder(
        context: Context,
        folderId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            val current = dao.folder(folderId) ?: throw ConversationFolderException("NOT_FOUND")
            val folders = dao.folders()
            requireParent(folders, current.parentId)
            val children = folders.filter { it.parentId == folderId }
            val remaining = folders.filterNot { it.id == folderId }
            children.forEach { requireUniqueName(remaining, it.name, current.parentId, it.id) }
            var order = dao.maxFolderSortOrder()
            var memberOrder = current.parentId?.let { dao.maxFolderConversationSortOrder(it) } ?: -1
            dao.deleteFolder(folderId)
            children.forEach { dao.updateFolderEntity(it.copy(parentId = current.parentId, sortOrder = ++order, updatedAt = now)) }
            dao.folderMembers(folderId).forEach {
                dao.updateFolder(it.conversationId, current.parentId, ++memberOrder, now)
            }
        }
    }

    suspend fun moveConversation(
        context: Context,
        conversationId: String,
        folderId: String?,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            requireParent(dao.folders(), folderId)
            val current = dao.extension(conversationId) ?: throw ConversationFolderException("CONVERSATION_NOT_FOUND")
            if (current.folderId == folderId) return@withTransaction
            val sortOrder = folderId?.let { dao.maxFolderConversationSortOrder(it) + 1 } ?: 0L
            dao.updateFolder(conversationId, folderId, sortOrder, now)
        }
    }

    private fun folderName(name: String): String = name.trim().also {
        if (it.isEmpty() || it.length > 80 || it.any { char -> char.isISOControl() || char == '/' || char == '\\' }) {
            throw ConversationFolderException("INVALID_NAME")
        }
    }

    private fun requireParent(folders: List<ConversationFolderEntity>, parentId: String?) {
        if (parentId != null && folders.none { it.id == parentId }) throw ConversationFolderException("NOT_FOUND")
    }

    private fun requireUniqueName(folders: List<ConversationFolderEntity>, name: String, parentId: String?, except: String? = null) {
        if (folders.any { it.id != except && it.parentId == parentId && it.name == name }) throw ConversationFolderException("DUPLICATE_NAME")
    }

    private fun folderTree(folders: List<ConversationFolderEntity>) = ConversationFolderTree(folders, { it.id }, { it.parentId })

    suspend fun archiveConversation(
        context: Context,
        conversationId: String,
        reason: String = MANUAL_ARCHIVE_REASON,
        isAutomatic: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            dao.markArchived(conversationId, now, reason, now)
            dao.insertArchiveEvent(
                ConversationArchiveEventEntity(
                    conversationId = conversationId,
                    type = "archived",
                    reason = reason,
                    isAutomatic = isAutomatic,
                    createdAt = now,
                ),
            )
        }
    }

    suspend fun restoreConversation(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            dao.markRestored(conversationId, now)
            dao.insertArchiveEvent(
                ConversationArchiveEventEntity(
                    conversationId = conversationId,
                    type = "restored",
                    reason = MANUAL_ARCHIVE_REASON,
                    isAutomatic = false,
                    createdAt = now,
                ),
            )
        }
    }

    suspend fun setAutoArchiveExempt(
        context: Context,
        conversationId: String,
        exempt: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .setArchiveExempt(conversationId, exempt, now)
    }

    suspend fun setKind(
        context: Context,
        conversationId: String,
        kind: String,
        now: Long = System.currentTimeMillis(),
    ) {
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .setKind(conversationId, kind, now)
    }

    fun observeContextWindowOverride(context: Context, conversationId: String): Flow<Int?> =
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .observeContextWindowOverride(conversationId)

    suspend fun contextWindowOverride(context: Context, conversationId: String): Int? =
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .extension(conversationId)?.contextWindowOverride

    suspend fun clearContextWindowOverrideIfPresent(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .setContextWindowOverride(conversationId, null, now)
    }

    suspend fun setContextWindowOverride(
        context: Context,
        conversationId: String,
        contextWindow: Int?,
        now: Long = System.currentTimeMillis(),
    ) {
        require(contextWindow == null || contextWindow in 1_024..16_000_000) {
            "CONTEXT_WINDOW_INVALID"
        }
        val updated = ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .setContextWindowOverride(conversationId, contextWindow, now)
        if (updated == 0) throw ConversationFolderException("CONVERSATION_NOT_FOUND")
    }

    suspend fun compactionBinding(context: Context, conversationId: String): io.github.mangi.nexo.data.model.ModelRoleBinding? =
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .extension(conversationId)
            ?.let { extension ->
                extension.compactionModelId?.let { modelId ->
                    io.github.mangi.nexo.data.model.ModelRoleBinding(
                        modelId = modelId,
                        providerId = extension.compactionProviderId,
                    )
                }
            }

    suspend fun setCompactionBinding(
        context: Context,
        conversationId: String,
        binding: io.github.mangi.nexo.data.model.ModelRoleBinding?,
        now: Long = System.currentTimeMillis(),
    ) {
        val updated = ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .setCompactionBinding(conversationId, binding?.modelId, binding?.providerId, now)
        if (updated == 0) throw ConversationFolderException("CONVERSATION_NOT_FOUND")
    }

    suspend fun archiveSettings(context: Context): ConversationArchiveSettings =
        ConversationExtensionDatabase.get(context).conversationExtensionDao()
            .archiveSettings()?.toModel() ?: ConversationArchiveSettings()

    suspend fun updateArchiveSettings(
        context: Context,
        transform: (ConversationArchiveSettings) -> ConversationArchiveSettings,
    ): ConversationArchiveSettings {
        val database = ConversationExtensionDatabase.get(context)
        return database.withTransaction {
            val dao = database.conversationExtensionDao()
            val next = transform(dao.archiveSettings()?.toModel() ?: ConversationArchiveSettings())
            dao.upsertArchiveSettings(next.toEntity())
            next
        }
    }

    suspend fun archiveEligibleConversations(
        context: Context,
        eligibility: (String) -> ConversationArchiveEligibility,
        now: Long = System.currentTimeMillis(),
    ): List<String> {
        val database = ConversationExtensionDatabase.get(context)
        val settings = database.conversationExtensionDao().archiveSettings()?.toModel()
            ?: ConversationArchiveSettings()
        val shortSettings = ShortConversationArchiveSettingsStore.read(context)
        val eligible = ConversationArchivePolicy.eligibleConversationIds(
            extensions = database.conversationExtensionDao().extensions().map { it.toModel() },
            settings = settings,
            nowMillis = now,
            eligibility = eligibility,
            shortSettings = shortSettings,
        )
        eligible.forEach { id ->
            archiveConversation(context, id, IDLE_ARCHIVE_REASON, isAutomatic = true, now = now)
        }
        return eligible
    }

    suspend fun deleteConversation(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = ConversationExtensionDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationExtensionDao()
            dao.deleteArchiveEvents(conversationId)
            dao.deleteExtension(conversationId)
        }
    }

    internal data class SemanticScanResult(
        val archivedIds: List<String>,
        val suggestions: List<SuggestedArchiveEntry>,
        val scannedCount: Int,
    )

    suspend fun scanSemanticCandidatesNow(
        context: Context,
        now: Long = System.currentTimeMillis(),
    ): SemanticScanResult {
        val dao = NexoDatabase.get(context).conversationDao()
        val identities = dao.conversationIdentities()
        val counts = dao.conversationMessageCounts().associate { it.conversationId to it.messageCount }
        val pinnedIds = identities.asSequence().filter { it.isPinned }.mapTo(hashSetOf()) { it.id }
        val activeIds = when (
            val query = io.github.mangi.nexo.agent.runtime.AgentRuntimeClient(
                context,
                io.github.mangi.nexo.core.AndroidAgentLogger,
            ).queryActiveRuns()
        ) {
            is io.github.mangi.nexo.agent.runtime.AgentRuntimeClient.ActiveRunsQuery.Known ->
                query.runs.mapTo(hashSetOf()) { it.conversationId }
            io.github.mangi.nexo.agent.runtime.AgentRuntimeClient.ActiveRunsQuery.Unavailable -> emptySet()
        }
        return evaluateSemanticCandidates(
            context = context,
            now = now,
            eligibility = { conversationId ->
                ConversationArchiveEligibility(
                    isPinned = conversationId in pinnedIds,
                    isMeeting = false,
                    isRunning = conversationId in activeIds,
                    isExempt = false,
                    messageCount = counts[conversationId] ?: 0,
                )
            },
        )
    }

    suspend fun evaluateSemanticCandidates(
        context: Context,
        eligibility: (String) -> ConversationArchiveEligibility,
        now: Long = System.currentTimeMillis(),
        classifier: SemanticConversationArchiveClassifier = SemanticConversationArchiveClassifier(),
    ): SemanticScanResult {
        val semanticSettings = SemanticArchiveSettingsStore.read(context)
        if (semanticSettings.mode == SemanticArchiveMode.OFF) {
            return SemanticScanResult(emptyList(), emptyList(), 0)
        }
        val extDao = ConversationExtensionDatabase.get(context).conversationExtensionDao()
        val archiveSettings = extDao.archiveSettings()?.toModel() ?: ConversationArchiveSettings()
        val extensions = extDao.extensions().map { it.toModel() }
        val activeExtensions = extensions.filter { it.archivedAt == null && !it.autoArchiveExempt }
        val protectedIds = SemanticArchiveSettingsStore.readProtectedIds(context)
        val nexoDao = NexoDatabase.get(context).conversationDao()
        val identities = nexoDao.conversationIdentities().associateBy { it.id }
        val messageCounts = nexoDao.conversationMessageCounts().associate { it.conversationId to it.messageCount }

        val archivedIds = mutableListOf<String>()
        val suggestions = mutableListOf<SuggestedArchiveEntry>()
        var scanned = 0
        for (extension in activeExtensions) {
            if (extension.conversationId in protectedIds) continue
            val state = eligibility(extension.conversationId)
            if (state.isExempt) continue
            val identity = identities[extension.conversationId] ?: continue
            val title = identity.title
            val messageCount = messageCounts[extension.conversationId] ?: state.messageCount
            val lastActive = maxOf(extension.lastActiveAt, identity.updatedAt)
            val ageDays = ((now - lastActive).coerceAtLeast(0L) / (24L * 60L * 60L * 1000L)).toInt()
            val questions = runCatching { nexoDao.questionIndex(extension.conversationId).take(3).map { it.label } }
                .getOrDefault(emptyList())
            val preview = runCatching { nexoDao.archivePreview(extension.conversationId) }.getOrNull()
            val excerpts = (questions + listOfNotNull(preview)).distinct().take(4)

            scanned++
            val decision = classifier.classify(
                context = context,
                conversationId = extension.conversationId,
                title = title,
                lastActiveAt = lastActive,
                messageCount = messageCount,
                ageDays = ageDays,
                excerpts = excerpts,
            )
            when (
                val outcome = ConversationArchivePolicy.evaluateSemanticDecision(
                    conversationId = extension.conversationId,
                    title = title.ifBlank { "未命名对话" },
                    lastActiveAt = lastActive,
                    nowMillis = now,
                    eligibility = state,
                    archiveSettings = archiveSettings,
                    semanticSettings = semanticSettings,
                    decision = decision,
                    protectedIds = protectedIds,
                    isMeetingExtension = extension.kind == MEETING_CONVERSATION_KIND,
                )
            ) {
                SemanticArchiveOutcome.ProtectedOrSkipped -> Unit
                is SemanticArchiveOutcome.AutoArchive -> {
                    archiveConversation(context, extension.conversationId, outcome.reason, isAutomatic = true, now = now)
                    SemanticArchiveSettingsStore.removeSuggestion(context, extension.conversationId)
                    archivedIds += extension.conversationId
                }
                is SemanticArchiveOutcome.Suggest -> {
                    suggestions += outcome.entry
                }
            }
        }
        SemanticArchiveSettingsStore.saveSuggestions(context, suggestions)
        val summary = "已扫描 $scanned 个活跃会话 · 自动归档 ${archivedIds.size} 个 · 生成建议 ${suggestions.size} 条"
        SemanticArchiveSettingsStore.recordScanStatus(context, summary, now)
        return SemanticScanResult(archivedIds, suggestions, scanned)
    }

    suspend fun applySuggestionArchive(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        archiveConversation(context, conversationId, "semantic_suggested", isAutomatic = false, now = now)
        SemanticArchiveSettingsStore.removeSuggestion(context, conversationId)
    }

    fun dismissSuggestion(context: Context, conversationId: String) {
        SemanticArchiveSettingsStore.removeSuggestion(context, conversationId)
    }

    suspend fun protectConversation(
        context: Context,
        conversationId: String,
        protected: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        SemanticArchiveSettingsStore.setProtected(context, conversationId, protected)
        runCatching { setAutoArchiveExempt(context, conversationId, protected, now) }
    }

    suspend fun recordArchiveCheck(
        context: Context,
        checkedAt: Long,
        error: String?,
    ) {
        updateArchiveSettings(context) { settings ->
            settings.copy(lastCheckedAt = checkedAt, lastError = error)
        }
    }
}
