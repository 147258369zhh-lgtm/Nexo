package io.github.zhh_lgtm.nexo.run

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatRunStartupPolicyTest {
    private fun run(lease: Boolean = true, saved: Boolean = true,
        prepare: ChatRunStartupPolicy.Dispatch.(MutableList<String>) -> Unit): List<String> = runBlocking {
        val events = mutableListOf<String>()
        lateinit var observed: Job
        ChatRunStartupPolicy.start(this, Dispatchers.Unconfined, { observed = it; events.add("observe") },
            { events.add("acquire"); lease }, { events.add("release") }, { events.add("denied") },
            { events.add("save"); saved }, { events.add("save-failed") },
            { _, requested -> events.add("failure:$requested") }) { prepare(events) }
        observed.join()
        events
    }

    @Test fun deniedLeaseNeverEntersPreparationAndIsNotReleased() {
        assertEquals(listOf("observe", "acquire", "denied"), run(lease = false) { error("unexpected") })
    }

    @Test fun failedSaveNeverDispatchesAndReleasesTheLease() {
        assertEquals(listOf("observe", "acquire", "save", "save-failed", "release"), run(saved = false) { error("unexpected") })
    }

    @Test fun stoppedControllerIsCheckedBeforeDispatchAndCancellationDoesNotSettle() {
        assertEquals(listOf("observe", "acquire", "save", "release"), run { events ->
            toRuntime({ throw CancellationException() }) { events.add("dispatch") }
        })
    }

    @Test fun exceptionsBeforeAndAfterDispatchHaveDifferentReplaySemantics() {
        val before = run { toRuntime({ error("stopped") }) { error("unexpected dispatch") } }
        val after = run { toRuntime({}) { error("lost acknowledgement") } }
        assertEquals(listOf("observe", "acquire", "save", "failure:false", "release"), before)
        assertEquals(listOf("observe", "acquire", "save", "failure:true", "release"), after)
    }
}
