package io.github.mangi.nexo.ui.components

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.mangi.nexo.agent.runtime.RunUserInput
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.ui.screens.control.LocalRunInputDock
import io.github.mangi.nexo.ui.screens.control.RunInputDockState
import io.github.mangi.nexo.ui.screens.control.RunUserInputHost
import io.github.mangi.nexo.ui.screens.memory.MemoryLearningPresentationTest.Panel
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationQuestionReturnTest {
    @Test
    fun chatCardReopensTheDraftOnlyInItsOwnConversationAndShowsTheSubmittedChoice() {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        val chat = "chat-${UUID.randomUUID()}"
        val current = mutableStateOf(chat)
        val request = RunRequest(
            RunId("run-$chat"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), SessionId(chat),
        )
        val controller = AgentRunController().apply { bindConversationId(chat) }
        val form = JSONObject("""{"questions":[{"id":"sort","question":"如何分组？","options":["按日期","按地点","不分组"]}]}""")
        NexoExecutionStore(context).use { store ->
            val recorder = NexoExecutionRecorder(store, request)
            recorder.bindController(controller)
            recorder.start()
            runBlocking {
                val task = async(Dispatchers.IO) {
                    RuntimeInvocationScope.withControllerSuspend(controller) {
                        RunUserInput.executeSuspend(context, form)
                    }
                }
                try {
                    val dock = RunInputDockState()
                    Panel {
                        val fields = rememberSaveableStateHolder()
                        CompositionLocalProvider(LocalRunInputDock provides dock) {
                            ConversationDecisionProvider(current.value, visible = true) {
                                rememberDecisionCards(emptyList(), false, false, null)?.Render(null)
                            }
                            RunUserInputHost(conversationId = current.value, fields = fields)
                        }
                    }.use { panel ->
                        panel.click("按地点")
                        panel.click("稍后回答")
                        panel.await { "继续选择" in panel.texts() && "确认并继续" !in panel.texts() }
                        current.value = "other-$chat"
                        panel.await { "继续选择" !in panel.texts() && "如何分组？" !in panel.texts() }
                        assertFalse(task.isCompleted)
                        current.value = chat
                        panel.click("继续选择")
                        // No second choice here. The original selection must survive the round trip.
                        panel.click("确认并继续")
                        panel.await { "已回答" in panel.texts() && "继续选择" !in panel.texts() }
                        val result = withTimeout(5000) { task.await() }
                        val answer = result.getJSONArray("answers").getJSONObject(0)
                        assertEquals("sort", answer.getString("id"))
                        assertEquals(listOf("opt_2"), answer.getJSONArray("selected_ids").let {
                            List(it.length(), it::getString)
                        })
                        assertEquals(1, panel.texts().count { it == "如何分组？: 按地点" })
                    }
                    recorder.finish(AgentRuntimeWire.RunResult(request.runId.value, true, "done"), false)
                } finally {
                    controller.cancel()
                    task.cancelAndJoin()
                }
            }
        }
    }
}
