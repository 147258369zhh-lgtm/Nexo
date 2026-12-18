package io.github.mangi.nexo.agent.workflow

import android.app.Application
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WorkflowScopeRemovalTest {
    @Test fun activeObserverSeesRemovalAndOtherScopeKeepsItsState() = runBlocking {
        val store = GoalPlanNotepadStore.get(RuntimeEnvironment.getApplication())
        store.setMode("primary", WorkflowMode.PLAN)
        store.setMode("other", WorkflowMode.GOAL)
        val subscribed = CompletableDeferred<Unit>()
        val cleared = async {
            withTimeout(5000) {
                store.observeSnapshot("primary").onEach {
                    if (it.mode == WorkflowMode.PLAN) subscribed.complete(Unit)
                }.first { it.mode == WorkflowMode.CHAT }
            }
        }
        withTimeout(5000) { subscribed.await() }
        store.deleteScope("primary")
        assertEquals(WorkflowMode.CHAT, store.snapshot("primary").mode)
        assertEquals(WorkflowMode.GOAL, store.executionSnapshot("other").mode)
        assertEquals(store.snapshot("primary"), cleared.await())
    }
}
