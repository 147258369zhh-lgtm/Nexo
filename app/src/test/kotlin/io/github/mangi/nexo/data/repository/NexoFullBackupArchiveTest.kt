package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.application.backup.NexoRestoreLock
import io.github.mangi.nexo.application.backup.PortableSecretsBundle
import io.github.mangi.nexo.application.backup.RestoreSecretsKeystoreWrapper
import io.github.mangi.nexo.application.backup.SWITCH_MANIFEST_ENTRY
import io.github.mangi.nexo.application.backup.SWITCH_SECRETS_ENTRY
import io.github.mangi.nexo.application.backup.SwitchPhoneBackupManifest
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.data.db.ConversationBranchSetupEntity
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.fork.conversations.ConversationExtensionDatabase
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.meeting.MeetingDatabase
import io.github.mangi.nexo.fork.meeting.MeetingParticipantDraft
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomStatus
import io.github.mangi.nexo.fork.meeting.MeetingStreamActivity
import io.github.mangi.nexo.fork.meeting.MeetingStreamPhase
import io.github.mangi.nexo.fork.meeting.MeetingToolActivity
import io.github.mangi.nexo.fork.meeting.MeetingToolPhase
import io.github.mangi.nexo.fork.meeting.toUiState
import io.github.mangi.nexo.fork.projects.ProjectDatabase
import io.github.mangi.nexo.fork.projects.ProjectDraft
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.model.ToolActivityMessageUi
import io.github.mangi.nexo.ui.model.ToolActivityStatusUi
import io.github.mangi.nexo.ui.screens.meeting.conversationTimeline
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NexoFullBackupArchiveTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val testStagingKey = SecretKeySpec(ByteArray(32) { (it + 31).toByte() }, "AES")

    @Before
    fun setUp() {
        RestoreSecretsKeystoreWrapper.testKeyProvider = { testStagingKey }
        DatabaseRegistry.deleteAllForTests(context)
        File(context.dataDir, NexoRestoreLock.CONTROL_DIR_NAME).deleteRecursively()
        listOf(
            "independent-notepad", "skills", "capability-center", "local_models", "linux-environment",
            "workflow-state", "meeting-artifacts", "terminal-user", "terminal", "plugin2", "memory", "learning",
            "conversation_attachment_drafts", "conversation_attachment_images", "media_artifacts",
        ).forEach { File(context.filesDir, it).deleteRecursively() }
        resetPortableSecretFixtures()
        SettingsDataStore.init(context)
        runBlocking { SettingsDataStore.setSelection(null, null) }
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.init(context)
        AgentMemoryRepository.replaceAll("")
    }

    @After
    fun tearDown() {
        RestoreSecretsKeystoreWrapper.testKeyProvider = null
        File(context.dataDir, NexoRestoreLock.CONTROL_DIR_NAME).deleteRecursively()
        resetPortableSecretFixtures()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun encryptedContainerRoundTripsFramesAndRejectsWrongPassword() {
        val original = ByteArray(2 * 1024 * 1024 + 17) { index -> (index * 31).toByte() }
        val encrypted = ByteArrayOutputStream()
        NexoBackupEncryptedOutputStream(encrypted, "correct horse battery staple").use { output ->
            output.write(original)
        }
        val restored = NexoBackupEncryptedInputStream(
            ByteArrayInputStream(encrypted.toByteArray()),
            "correct horse battery staple",
        ).use { it.readBytes() }
        assertTrue(original.contentEquals(restored))

        val failure = runCatching {
            NexoBackupEncryptedInputStream(
                ByteArrayInputStream(encrypted.toByteArray()),
                "wrong password",
            ).use { it.readBytes() }
        }.exceptionOrNull()
        assertTrue(failure is NexoBackupException)
    }

    @Test
    fun encryptedContainerCoalescesSmallWritesAndRejectsTrailingBytes() {
        val original = ByteArray(4096) { (it % 251).toByte() }
        val encrypted = ByteArrayOutputStream()
        NexoBackupEncryptedOutputStream(encrypted, "password").use { output ->
            original.forEach { output.write(it.toInt() and 0xff) }
        }
        assertTrue("Small writes must coalesce into bounded frames", encrypted.size() < original.size + 1024)
        val restored = NexoBackupEncryptedInputStream(ByteArrayInputStream(encrypted.toByteArray()), "password").use { it.readBytes() }
        assertTrue(original.contentEquals(restored))

        val tampered = encrypted.toByteArray() + byteArrayOf(0x42)
        assertTrue(
            runCatching {
                NexoBackupEncryptedInputStream(ByteArrayInputStream(tampered), "password").use { it.readBytes() }
            }.exceptionOrNull() is NexoBackupException,
        )
    }

    @Test
    fun logicalArchiveExportsZeroRawDatabasesAndRestoresNotebookAndSkills() = runBlocking {
        val notes = io.github.mangi.nexo.agent.workflow.NotebookRepository(context)
        notes.initialize()
        val audio = notes.saveAudio(byteArrayOf(1, 2, 3))
        val first = notes.save(io.github.mangi.nexo.agent.workflow.NotepadEntry("backup-proof", 1234, "original", listOf(audio))).entry
        val saved = notes.save(first.copy(text = "saved note"), true, "AI 修改前").entry
        val folder = notes.createFolder("笔记备份")
        notes.mutate(setOf(saved.id), "move", folder.id)
        val expectedNote = notes.read(saved.id)!!

        val skillRoot = File(context.filesDir, "skills/backup-proof").apply { mkdirs() }
        val skillFile = File(skillRoot, "SKILL.md").apply { writeText("saved skill") }
        val recipe = io.github.mangi.nexo.agent.skill.SkillRecipe("backup-proof", "global", "Proof", "description", "body", "tool", updatedAt = 1L)
        LearningDatabase.get(context).skillEvolutionDao().save(recipe)
        NexoDatabase.get(context).skillDao().upsertRegistryEntry(
            io.github.mangi.nexo.data.db.SkillRegistryEntity("backup-proof", false, "user", "installed"),
        )

        val output = ByteArrayOutputStream()
        NexoFullBackupArchive.export(context, output, includeAppFiles = false)

        val names = archiveEntryNames(output.toByteArray())
        assertTrue("Zero raw DB entries allowed", names.none { it.endsWith(".db") || it.endsWith("-wal") || it.endsWith("-shm") })
        assertTrue(SWITCH_MANIFEST_ENTRY in names)
        assertTrue("modules/conversations_and_branches.json" in names)
        assertTrue("modules/skills_and_mcp.json" in names)

        notes.save(expectedNote.copy(text = "changed note"))
        skillFile.writeText("changed skill")
        LearningDatabase.get(context).skillEvolutionDao().save(recipe.copy(body = "changed body"))
        NexoDatabase.get(context).skillDao().upsertRegistryEntry(
            io.github.mangi.nexo.data.db.SkillRegistryEntity("backup-proof", true, "user", "installed"),
        )

        assertTrue(NexoFullBackupArchive.import(context, ByteArrayInputStream(output.toByteArray())).restartRequired)
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))

        val restoredNotes = io.github.mangi.nexo.agent.workflow.NotebookRepository(context)
        restoredNotes.initialize()
        assertEquals(expectedNote, restoredNotes.read(expectedNote.id))
        assertEquals(1, restoredNotes.versions(expectedNote.id).size)
        assertTrue(restoredNotes.attachment(audio).readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals("saved skill", skillFile.readText())
        assertEquals(recipe, LearningDatabase.get(context).skillEvolutionDao().recipe("backup-proof"))
        assertFalse(NexoDatabase.get(context).skillDao().registryEntries().single { it.skillId == "backup-proof" }.enabled)
    }

    @Test
    fun excludingNotepadPreservesCurrentNotesWhileRestoringConversations() = runBlocking {
        val noteFile = File(context.filesDir, "independent-notepad/entries.json").apply {
            parentFile!!.mkdirs(); writeText("before")
        }
        NexoDatabase.get(context).conversationDao().insertConversations(
            listOf(ConversationEntity("keep-chat", "Archived title", false, createdAt = 1L, updatedAt = 1L)),
        )
        val archive = ByteArrayOutputStream()
        NexoFullBackupArchive.export(context, archive, includeAppFiles = false, includeNotepad = false)
        assertTrue(archiveEntryNames(archive.toByteArray()).none { it.contains("independent-notepad") })

        noteFile.writeText("current")
        NexoDatabase.get(context).conversationDao().deleteConversations()
        NexoFullBackupArchive.import(context, ByteArrayInputStream(archive.toByteArray()))
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals("current", noteFile.readText())
        assertEquals("Archived title", NexoDatabase.get(context).conversationDao().conversationEntities().single().title)
    }

    @Test
    fun switchPhoneBackupExcludesWorkManagerLinuxRootfsAndLocalModelWeights() = runBlocking {
        val work = File(context.noBackupFilesDir, "androidx.work.workdb").apply { parentFile!!.mkdirs(); writeText("local") }
        val modelIndex = File(context.filesDir, "local_models/index-v1.json").apply { parentFile!!.mkdirs(); writeText("saved-index") }
        val weights = File(context.filesDir, "local_models/models/fixture.gguf").apply { parentFile!!.mkdirs(); writeText("live-weights") }
        val linuxSources = File(context.filesDir, "linux-environment/sources.json").apply { parentFile!!.mkdirs(); writeText("""{"v":1}""") }
        val linuxRootfs = File(context.filesDir, "terminal-user/proot/ubuntu/bin/sh").apply { parentFile!!.mkdirs(); writeText("live-rootfs") }
        val workspace = File(TerminalPrivateStorage.workspace(context.filesDir), "keep.txt").apply { parentFile!!.mkdirs(); writeText("live-work") }

        val output = ByteArrayOutputStream()
        NexoFullBackupArchive.export(context, output, includeAppFiles = false)
        val names = archiveEntryNames(output.toByteArray())
        assertTrue(names.none { it.contains("androidx.work.workdb") })
        assertTrue(names.none { it.contains("fixture.gguf") || it.contains("proot/") || it.contains("keep.txt") })
        assertTrue("resources/models_and_credentials/local_models/index-v1.json" in names)
        assertTrue("resources/app_settings/linux-environment/sources.json" in names)

        modelIndex.writeText("changed-index"); linuxSources.writeText("changed-sources")
        val preview = NexoFullBackupArchive.inspect(context, ByteArrayInputStream(output.toByteArray()))
        assertTrue(preview.fullArchive && !preview.restartRequired)
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))

        NexoFullBackupArchive.import(context, ByteArrayInputStream(output.toByteArray()))
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals("saved-index", modelIndex.readText())
        assertEquals("""{"v":1}""", linuxSources.readText())
        assertEquals("live-weights", weights.readText())
        assertEquals("live-rootfs", linuxRootfs.readText())
        assertEquals("live-work", workspace.readText())
        work.delete()
        Unit
    }

    @Test
    fun encryptedArchiveStagesKeystoreWrappedSecretsAndReencryptsToDestinationKey() = runBlocking {
        val id = "full-backup-provider"
        val key = "portable-provider-credential-fixture"
        val password = "full-archive fixture password"
        val sourceCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 1 }, "AES") }
        val targetCipher = ProviderApiKeyCipher { SecretKeySpec(ByteArray(32) { 2 }, "AES") }
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(id = id, name = "Full backup provider", baseUrl = "https://example.invalid/v1"),
        )
        val dao = NexoDatabase.get(context).providerDao()
        assertEquals(1, dao.setApiKeyCiphertext(id, sourceCipher.encrypt(id, key)))
        assertTrue(NexoFullBackupArchive.requiresEncryption(context))
        assertTrue(runCatching { NexoFullBackupArchive.export(context, ByteArrayOutputStream()) }.exceptionOrNull() is NexoBackupException)

        val archive = ByteArrayOutputStream()
        NexoFullBackupArchive.export(context, archive, password = password, providerKeyCipher = sourceCipher)
        assertFalse(String(archive.toByteArray(), Charsets.ISO_8859_1).contains(key))
        NexoBackupEncryptedInputStream(ByteArrayInputStream(archive.toByteArray()), password).use { decrypted ->
            ZipInputStream(decrypted).use { zip ->
                var modelsJson: String? = null
                var portable: PortableSecretsBundle? = null
                while (true) {
                    when (zip.nextEntry?.name ?: break) {
                        "modules/models_and_credentials.json" -> modelsJson = zip.readBytes().toString(Charsets.UTF_8)
                        SWITCH_SECRETS_ENTRY -> portable = NexoBackupJsonStreams.json.decodeFromString(zip.readBytes().toString(Charsets.UTF_8))
                    }
                    zip.closeEntry()
                }
                assertFalse("Provider JSON must never hold plaintext key", requireNotNull(modelsJson).contains(key))
                assertEquals(mapOf(id to key), requireNotNull(portable).providerApiKeys)
            }
        }

        assertEquals(1, dao.setApiKeyCiphertext(id, ""))
        assertTrue(
            NexoFullBackupArchive.import(
                context, ByteArrayInputStream(archive.toByteArray()), password, providerKeyCipher = targetCipher,
            ).restartRequired,
        )
        val stagedEnc = NexoRestoreLock.stagedSecretsFile(context)
        assertTrue(stagedEnc.isFile)
        assertFalse("Staged secrets.enc must never contain plaintext", stagedEnc.readBytes().toString(Charsets.ISO_8859_1).contains(key))
        assertFalse(File(context.noBackupFilesDir, "nexo-portable-secrets.json").exists())

        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        NexoFullBackupArchive.restorePortableSecretsAfterStartup(context, providerKeyCipher = targetCipher)
        val restored = requireNotNull(NexoDatabase.get(context).providerDao().providerById(id)).provider
        assertEquals(key, targetCipher.decrypt(id, restored.apiKeyCiphertext))
        assertTrue(runCatching { sourceCipher.decrypt(id, restored.apiKeyCiphertext) }.isFailure)
        assertFalse(stagedEnc.exists())
    }

    @Test
    fun cachedRuntimeApiKeyRequiresEncryptionAndKeepsLivePreferences() = runBlocking {
        val preferences = context.getSharedPreferences("nexo_agent_preferences", Context.MODE_PRIVATE)
        val key = io.github.mangi.nexo.config.Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON
        val credential = "PRIVATE_BACKUP_API_CREDENTIAL"
        preferences.edit().putString(key, JSONObject().put("apiKey", credential).toString()).commit()
        try {
            val plain = ByteArrayOutputStream()
            val denied = runCatching { NexoFullBackupArchive.export(context, plain) }.exceptionOrNull()
            assertTrue(denied is NexoBackupException)
            assertEquals(0, plain.size())
            val encrypted = ByteArrayOutputStream()
            NexoFullBackupArchive.export(context, encrypted, "protected-password")
            assertFalse(String(encrypted.toByteArray(), Charsets.ISO_8859_1).contains(credential))
            val inspected = NexoFullBackupArchive.inspect(context, ByteArrayInputStream(encrypted.toByteArray()), "protected-password")
            assertTrue(inspected.encrypted)
            assertEquals("io.github.zhh_lgtm.nexo", inspected.sourceApplicationId)
        } finally {
            preferences.edit().remove(key).commit()
        }
    }

    @Test
    fun nestedFoldersBranchReceiptsAndMeetingHistorySurviveEncryptedRestore() = runBlocking(Dispatchers.IO) {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf("root", "pending", "complete").map { ConversationEntity(it, it, false, createdAt = 1, updatedAt = 1) })
        dao.insertBranch(ConversationBranchEntity("root", "root", createdAt = 1))
        val rootFolder = ConversationExtensionRepository.createFolder(context, "Root", 1)
        val childFolder = ConversationExtensionRepository.createFolder(context, "Child", parentId = rootFolder, now = 2)
        val project = ProjectRepository.create(context, ProjectDraft("Branch project", "app", "branch-root", "Root", "APP_WORKSPACE"), 1)
        val pendingSetup = ConversationBranchSetupEntity("pending", "pending-gen", childFolder, 8192, project, 1)
        val completeSetup = pendingSetup.copy(conversationId = "complete", setupId = "complete-gen")
        for (setup in listOf(pendingSetup, completeSetup)) {
            dao.insertBranch(ConversationBranchEntity(setup.conversationId, "root", "root", "root", "point", 0, createdAt = 1))
            dao.insertBranchSetup(setup)
        }
        ConversationExtensionRepository.initializeBranch(context, pendingSetup, false)
        ProjectRepository.initializeBranch(context, pendingSetup, false)
        assertTrue(ConversationBranchSetupCoordinator.ensure(context, "complete"))

        val room = MeetingRepository.createRoom(context, "Trace backup", MeetingParticipantDraft("lead", "Lead", "host"), emptyList())
        MeetingRepository.setRoomStatus(context, room, MeetingRoomStatus.RUNNING)
        val tool = MeetingToolActivity("backup-tool-run", 1, "call", false, "run_command", MeetingToolPhase.RUNNING, arguments = "execute", command = "echo safe")
        MeetingRepository.recordToolActivity(context, room, "lead", "Lead", true, null, tool)
        MeetingRepository.recordToolActivity(context, room, "lead", "Lead", true, null, tool.copy(phase = MeetingToolPhase.SUCCESS, result = "saved result", imageCount = 2))
        val stream = MeetingStreamActivity("backup-stream", 1, 0, AgentEvent.AssistantBlockKind.TEXT, MeetingStreamPhase.STREAMING, "partial text")
        MeetingRepository.recordStreamActivity(context, room, "lead", "Lead", true, null, stream)
        val originalMeeting = MeetingRepository.snapshot(context, room).first()!!

        val draftStore = ConversationDraftRepository.get(context)
        draftStore.save(draftStore.open(ConversationSubject.chat("root")), ConversationDraft("saved draft", 5, 2))
        val attachStore = ConversationAttachmentDrafts.get(context)
        val dataUrl = "data:image/png;base64,AQIDBA=="
        val materialized = attachStore.materialize(
            ConversationAttachments(images = listOf(io.github.mangi.nexo.ui.model.PendingImageUi("img", dataUrl, dataUrl, "image/png"))),
        )
        attachStore.save(attachStore.open(ConversationSubject.meeting(room)), materialized)

        val archive = ByteArrayOutputStream()
        NexoFullBackupArchive.export(context, archive, "roundtrip-password")

        MeetingRepository.deleteRoom(context, room)
        draftStore.clearAll().await()
        File(android.net.Uri.parse(materialized.images.single().uri).path!!).delete()
        ConversationExtensionRepository.moveFolder(context, childFolder, null)

        assertTrue(NexoFullBackupArchive.import(context, ByteArrayInputStream(archive.toByteArray()), "roundtrip-password").restartRequired)
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))

        val restoredExt = ConversationExtensionDatabase.get(context).conversationExtensionDao()
        assertEquals(rootFolder, restoredExt.folder(childFolder)!!.parentId)
        assertTrue(restoredExt.hasBranchSetupReceipt(pendingSetup.setupId))
        assertTrue(ProjectDatabase.get(context).projectDao().hasBranchSetupReceipt(pendingSetup.setupId))

        val restoredMeeting = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(originalMeeting.messages, restoredMeeting.messages)
        assertEquals(2, MeetingDatabase.get(context).meetingDao().toolActivityEvents(room).size)
        val toolCard = restoredMeeting.toUiState().conversationTimeline(1).messages.filterIsInstance<ToolActivityMessageUi>().single()
        assertEquals(ToolActivityStatusUi.Success, toolCard.status)
        assertEquals("saved result", toolCard.resultSummary)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), File(android.net.Uri.parse(materialized.images.single().uri).path!!).readBytes())
        val restoredDraftJson = context.getSharedPreferences(ConversationDraftRepository.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .getString(ConversationSubject.chat("root").key, null)
        assertNotNull(restoredDraftJson)
        assertEquals("saved draft", JSONObject(restoredDraftJson!!).getString("text"))
    }

    @Test
    fun retiredContainersWrongSourceAndInterruptedStagingAreRejectedSafely() = runBlocking {
        val sentinel = File(TerminalPrivateStorage.workspace(context.filesDir), "sentinel.txt").apply {
            parentFile!!.mkdirs(); writeText("keep")
        }
        // Retired encrypted magic rejected
        val retiredBytes = ByteArrayOutputStream().also { out ->
            NexoBackupEncryptedOutputStream(out, "p").use { it.write("""{"format":"nexo-backup","schemaVersion":1,"exportedAt":0}""".toByteArray()) }
        }.toByteArray()
        byteArrayOf(0x45, 0x54, 0x41, 0x42, 0x41, 0x4b, 0x31, 0x00).copyInto(retiredBytes)
        assertTrue(runCatching { NexoFullBackupArchive.inspect(context, retiredBytes.inputStream(), "p") }.exceptionOrNull() is NexoBackupException)
        assertTrue(runCatching { NexoFullBackupArchive.import(context, retiredBytes.inputStream(), "p") }.exceptionOrNull() is NexoBackupException)

        // Wrong sourceApplicationId rejected
        val valid = ByteArrayOutputStream().also { NexoFullBackupArchive.export(context, it, password = null) }.toByteArray()
        val wrongSource = rewriteManifest(valid) { it.copy(sourceApplicationId = "unrelated.application") }
        assertTrue(runCatching { NexoFullBackupArchive.inspect(context, wrongSource.inputStream()) }.exceptionOrNull() is NexoBackupException)
        assertTrue(runCatching { NexoFullBackupArchive.import(context, wrongSource.inputStream()) }.exceptionOrNull() is NexoBackupException)

        // Truncated encrypted container rejected before staging
        val enc = ByteArrayOutputStream().also { NexoFullBackupArchive.export(context, it, "pass") }.toByteArray()
        assertTrue(runCatching { NexoFullBackupArchive.import(context, enc.copyOf(enc.size - 4).inputStream(), "pass") }.isFailure)
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))

        // Interrupted stage cleans up staged dir without touching live files
        val cancelled = runCatching {
            NexoFullBackupArchive.import(context, valid.inputStream(), onPhase = { phase ->
                if (phase == "stage_restore") throw kotlinx.coroutines.CancellationException("fixture")
            })
        }.exceptionOrNull()
        assertTrue(cancelled is kotlinx.coroutines.CancellationException)
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))
        assertEquals("keep", sentinel.readText())

        // Second import while pending is rejected under NexoRestoreLock
        assertTrue(NexoFullBackupArchive.import(context, valid.inputStream()).restartRequired)
        assertTrue(runCatching { NexoFullBackupArchive.import(context, valid.inputStream()) }.exceptionOrNull() is NexoBackupException)
        assertEquals("keep", sentinel.readText())
    }

    @Test
    fun documentStreamsRoundTripAndLegacyJsonRemainsImportable() = runBlocking {
        val uri = android.net.Uri.parse("content://backup.test/switch-snapshot")
        val resolver = org.robolectric.Shadows.shadowOf(context.contentResolver)
        val out = ByteArrayOutputStream()
        resolver.registerOutputStream(uri, out)
        val proof = File(TerminalPrivateStorage.workspace(context.filesDir), "doc-proof.txt").apply {
            parentFile!!.mkdirs(); writeText("saved")
        }
        NexoBackupDocumentExport.export(context, uri, "passphrase") { stream, password, progress ->
            NexoFullBackupArchive.export(context, stream, password, onProgress = progress)
        }
        proof.writeText("live")
        val bytes = out.toByteArray()
        resolver.registerInputStream(uri, bytes.inputStream())
        var digest: String? = null
        val preview = NexoBackupDocumentImport.read(context, uri, {}, onSnapshot = { digest = it }) {
            NexoFullBackupArchive.inspect(context, it, "passphrase")
        }
        assertTrue(preview.fullArchive && preview.encrypted && preview.selectedModules == BackupModuleId.ALL)
        resolver.registerInputStream(uri, bytes.inputStream())
        NexoBackupDocumentImport.read(context, uri, {}, expectedSha256 = requireNotNull(digest)) {
            NexoFullBackupArchive.import(context, it, "passphrase")
        }
        DatabaseRegistry.closeAllForTests(context)
        assertTrue(NexoFullBackupArchive.applyPendingRestore(context))
        assertEquals("saved", proof.readText())

        // Legacy JSON backup import compatibility
        val legacy = NexoBackupDocument(format = NexoBackupDocument.FORMAT, schemaVersion = 1, exportedAt = 0)
        val legacySummary = NexoFullBackupArchive.import(
            context,
            ByteArrayInputStream(NexoBackupJsonStreams.json.encodeToString(legacy).toByteArray(Charsets.UTF_8)),
        )
        assertFalse(legacySummary.restartRequired)
        assertEquals(0, legacySummary.conversationCount)
    }

    @Test
    fun missingPendingStageClearsMarkerWithoutChangingLiveFiles() {
        val marker = File(context.filesDir, "missing-stage-marker").apply { writeText("live") }
        NexoRestoreLock.writeState(context, NexoRestoreLock.STATE_PENDING)
        assertTrue(NexoFullBackupArchive.hasPendingRestore(context))
        assertFalse(NexoFullBackupArchive.applyPendingRestore(context))
        assertFalse(NexoFullBackupArchive.hasPendingRestore(context))
        assertEquals("live", marker.readText())
        assertEquals("备份校验未通过，现有数据已保留", NexoFullBackupArchive.restoreResult(context))
    }

    @Test
    fun encryptedExportHandlesManySmallWorkspaceFilesWithBufferedWrites() = runBlocking {
        val dir = File(TerminalPrivateStorage.workspace(context.filesDir), "many-small").apply { mkdirs() }
        repeat(120) { File(dir, "file-$it.txt").writeText("内容 $it") }
        for (password in listOf(null, "password")) {
            val archive = ByteArrayOutputStream()
            var writes = 0
            var closed = false
            val borrowed = object : java.io.OutputStream() {
                override fun write(value: Int) { writes++; archive.write(value) }
                override fun write(buffer: ByteArray, offset: Int, length: Int) { writes++; archive.write(buffer, offset, length) }
                override fun close() { closed = true }
            }
            val summary = NexoFullBackupArchive.export(
                context, borrowed, password, selectedModules = setOf(BackupModuleId.WORKSPACE_FILES),
            )
            assertFalse("Exporter must not close caller stream", closed)
            assertTrue("Buffered writes expected, got $writes", writes < 30)
            assertTrue(summary.privateFileCount >= 120)
            val inspected = NexoFullBackupArchive.inspect(context, ByteArrayInputStream(archive.toByteArray()), password)
            assertEquals(summary.privateFileCount, inspected.privateFileCount)
        }
    }

    @Test
    fun inspectAndImportHandlesPlaintextEtaJsonLargerThan64Bytes() = runBlocking {
        val etaJson = """
            {
              "format": "eta-backup",
              "schemaVersion": 3,
              "exportedAt": 1700000000000,
              "appVersion": "1.0.0",
              "providers": [],
              "conversations": [
                {
                  "id": "eta-conv-1",
                  "title": "Eta 历史对话超过 64 字节测试",
                  "thinkingEnabled": false,
                  "createdAt": 1700000000000,
                  "updatedAt": 1700000001000,
                  "messages": []
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        assertTrue(etaJson.size > 128)

        val inspected = NexoFullBackupArchive.inspect(context, ByteArrayInputStream(etaJson))
        assertTrue(inspected.legacySource)
        assertFalse(inspected.encrypted)

        val imported = NexoFullBackupArchive.import(context, ByteArrayInputStream(etaJson))
        assertTrue(imported.legacySource)
        val restored = NexoDatabase.get(context).conversationDao().conversationEntities()
        assertTrue(restored.any { it.title == "Eta 历史对话超过 64 字节测试" })
    }

    private fun archiveEntryNames(bytes: ByteArray): Set<String> = buildSet {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                add(entry.name)
                zip.closeEntry()
            }
        }
    }

    private fun rewriteManifest(bytes: ByteArray, transform: (SwitchPhoneBackupManifest) -> SwitchPhoneBackupManifest): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    zos.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == SWITCH_MANIFEST_ENTRY) {
                        val parsed = NexoBackupJsonStreams.json.decodeFromString<SwitchPhoneBackupManifest>(zis.readBytes().toString(Charsets.UTF_8))
                        zos.write(NexoBackupJsonStreams.json.encodeToString(transform(parsed)).toByteArray(Charsets.UTF_8))
                    } else {
                        zis.copyTo(zos)
                    }
                    zos.closeEntry()
                    zis.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    private fun resetPortableSecretFixtures() {
        File(context.noBackupFilesDir, "nexo-portable-secrets.json").delete()
        File(context.noBackupFilesDir, "provider_credentials").deleteRecursively()
        listOf("nexo_mcp_secrets", "nexo_a2a_secrets", "nexo_speech_secrets", "nexo_plugin2_secrets").forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
