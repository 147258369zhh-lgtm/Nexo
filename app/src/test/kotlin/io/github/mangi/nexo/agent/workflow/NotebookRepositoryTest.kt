package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.storage.NexoCoreDatabase
import android.app.Application
import androidx.room.Room
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.fork.meeting.MeetingAuthorType
import io.github.mangi.nexo.fork.meeting.MeetingParticipantDraft
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.WorkflowStepKind
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [PosixAtomicFileRename::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotebookRepositoryTest {
    private val app get() = RuntimeEnvironment.getApplication() as Application
    private lateinit var db: NexoCoreDatabase
    private lateinit var repo: NotebookRepository
    private var now = 1_800_000_000_000L
    @Before fun setup() {
        File(app.filesDir, "independent-notepad").deleteRecursively()
        File(app.filesDir, "workflow-state").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(app, NexoCoreDatabase::class.java).build()
        repo = NotebookRepository(app, db) { now++ }
    }
    @After fun close() { db.close() }

    @Test fun composerRecordingRetainsItsSamplesAndAutomationNeverOverwritesOriginalText() = runBlocking {
        repo.initialize()
        val pcm = byteArrayOf(1, 2, 3, 4)
        val note = repo.saveComposerRecording(pcm)
        val file = note.attachments.single()
        assertArrayEquals(pcmToWav(pcm), repo.attachment(file).readBytes())
        assertEquals(file, repo.summaries("all", "", 60).first().single().recording)
        assertEquals(listOf(note), repo.autoCandidates(0L, null))
        val result = NotebookAutoResult("采购计划", listOf("待确认 · 买牛奶"))
        repo.applyAutoPlan(note, NotebookAutoPlan(result.summary, true, emptyList()), file, "买牛奶") { result }
        val organized = requireNotNull(repo.read(note.id))
        assertEquals(note.text, organized.text)
        assertEquals("买牛奶", organized.transcripts[file])
        assertEquals("买牛奶", repo.summaries("all", "", 60).first().single().preview)
        assertEquals(repo.folders().first().single { it.name == "归档" }.id, organized.folderId)
        assertEquals(result, repo.autoResult(note.id, organized.revision).first())
        assertTrue(repo.autoCandidates(0L, null).isEmpty())
    }

    @Test fun confirmedReminderCreatesOnlyOneNotificationTaskAcrossRetries() = runBlocking {
        val tasks = Room.inMemoryDatabaseBuilder(app, AgentTaskDatabase::class.java).build()
        try {
            val reminders = AutomationRepository(tasks)
            val future = System.currentTimeMillis() + 60_000
            val quote = "提醒我检查模板 {{task}}"
            assertTrue(reminders.createNotebookReminder("notebook-reminder-id", quote, future, "Asia/Singapore"))
            assertTrue(reminders.createNotebookReminder("notebook-reminder-id", quote, future, "Asia/Singapore"))
            assertFalse(reminders.createNotebookReminder("expired", quote, future - 120_000L, "Asia/Singapore"))
            val dao = tasks.agentTaskDao()
            val definition = dao.definitionsNow().single()
            val spec = AutomationSpec.parse(definition.policyJson)
            assertEquals(emptyList<String>(), spec.allowedTools)
            assertEquals(WorkflowStepKind.NOTIFY, spec.steps.single().kind)
            assertFalse(spec.steps.single().prompt.contains("{{"))
            assertEquals(future, dao.schedulesNow().single().nextRunAt)
        } finally { tasks.close() }
    }

    @Test fun interruptedRecordingRepairsOnlyItsOwnWavAndRecoversOnce() = runBlocking {
        val files = NotebookRecordingFiles(app)
        val draft = files.create(null, null, activate = true)
        val pcm = ByteArray(6400) { it.toByte() }
        try {
            // Simulate an abrupt exit after samples were written, before the length checkpoint.
            RandomAccessFile(files.audio(draft), "rw").use { wav ->
                wav.write(pcmToWav(ByteArray(0)))
                wav.write(pcm)
                wav.write(91)
            }
            repo.initialize()
            assertNull(repo.read(draft.noteId))
        } finally { files.deactivate(draft) }
        val bad = files.create(null, null)
        File(app.filesDir, "independent-notepad/recordings/${bad.id}.json").writeText("truncated journal")
        files.audio(bad).writeBytes(byteArrayOf(1, 2, 3))
        val badAudio = files.create(null, null)
        files.audio(badAudio).writeBytes(ByteArray(60))
        val empty = files.create(null, null)
        NotebookWavWriter(files.audio(empty)).close()

        assertEquals(1, repo.recoverRecordings())
        assertEquals(0, repo.recoverRecordings())
        val note = requireNotNull(repo.read(draft.noteId))
        assertEquals(listOf(draft.audioName), note.attachments)
        assertArrayEquals(pcm, notepadWavPcm(repo.attachment(draft.audioName).readBytes()))
        assertEquals(1, repo.summaries("all", "", 60).first().size)
        assertTrue(files.protectedAudioNames().containsAll(listOf(bad.audioName, badAudio.audioName)))
        assertFalse(files.audio(empty).exists())
    }

    @Test fun addingAudioWhileEditingKeepsTheSameNoteAndNewText() = runBlocking {
        repo.initialize()
        val base = repo.save(note("voice", "before recording")).entry
        val files = NotebookRecordingFiles(app)
        val draft = files.create(base.id, null)
        val pcm = ByteArray(6400) { (it % 127).toByte() }
        NotebookWavWriter(files.audio(draft)).use { it.append(pcm) }
        val recorded = requireNotNull(repo.completeRecording(draft))
        assertEquals(base.id, recorded.id)
        assertEquals(recorded, repo.completeRecording(draft))
        val saved = repo.save(base.copy(text = "edited while recording"), base = base)
        assertFalse(saved.conflictCopy)
        assertEquals(base.id, saved.entry.id)
        assertEquals(listOf(draft.audioName), saved.addedRecordings)
        assertTrue(saved.entry.text.startsWith("edited while recording"))
        assertEquals(listOf(draft.audioName), saved.entry.attachments)
        assertArrayEquals(pcm, notepadWavPcm(files.audio(draft).readBytes()))

        val discarded = files.create(null, null)
        NotebookWavWriter(files.audio(discarded)).use { it.append(pcm) }
        files.discard(discarded)
        repo.initialize()
        assertNull(repo.read(discarded.noteId))
        assertFalse(files.audio(discarded).exists())
        assertEquals(1, repo.summaries("all", "", 60).first().size)
    }

    @Test fun aiSearchFindsTermsBeyondPreviewWithoutSendingUnrelatedNotesOrAttachmentPaths() = runBlocking {
        repo.initialize()
        val wav = repo.saveAudio(pcmToWav(ByteArray(6400)))
        val match = repo.save(note("matched", "背景".repeat(500) +
            "\n试用期复盘要讨论逐月留存。\n[录音](notepad:$wav)").copy(attachments = listOf(wav),
            transcripts = mapOf(wav to "记录过的转写文字"))).entry
        repo.save(note("unrelated", "周末购物清单"))
        val deleted = repo.save(note("deleted", "逐月留存")).entry
        repo.mutate(setOf(deleted.id), "trash")
        val terms = notebookSearchTerms("帮我找关于逐月留存的笔记")
        var prompt = ""
        val coordinator = NotebookAiCoordinator(repo) { _, input, owner ->
            assertEquals("notebook-home", owner)
            prompt = input
            "匹配笔记"
        }
        val result = coordinator.generateHome(NotebookHomeAiAction.FIND, emptySet(), "帮我找关于逐月留存的笔记") {}
        assertEquals(listOf(match.id), result.sources.map { it.id })
        assertEquals(notebookAiInput(listOf(match), "帮我找关于逐月留存的笔记", terms), prompt)
        assertTrue(prompt.contains("讨论逐月留存"))
        assertTrue(prompt.contains("记录过的转写文字"))
        assertFalse(prompt.contains(wav))
        assertFalse(prompt.contains("周末购物清单"))
    }

    @Test fun meetingExportsRequireAnUnambiguousOriginBeforeAutomaticTransfer() = runBlocking(Dispatchers.IO) {
        val room = MeetingRepository.createRoom(app, "Test", MeetingParticipantDraft("lead", "Lead", "host"), emptyList())
        suspend fun host(text: String, restricted: Boolean?) {
            MeetingRepository.appendMessage(app, room, MeetingAuthorType.HOST, "lead", "Lead", text, onDeviceOnly = restricted)
        }
        suspend fun export(id: String, text: String) = repo.save(NotepadEntry(id, 1234, text, source = "meeting:$room")).entry
        host("ordinary", false)
        host("restricted", true)
        host("legacy", null)
        host("duplicate", false)
        host("duplicate", true)
        val prefix = "p".repeat(250_000)
        host(prefix + "tail", true)
        assertEquals(false, export("a", "ordinary").onDeviceOnly)
        assertEquals(true, export("b", "restricted").onDeviceOnly)
        assertNull(export("c", "legacy").onDeviceOnly)
        assertNull(export("d", "duplicate").onDeviceOnly)
        assertEquals(true, export("e", prefix).onDeviceOnly)
        // Handwritten content resembling an exported reply remains an independent note.
        repo.save(note("hand", "restricted"))
        repo.rememberEditor(null)
        assertEquals(setOf("a", "hand"), repo.autoCandidates(0, null).map { it.id }.toSet())
        assertEquals(listOf("hand"), repo.transferableSummaries("restricted", 20).first().map { it.id })
        assertTrue(repo.autoCandidates(0, "b").isEmpty())
    }

    @Test fun privateNoteKeepsRecordingsTranscriptsAndRestrictionAcrossDerivedCopies() = runBlocking {
        val audio = repo.saveAudio(pcmToWav(byteArrayOf(1, 2)))
        val original = repo.save(note("private", "original").copy(onDeviceOnly = true, attachments = listOf(audio),
            transcripts = mapOf(audio to "transcribed words"))).entry
        val changed = repo.save(original.copy(text = "edited"), retainVersion = true).entry
        val conflict = repo.save(original.copy(text = "stale")).entry
        val restored = repo.restoreVersion(original.id, repo.versions(original.id).single().id, changed.revision).entry
        val draft = repo.save(NotepadEntry("derived", 1234, "derived", source = "notepad:${original.id}")).entry
        repo.mutate(setOf(original.id), "trash")
        val journal = NotebookRecordingFiles(app)
        val recording = journal.create(original.id, null)
        val samples = byteArrayOf(3, 4)
        NotebookWavWriter(journal.audio(recording)).use { it.append(samples) }
        val fallback = requireNotNull(repo.completeRecording(recording))
        repo.rememberEditor(null)
        repo.mutate(setOf(original.id), "restore")
        for (entry in listOf(restored, conflict, draft, fallback)) {
            assertEquals(true, repo.read(entry.id)?.onDeviceOnly)
            assertTrue(repo.autoCandidates(0, entry.id).isEmpty())
        }
        assertTrue(repo.hasRestrictedAttachment(audio))
        assertTrue(repo.hasRestrictedAttachment(recording.audioName))
        assertEquals(original.text, restored.text)
        assertEquals(original.transcripts, restored.transcripts)
        assertArrayEquals(pcmToWav(samples), repo.attachment(recording.audioName).readBytes())
        assertArrayEquals(pcmToWav(byteArrayOf(1, 2)), repo.attachment(audio).readBytes())
    }

    @Test fun restrictedAudioStopsBeforeRemoteAsrOrReadingMissingFile() = runBlocking {
        SettingsDataStore.init(app)
        val previous = SpeechSettingsRepository.settings()
        val name = "00000000-0000-0000-0000-000000000001.wav"
        repo.save(note("private", "audio").copy(attachments = listOf(name), onDeviceOnly = true))
        try {
            for (provider in listOf(AsrProvider.QWEN_FILE, AsrProvider.QWEN_REALTIME)) {
                SpeechSettingsRepository.save(previous.copy(asr = provider))
                val error = runCatching { NotebookAi(app, repo).transcribe(name) }.exceptionOrNull()
                assertEquals("该录音只能使用本机转写", error?.message)
            }
        } finally {
            SpeechSettingsRepository.save(previous)
        }
    }

    @Test fun privateOnlySelectionStopsBeforeModelResolution() = runBlocking {
        val saved = repo.save(note("private", "original").copy(onDeviceOnly = true)).entry
        val ai = NotebookAi(app, repo)
        val controller = AgentRunController()
        try {
            val summary = runCatching {
                ai.generateHome(NotebookHomeAiAction.SUMMARY, setOf(saved.id), "", controller)
            }.exceptionOrNull()
            assertEquals("没有可处理的笔记", summary?.message)
            val extraction = runCatching { ai.extractStructured(setOf(saved.id), "", controller) }.exceptionOrNull()
            assertEquals("没有可提取的有效笔记", extraction?.message)
        } finally {
            controller.cancel()
        }
    }

    private fun note(id: String, text: String) = NotepadEntry(id, 1234, text)
}
