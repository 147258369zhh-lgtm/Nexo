package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RunInputConversationStateTest {
    @Test fun minimizedQuestionCanBeRestoredAndAnsweredOnOriginalRun() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        val session = "session-${UUID.randomUUID()}"
        val run = RunRequest(RunId("run-${UUID.randomUUID()}"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), SessionId(session))
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController()
            controller.bindConversationId(session)
            val recorder = NexoExecutionRecorder(store, run)
            recorder.bindController(controller)
            recorder.start()
            val task = async(Dispatchers.IO) {
                RuntimeInvocationScope.withControllerSuspend(controller) {
                    RunUserInput.executeSuspend(context, JSONObject().put("question", "Continue?"))
                }
            }
            try {
                val input = withTimeout(5000) { RunUserInput.observeConversation(session).first { it.isNotEmpty() }.single() }
                val id = input.part.requestId
                assertNull(input.part.deadlineAtMillis)
                assertTrue(RunUserInput.minimize(id))
                assertTrue(id in RunUserInput.minimized.value)
                assertTrue(RunUserInput.observeConversation("other-session").first().isEmpty())
                assertFalse(task.isCompleted)
                assertTrue(RunUserInput.expand(id))
                assertTrue(RunUserInput.answer(id, "yes"))
                assertEquals("yes", withTimeout(5000) { task.await() }.getString("answer"))
                assertFalse(id in RunUserInput.minimized.value)
                recorder.finish(AgentRuntimeWire.RunResult(run.runId.value, true, "done"), false)
            } finally {
                controller.cancel()
                task.cancelAndJoin()
            }
        }
    }

    @Test fun twoConversationsKeepIndependentWaitersAndSkipReleasesOnlyItsOwner() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        val suffix = UUID.randomUUID().toString()
        val sessions = listOf("first-$suffix", "second-$suffix")
        NexoExecutionStore(context).use { store ->
            val controllers = sessions.map { session ->
                val run = RunRequest(RunId("run-$session"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), SessionId(session))
                AgentRunController().also { controller ->
                    controller.bindConversationId(session)
                    NexoExecutionRecorder(store, run).also { recorder ->
                        recorder.bindController(controller)
                        recorder.start()
                    }
                }
            }
            val tasks = controllers.map { controller ->
                async(Dispatchers.IO) {
                    RuntimeInvocationScope.withControllerSuspend(controller) {
                        RunUserInput.executeSuspend(context, JSONObject().put("question", "Continue?"))
                    }
                }
            }
            try {
                val inputs = sessions.map { session ->
                    withTimeout(5000) { RunUserInput.observeConversation(session).first { it.isNotEmpty() }.single() }
                }
                assertTrue(RunUserInput.minimize(inputs[0].part.requestId))
                assertFalse(inputs[1].part.requestId in RunUserInput.minimized.value)
                assertTrue(RunUserInput.decline(inputs[0].part.requestId))
                assertEquals("INPUT_DECLINED", withTimeout(5000) { tasks[0].await() }.getString("code"))
                assertFalse(tasks[1].isCompleted)
                assertTrue(RunUserInput.cancel(inputs[1].part.requestId))
                assertEquals("INPUT_CANCELLED", withTimeout(5000) { tasks[1].await() }.getString("code"))
            } finally {
                controllers.forEach { it.cancel() }
                tasks.forEach { it.cancelAndJoin() }
            }
        }
    }

}
