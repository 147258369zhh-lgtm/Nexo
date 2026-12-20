package io.github.mangi.nexo.fork.conversations

import androidx.room.RoomDatabase
import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

abstract class ConversationOrganizationStore<DB : RoomDatabase>(
    private val databaseFor: (Context) -> DB,
    private val extensionDao: (DB) -> ConversationExtensionDao,
) {
    fun observeArchiveSettings(context: Context): Flow<ConversationArchiveSettings> =
        extensionDao(databaseFor(context)).archiveSettingsFlow()
            .map { it?.toModel() ?: ConversationArchiveSettings() }.distinctUntilChanged()
    suspend fun recordMessageActivity(context: Context, conversationId: String, now: Long) {
        ensureConversations(context, listOf(conversationId), defaultLastActiveAt = now)
        extensionDao(databaseFor(context)).touchMessageActivity(conversationId, now)
    }

    suspend fun initializeBranch(
        context: Context, setup: io.github.mangi.nexo.data.db.ConversationBranchSetupEntity, useCurrent: Boolean,
    ) {
        val db = databaseFor(context)
        db.withTransaction {
            val dao = extensionDao(db)
            if (dao.hasBranchSetupReceipt(setup.setupId, io.github.mangi.nexo.data.db.BranchSetupReceiptEntity.SCOPE_EXTENSION)) return@withTransaction
            if (!useCurrent) {
                val folderId = setup.folderId
                check(folderId == null || dao.folder(folderId) != null) { "FOLDER_UNAVAILABLE" }
                val current = dao.extension(setup.conversationId) ?: ConversationExtensionEntity(
                    conversationId = setup.conversationId, lastActiveAt = setup.createdAt,
                    createdAt = setup.createdAt, updatedAt = setup.createdAt)
                dao.upsertExtension(current.copy(folderId = folderId,
                    folderSortOrder = folderId?.let { dao.maxFolderConversationSortOrder(it) + 1 } ?: 0,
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
        val dao = extensionDao(databaseFor(context))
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
        extensionDao(databaseFor(context)).insertExtensions(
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
        val dao = extensionDao(databaseFor(context))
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
        val database = databaseFor(context)
        return database.withTransaction {
            val dao = extensionDao(database)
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
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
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
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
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
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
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
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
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
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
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
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
            dao.archiveWithEvent(conversationId, reason, isAutomatic, now)
        }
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
        try {
            setAutoArchiveExempt(context, conversationId, protected, now)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("ConversationArchive", "Exemption sync failed: ${failure.javaClass.simpleName}")
        }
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

    suspend fun restoreConversation(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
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
        extensionDao(databaseFor(context))
            .setArchiveExempt(conversationId, exempt, now)
    }

    suspend fun setKind(
        context: Context,
        conversationId: String,
        kind: String,
        now: Long = System.currentTimeMillis(),
    ) {
        extensionDao(databaseFor(context))
            .setKind(conversationId, kind, now)
    }

    fun observeContextWindowOverride(context: Context, conversationId: String): Flow<Int?> =
        extensionDao(databaseFor(context))
            .observeContextWindowOverride(conversationId)

    suspend fun contextWindowOverride(context: Context, conversationId: String): Int? =
        extensionDao(databaseFor(context))
            .extension(conversationId)?.contextWindowOverride

    suspend fun clearContextWindowOverrideIfPresent(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        extensionDao(databaseFor(context))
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
        val updated = extensionDao(databaseFor(context))
            .setContextWindowOverride(conversationId, contextWindow, now)
        if (updated == 0) throw ConversationFolderException("CONVERSATION_NOT_FOUND")
    }

    suspend fun archiveSettings(context: Context): ConversationArchiveSettings =
        extensionDao(databaseFor(context))
            .archiveSettings()?.toModel() ?: ConversationArchiveSettings()

    suspend fun updateArchiveSettings(
        context: Context,
        transform: (ConversationArchiveSettings) -> ConversationArchiveSettings,
    ): ConversationArchiveSettings {
        val database = databaseFor(context)
        return database.withTransaction {
            val dao = extensionDao(database)
            val next = transform(dao.archiveSettings()?.toModel() ?: ConversationArchiveSettings())
            dao.upsertArchiveSettings(next.toEntity())
            next
        }
    }

    suspend fun deleteConversation(
        context: Context,
        conversationId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val database = databaseFor(context)
        database.withTransaction {
            val dao = extensionDao(database)
            dao.deleteArchiveEvents(conversationId)
            dao.deleteExtension(conversationId)
        }
    }
}

internal suspend fun ConversationExtensionDao.archiveWithEvent(
    conversationId: String,
    reason: String,
    isAutomatic: Boolean,
    now: Long,
) {
    markArchived(conversationId, now, reason, now)
    insertArchiveEvent(
        ConversationArchiveEventEntity(
            conversationId = conversationId,
            type = "archived",
            reason = reason,
            isAutomatic = isAutomatic,
            createdAt = now,
        ),
    )
}
