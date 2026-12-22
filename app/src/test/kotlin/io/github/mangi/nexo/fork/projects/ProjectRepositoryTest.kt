package io.github.mangi.nexo.fork.projects

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.mangi.nexo.agent.runtime.ProjectGitAccounts
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ProjectRepositoryTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        ProjectDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        context.getSharedPreferences("project_github_vault_bindings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun tearDown() {
        ProjectDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
    }

    @Test fun projectCanBindAndReplaceConversationOrMeetingSubjects() = runBlocking {
        val project = ProjectRepository.create(context, draft("content:root", "Root"), now = 10)
        ProjectRepository.bindSubject(context, project, ProjectSubjectType.CONVERSATION, "chat-1", now = 11)
        assertEquals(project, ProjectRepository.bindingForSubject(context, ProjectSubjectType.CONVERSATION, "chat-1")?.projectId)
        ProjectRepository.bindSubject(context, project, ProjectSubjectType.MEETING, "room-1", now = 12)
        assertEquals(project, ProjectRepository.bindingForSubject(context, ProjectSubjectType.MEETING, "room-1")?.projectId)
        ProjectRepository.unbindSubject(context, ProjectSubjectType.CONVERSATION, "chat-1")
        assertNull(ProjectRepository.bindingForSubject(context, ProjectSubjectType.CONVERSATION, "chat-1"))
    }

    @Test fun duplicateRootAndArchivedProjectAreRejected() = runBlocking {
        ProjectRepository.create(context, draft("logical:one", "One"))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { ProjectRepository.create(context, draft("logical:one", "Again")) }
        }
        val project = ProjectRepository.projects(context).first().single().id
        ProjectRepository.setArchived(context, project, archived = true)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { ProjectRepository.bindSubject(context, project, ProjectSubjectType.CONVERSATION, "chat") }
        }
        Unit
    }

    @Test fun selectorShowsProjectAndRejectsStaleOrDeletedConversation() = runBlocking {
        val conversationId = "selector-${java.util.UUID.randomUUID()}"
        val conversations = NexoDatabase.get(context).conversationDao()
        conversations.insertConversations(listOf(ConversationEntity(
            id = conversationId, title = "设计讨论", thinkingEnabled = false, createdAt = 10, updatedAt = 20,
        )))
        val firstProject = ProjectRepository.create(context, draft("logical:selector-first", "First"))
        val secondProject = ProjectRepository.create(context, draft("logical:selector-second", "Second"))
        val unbound = ProjectRepository.subjectOptions(context).single { it.id == conversationId }
        assertNull(unbound.projectId)
        ProjectRepository.bindSubjectIfUnchanged(context, firstProject, unbound)
        val bound = ProjectRepository.subjectOptions(context).single { it.id == conversationId }
        assertEquals("设计讨论", bound.title)
        assertEquals("First", bound.projectName)
        val stale = assertThrows(ProjectException::class.java) {
            runBlocking { ProjectRepository.bindSubjectIfUnchanged(context, secondProject, unbound) }
        }
        assertEquals("BINDING_CHANGED", stale.code)
        assertEquals(firstProject, ProjectRepository.bindingForSubject(context, ProjectSubjectType.CONVERSATION, conversationId)?.projectId)
        ProjectRepository.bindSubjectIfUnchanged(context, secondProject, bound)
        assertEquals(secondProject, ProjectRepository.bindingForSubject(context, ProjectSubjectType.CONVERSATION, conversationId)?.projectId)
        val missing = bound.copy(id = "missing-$conversationId", projectId = null)
        val deleted = assertThrows(ProjectException::class.java) {
            runBlocking { ProjectRepository.bindSubjectIfUnchanged(context, firstProject, missing) }
        }
        assertEquals("SUBJECT_NOT_FOUND", deleted.code)
    }

    @Test fun safProjectCreationRequiresTreeUriAndDoesNotPersistFileDocumentIdentity() = runBlocking {
        val document = Uri.parse("content://provider.example/document/one")
        val failure = assertThrows(ProjectException::class.java) {
            runBlocking { ProjectRepository.create(context, ProjectDraft("Bad", "app", document.toString(), "file", "SAF")) }
        }
        assertEquals("ROOT_INVALID", failure.code)
        assertNull(ProjectRepository.projects(context).first().firstOrNull())

        val tree = DocumentsContract.buildTreeDocumentUri("provider.example", "root")
        val grantFailure = assertThrows(IllegalArgumentException::class.java) {
            ProjectRepository.validateSafRoot(tree, hasReadWriteGrant = false)
        }
        assertEquals("ROOT_PERMISSION_REQUIRED", grantFailure.message)
        ProjectRepository.validateSafRoot(tree, hasReadWriteGrant = true)
    }

    @Test fun githubBindingRequiresActiveProjectAndBearerVaultEntryWithoutPlaintext() = runBlocking(Dispatchers.IO) {
        val project = ProjectRepository.create(context, draft("git:root", "Git"))
        val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        val vault = CredentialVaultRepository(context) { key }
        val entry = vault.upsert(CredentialVaultDraft(
            label = "github", hostOrUrl = "github.com", kind = CredentialVaultKind.API_TOKEN,
            payload = CredentialVaultPayload(bearerToken = "secret-token"),
        ))
        ProjectRepository.bindGithubAccount(context, project, entry.id, vault)
        assertEquals("secret-token", ProjectGitAccounts.token(context, project, vault))
        assertNull(ProjectGitAccounts.token(context, "another-project", vault))
        val values = context.getSharedPreferences("project_github_vault_bindings", Context.MODE_PRIVATE).all.values
        assertTrue(values.none { it.toString().contains("secret-token") })
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { ProjectRepository.bindGithubAccount(context, project, "missing", vault) }
        }
        val wrongHost = vault.upsert(CredentialVaultDraft(label = "wrong", hostOrUrl = "example.com",
            kind = CredentialVaultKind.PASSWORD, payload = CredentialVaultPayload(bearerToken = "other")))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { ProjectRepository.bindGithubAccount(context, project, wrongHost.id, vault) }
        }
        vault.upsert(CredentialVaultDraft(id = entry.id, label = "github", hostOrUrl = "github.com",
            kind = CredentialVaultKind.API_TOKEN, payload = CredentialVaultPayload(bearerToken = "rotated")))
        assertThrows(Exception::class.java) { ProjectGitAccounts.token(context, project, vault) }
        ProjectRepository.bindGithubAccount(context, project, entry.id, vault)
        assertEquals("rotated", ProjectGitAccounts.token(context, project, vault))
        vault.delete(entry.id)
        assertThrows(Exception::class.java) { ProjectGitAccounts.token(context, project, vault) }
        ProjectRepository.bindGithubAccount(context, project, null, vault)
        assertTrue(context.getSharedPreferences("project_github_vault_bindings", Context.MODE_PRIVATE).all.isEmpty())
        ProjectRepository.setArchived(context, project, true)
        assertThrows(ProjectException::class.java) {
            runBlocking { ProjectRepository.bindGithubAccount(context, project, null, vault) }
        }
        assertThrows(ProjectException::class.java) {
            runBlocking { ProjectRepository.bindGithubAccount(context, "missing-project", null, vault) }
        }
        Unit
    }

    private fun draft(root: String, name: String) = ProjectDraft(
        name = name,
        providerId = "app",
        rootIdentityKey = root,
        rootDisplayName = name,
        source = "APP_WORKSPACE",
    )
}
