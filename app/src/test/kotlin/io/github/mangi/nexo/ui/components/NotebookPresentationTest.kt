package io.github.mangi.nexo.ui.components

import io.github.mangi.nexo.storage.NexoCoreDatabase
import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.mangi.nexo.agent.workflow.*
import io.github.mangi.nexo.ui.screens.memory.MemoryLearningPresentationTest.Panel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w320dp-h720dp-xhdpi",
    shadows = [PosixAtomicFileRename::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotebookPresentationTest {
    @After fun closeDatabase() = NexoCoreDatabase.closeForTests()

    @Test fun doubleColumnCardsKeepEqualBoundsAndVoicePlaybackWithDifferentPreviews() {
        val repository = NotebookRepository(RuntimeEnvironment.getApplication())
        val short = NotebookSummary("a", "短记", "", 1234, null, false, null, 1, 0, null)
        val voice = short.copy(id = "b", title = "长标题".repeat(12), preview = "正文".repeat(72),
            pinned = true, attachmentCount = 2, recording = "sample.wav")
        val sizes = mutableMapOf<String, IntSize>()
        var played: String? = null
        Panel(fontScale = 1.15f) {
            Row {
                for (note in listOf(short, voice)) {
                    Box(Modifier.weight(1f).onSizeChanged { sizes[note.id] = it }) {
                        NotebookCard(note, uniformHeight = true, selected = false, repository = repository,
                            onClick = {}, onLongClick = {}, allowPlayback = true, playing = null, onPlay = { played = it })
                    }
                }
            }
        }.use { panel ->
            panel.await { sizes.size == 2 && "播放语音笔记" in panel.descriptions() }
            assertTrue(sizes.getValue(short.id).height > 0)
            assertEquals(sizes.getValue(short.id).height, sizes.getValue(voice.id).height)
            assertTrue(kotlin.math.abs(sizes.getValue(short.id).width - sizes.getValue(voice.id).width) <= 1)
            panel.clickDescription("播放语音笔记")
            assertEquals(voice.recording, played)
        }
    }

    @Test fun manualSaveReturnsToHomeAndTheNoteReopensAtLargeFont() {
        Panel(dark = true, fontScale = 1.4f) {
            IndependentNotepadDialog(LocalContext.current, onDismiss = {})
        }.use { panel ->
            panel.await { "录音记笔记" in panel.descriptions() }
            panel.capture("notebook-home-narrow-dark")
            panel.clickDescription("手动新建笔记")
            panel.await { listOf("完成", "图片", "拍照", "附件").all { it in panel.texts() } }
            panel.editFirstTextField("下周采买清单")
            panel.capture("notebook-editor-narrow-dark")
            panel.click("完成")
            panel.await { "下周采买清单" in panel.texts() && "录音记笔记" in panel.descriptions() }
            panel.click("下周采买清单")
            panel.await { "完成" in panel.texts() && "录音记笔记" !in panel.descriptions() }
            panel.click("完成")
            panel.await { "录音记笔记" in panel.descriptions() }
            panel.clickDescription("AI 提取")
            panel.await { listOf("笔记智能中枢", "查找笔记", "整理与总结", "提取待办").all { it in panel.texts() } }
            panel.capture("notebook-ai-narrow-dark")
        }
    }

    @Test fun resultPreviewOpensItsSourceAndSavesOnlyOnExplicitAction() {
        val app = RuntimeEnvironment.getApplication()
        val repository = NotebookRepository(app)
        val original = runBlocking {
            repository.initialize()
            repository.save(NotepadEntry("source:note", 1234, "原始记录", title = "来源标题")).entry
                .also { repository.rememberEditor(null) }
        }
        val result = NotebookAiResult("整理结果", listOf(NotebookAiSource(original.id, original.title)))
        var opened: String? = null
        var saved: NotepadEntry? = null
        Panel {
            val model: NotebookEditorState = viewModel()
            val scope = rememberCoroutineScope()
            Column(Modifier.fillMaxSize()) {
                NotebookHomeAiPage("", {}, 1, false, {}, emptyList(), setOf(original.id), {}, {}, false, result, false,
                    {}, {}, {}, { opened = it }, { value ->
                        scope.launch { saved = model.saveAiDraft(value, "整理草稿") }
                    })
            }
        }.use { panel ->
            panel.scrollUntil("[1] 来源标题")
            panel.click("[1] 来源标题")
            assertEquals(original.id, opened)
            assertNull(saved)
            panel.scrollUntil("另存为笔记")
            panel.click("另存为笔记")
            panel.await { saved != null }
            val draft = requireNotNull(saved)
            assertNotEquals(original.id, draft.id)
            assertEquals(result.sources, notebookSourceLinks(draft.text))
            assertTrue(draft.text.startsWith(result.content))
            assertEquals(original, runBlocking { repository.read(original.id) })
        }
    }

    @Test fun conversationNotepadDrawerRendersUnifiedHeaderChipsAndFooterActions() {
        Panel(dark = false, fontScale = 1.2f) {
            NexoNotepadDialog(
                context = LocalContext.current,
                scopeId = "test-notepad-drawer-scope",
                onDismiss = {},
            )
        }.use { panel ->
            panel.await {
                listOf("会话记事本", "整理", "总结", "生成计划", "执行", "关闭", "保存").all { it in panel.texts() }
            }
        }
    }
}
