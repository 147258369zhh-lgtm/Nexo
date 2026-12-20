package io.github.mangi.nexo.fork.projects

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Database(
    entities = [
        ProjectEntity::class, ProjectSubjectBindingEntity::class, BranchSetupReceiptEntity::class,
        AgentTextChunkEntity::class, ConversationEntity::class, ConversationMessageEntity::class,
        ConversationContextCheckpointEntity::class, ConversationStateEntity::class, ConversationBranchEntity::class,
        ConversationMessageOriginEntity::class, ConversationBranchSetupEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
internal abstract class ProjectTestDatabase : RoomDatabase() {
    abstract fun projects(): ProjectDao
    abstract fun conversations(): ConversationDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProjectStoreTest {
    @Test fun conversationExistenceAndBindingAreCheckedInOneTransaction() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, ProjectTestDatabase::class.java).build()
        try {
            var checked = false
            val conversations = object : ConversationDao by db.conversations() {
                override suspend fun conversationExists(id: String): Boolean {
                    assertTrue(db.inTransaction())
                    checked = true
                    return db.conversations().conversationExists(id)
                }
            }
            val store = object : ProjectStore<ProjectTestDatabase>({ db }, { it.projects() }, { conversations }) {
                override suspend fun meetingOptions(context: Context, activeOnly: Boolean) =
                    if (activeOnly) emptyList() else listOf(
                        ProjectSubjectOption(ProjectSubjectType.MEETING, "meeting", "Archived", 5L, null, null),
                    )
                override suspend fun meetingExists(context: Context, id: String) = false
            }
            conversations.insertConversations(listOf(ConversationEntity("one", "title", false, createdAt = 1, updatedAt = 2)))
            val projectId = store.create(context, ProjectDraft("Test", "app", "test", "root", "APP_WORKSPACE"))
            val candidate = store.fileSubjectOptions(context).single()
            assertEquals("one", candidate.id)
            assertEquals(listOf("meeting", "one"), store.subjectOptions(context).map { it.id })
            val type = ProjectSubjectType.CONVERSATION
            store.bindSubjectIfUnchanged(context, projectId, candidate)
            assertTrue(checked)
            assertEquals(projectId, db.projects().binding(type, candidate.id)?.projectId)
            val bound = store.subjectOptions(context).single { it.id == candidate.id }
            assertEquals(projectId, bound.projectId)
            assertEquals("Test", bound.projectName)
            val stale = runCatching {
                store.bindSubjectIfUnchanged(context, projectId, candidate)
            }.exceptionOrNull()
            assertEquals("BINDING_CHANGED", (stale as ProjectException).code)
            store.bindSubject(context, projectId, ProjectSubjectType.MEETING, "meeting")
            assertEquals(1, store.unbindProjectConversations(context, projectId))
            assertEquals(null, db.projects().binding(type, candidate.id))
            assertEquals(projectId, db.projects().binding(ProjectSubjectType.MEETING, "meeting")?.projectId)
            assertEquals(projectId, db.projects().project(projectId)?.id)
            val id = store.createBoundConversation(context, projectId, false)
            assertTrue(db.conversations().conversationExists(id))
            assertEquals(projectId, db.projects().binding(type, id)?.projectId)
            val before = store.subjectOptions(context)
            assertTrue(runCatching { store.createBoundConversation(context, "missing", true) }.isFailure)
            assertEquals(before, store.subjectOptions(context))
        } finally {
            db.close()
        }
    }
}
