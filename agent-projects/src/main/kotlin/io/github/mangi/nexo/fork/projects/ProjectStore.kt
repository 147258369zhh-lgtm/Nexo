package io.github.mangi.nexo.fork.projects

import android.content.Context
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.data.db.ConversationDao
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

data class ProjectSubjectOption(
    val type: String,
    val id: String,
    val title: String,
    val updatedAt: Long,
    val projectId: String?,
    val projectName: String?,
)

/** Only the host assembles the physical database and the cross-store meeting lookup. */
abstract class ProjectStore<DB : RoomDatabase>(
    private val databaseFor: (Context) -> DB,
    private val projectDao: (DB) -> ProjectDao,
    private val conversationDao: (DB) -> ConversationDao,
) {
    protected abstract suspend fun meetingOptions(context: Context, activeOnly: Boolean): List<ProjectSubjectOption>
    protected abstract suspend fun meetingExists(context: Context, id: String): Boolean

    suspend fun initializeBranch(
        context: Context, setup: io.github.mangi.nexo.data.db.ConversationBranchSetupEntity, useCurrent: Boolean,
    ) {
        val db = databaseFor(context)
        db.withTransaction {
            val dao = projectDao(db)
            if (dao.hasBranchSetupReceipt(setup.setupId, io.github.mangi.nexo.data.db.BranchSetupReceiptEntity.SCOPE_PROJECT)) return@withTransaction
            if (!useCurrent) {
                val projectId = setup.projectId
                if (projectId == null) dao.deleteBinding(ProjectSubjectType.CONVERSATION, setup.conversationId)
                else {
                    val project = dao.project(projectId)
                    check(project != null && project.archivedAt == null) { "PROJECT_UNAVAILABLE" }
                    dao.upsertBinding(ProjectSubjectBindingEntity(projectId, ProjectSubjectType.CONVERSATION,
                        setup.conversationId, setup.createdAt, setup.createdAt))
                }
            }
            dao.insertBranchSetupReceipt(
                io.github.mangi.nexo.data.db.BranchSetupReceiptEntity(
                    setupId = setup.setupId,
                    scope = io.github.mangi.nexo.data.db.BranchSetupReceiptEntity.SCOPE_PROJECT,
                    conversationId = setup.conversationId,
                    createdAt = setup.createdAt,
                ),
            )
        }
    }

    fun projects(context: Context): Flow<List<ProjectEntity>> =
        projectDao(databaseFor(context)).projectsFlow()

    fun project(context: Context, projectId: String): Flow<ProjectEntity?> =
        projectDao(databaseFor(context)).projectFlow(projectId)

    suspend fun create(context: Context, draft: ProjectDraft, now: Long = System.currentTimeMillis()): String {
        val normalized = normalizeDraft(draft)
        if (normalized.source == "SAF") {
            val root = android.net.Uri.parse(normalized.rootIdentityKey)
            val hasReadWriteGrant = context.contentResolver.persistedUriPermissions.any {
                it.uri == root && it.isReadPermission && it.isWritePermission
            }
            try {
                validateSafRoot(root, hasReadWriteGrant)
            } catch (failure: IllegalArgumentException) {
                val code = failure.message?.takeIf { it == "ROOT_PERMISSION_REQUIRED" } ?: "ROOT_INVALID"
                throw ProjectException(code)
            }
        }
        val database = databaseFor(context)
        return database.withTransaction {
            val dao = projectDao(database)
            if (dao.projectForRoot(normalized.rootIdentityKey) != null) {
                throw ProjectException("ROOT_ALREADY_REGISTERED")
            }
            val id = "project_${UUID.randomUUID()}"
            dao.insertProject(
                ProjectEntity(
                    id = id,
                    name = normalized.name,
                    providerId = normalized.providerId,
                    rootIdentityKey = normalized.rootIdentityKey,
                    rootDisplayName = normalized.rootDisplayName,
                    source = normalized.source,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            id
        }
    }

    suspend fun bindSubject(
        context: Context,
        projectId: String,
        subjectType: String,
        subjectId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        requireSubject(subjectType, subjectId)
        val database = databaseFor(context)
        database.withTransaction {
            val dao = projectDao(database)
            val project = dao.project(projectId) ?: throw ProjectException("PROJECT_NOT_FOUND")
            if (project.archivedAt != null) throw ProjectException("PROJECT_NOT_ACTIVE")
            dao.upsertBinding(
                ProjectSubjectBindingEntity(
                    projectId = projectId,
                    subjectType = subjectType,
                    subjectId = subjectId,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
    }

    suspend fun bindingForSubject(
        context: Context,
        subjectType: String,
        subjectId: String,
    ): ProjectSubjectBinding? {
        requireSubject(subjectType, subjectId)
        return projectDao(databaseFor(context))
            .activeBinding(subjectType, subjectId)?.toModel()
    }

    fun conversationBindings(context: Context): Flow<List<ProjectSubjectBindingEntity>> =
        projectDao(databaseFor(context)).bindingsFlow(ProjectSubjectType.CONVERSATION)

    suspend fun bindingsForProject(context: Context, projectId: String): List<ProjectSubjectBinding> =
        projectDao(databaseFor(context)).bindingsForProject(projectId).map { it.toModel() }

    private suspend fun options(context: Context, activeOnly: Boolean): List<ProjectSubjectOption> {
        val conversations = conversationDao(databaseFor(context)).conversationIdentities().map {
            ProjectSubjectOption(ProjectSubjectType.CONVERSATION, it.id, it.title, it.updatedAt, null, null)
        }
        return (conversations + meetingOptions(context, activeOnly)).sortedByDescending { it.updatedAt }
    }

    suspend fun fileSubjectOptions(context: Context): List<ProjectSubjectOption> = withContext(Dispatchers.IO) {
        options(context, activeOnly = true)
    }

    suspend fun subjectOptions(context: Context): List<ProjectSubjectOption> = withContext(Dispatchers.IO) {
        val projects = projects(context).first().associateBy { it.id }
        val bindings = projectDao(databaseFor(context)).allBindings().associateBy { it.subjectType to it.subjectId }
        options(context, activeOnly = false).map { item ->
            val projectId = bindings[item.type to item.id]?.projectId
            item.copy(projectId = projectId, projectName = projects[projectId]?.name)
        }
    }

    /** A project draft can be selected only after both rows are durable. */
    suspend fun createBoundConversation(context: Context, projectId: String, thinking: Boolean): String {
        val db = databaseFor(context)
        val id = "conv-" + UUID.randomUUID()
        db.withTransaction {
            val dao = projectDao(db)
            val project = dao.project(projectId) ?: throw ProjectException("PROJECT_NOT_FOUND")
            if (project.archivedAt != null) throw ProjectException("PROJECT_NOT_ACTIVE")
            val now = System.currentTimeMillis()
            conversationDao(db).insertConversationRow(
                io.github.mangi.nexo.data.db.ConversationEntity(id, "", thinking, createdAt = now, updatedAt = now),
            )
            dao.upsertBinding(ProjectSubjectBindingEntity(projectId, ProjectSubjectType.CONVERSATION, id, now, now))
        }
        return id
    }

    suspend fun bindSubjectIfUnchanged(context: Context, projectId: String, option: ProjectSubjectOption) {
        val subjectType = option.type
        val subjectId = option.id
        val expectedProjectId = option.projectId
        requireSubject(subjectType, subjectId)
        if (subjectType == ProjectSubjectType.MEETING && !meetingExists(context, subjectId)) {
            throw ProjectException("SUBJECT_NOT_FOUND")
        }
        val database = databaseFor(context)
        database.withTransaction {
            val dao = projectDao(database)
            // Conversation deletion and rebinding share this database, so check under the same transaction.
            if (subjectType == ProjectSubjectType.CONVERSATION && !conversationDao(database).conversationExists(subjectId)) {
                throw ProjectException("SUBJECT_NOT_FOUND")
            }
            val project = dao.project(projectId) ?: throw ProjectException("PROJECT_NOT_FOUND")
            if (project.archivedAt != null) throw ProjectException("PROJECT_NOT_ACTIVE")
            if (dao.binding(subjectType, subjectId)?.projectId != expectedProjectId) throw ProjectException("BINDING_CHANGED")
            val now = System.currentTimeMillis()
            dao.upsertBinding(ProjectSubjectBindingEntity(projectId, subjectType, subjectId, now, now))
        }
    }

    suspend fun unbindSubject(context: Context, subjectType: String, subjectId: String) {
        requireSubject(subjectType, subjectId)
        projectDao(databaseFor(context)).deleteBinding(subjectType, subjectId)
    }

    /** Remove conversation associations while retaining the project and all workspace files. */
    suspend fun unbindProjectConversations(context: Context, projectId: String): Int =
        projectDao(databaseFor(context)).deleteBindingsForProject(projectId, ProjectSubjectType.CONVERSATION)

    suspend fun rename(context: Context, projectId: String, name: String, now: Long = System.currentTimeMillis()) {
        val normalized = normalizeName(name)
        if (projectDao(databaseFor(context)).rename(projectId, normalized, now) == 0) {
            throw ProjectException("PROJECT_NOT_FOUND")
        }
    }

    suspend fun setArchived(context: Context, projectId: String, archived: Boolean, now: Long = System.currentTimeMillis()) {
        if (projectDao(databaseFor(context)).setArchived(projectId, now.takeIf { archived }, now) == 0) {
            throw ProjectException("PROJECT_NOT_FOUND")
        }
    }

    suspend fun delete(context: Context, projectId: String) {
        if (projectDao(databaseFor(context)).deleteProject(projectId) == 0) {
            throw ProjectException("PROJECT_NOT_FOUND")
        }
    }

    private fun normalizeDraft(draft: ProjectDraft): ProjectDraft = draft.copy(
        name = normalizeName(draft.name),
        providerId = normalizeRequired(draft.providerId, "PROVIDER_INVALID", 256),
        rootIdentityKey = normalizeRequired(draft.rootIdentityKey, "ROOT_INVALID", 1_024),
        rootDisplayName = normalizeRequired(draft.rootDisplayName, "ROOT_NAME_INVALID", 255),
        source = normalizeRequired(draft.source, "SOURCE_INVALID", 64),
    )

    fun validateSafRoot(uri: android.net.Uri, hasReadWriteGrant: Boolean) {
        require(uri.scheme == "content" && android.provider.DocumentsContract.isTreeUri(uri)) { "ROOT_INVALID" }
        require(hasReadWriteGrant) { "ROOT_PERMISSION_REQUIRED" }
    }

    private fun normalizeName(name: String): String = name.trim().also {
        if (it.isEmpty() || it.length > 120 || it.any(Char::isISOControl)) {
            throw ProjectException("NAME_INVALID")
        }
    }

    private fun normalizeRequired(value: String, code: String, maxLength: Int): String = value.trim().also {
        if (it.isEmpty() || it.length > maxLength || it.any(Char::isISOControl)) throw ProjectException(code)
    }

    private fun requireSubject(subjectType: String, subjectId: String) {
        if (subjectType !in setOf(ProjectSubjectType.CONVERSATION, ProjectSubjectType.MEETING)) {
            throw ProjectException("SUBJECT_TYPE_INVALID")
        }
        if (subjectId.isBlank() || subjectId.length > 256 || subjectId.any(Char::isISOControl)) {
            throw ProjectException("SUBJECT_ID_INVALID")
        }
    }
}
