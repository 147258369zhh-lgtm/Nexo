package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.*
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LocalInferenceSchedulerTest {
    @Test fun stoppingModelBlocksQueuedOwnerBeforeItsCancellationCallbackRuns() = runBlocking {
        val scheduler = LocalInferenceScheduler()
        val first = RunLifecycle().apply { pause() }
        val second = RunLifecycle().apply { pause() }
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        first.register {
            entered.complete(Unit)
            release.await(5, TimeUnit.SECONDS)
        }
        val jobs = listOf(first, second).map { owner ->
            async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    scheduler.executeSuspend(owner, WorkloadType.USER_TASK, "stopping") {
                        fail("Native work entered after the stop barrier")
                    }
                }
            }
        }
        val stopping = async(Dispatchers.IO) { scheduler.stopModel("stopping").use { } }
        try {
            withTimeout(2_000) { entered.await() }
            second.resume()
            val failure = withTimeout(2_000) { jobs.last().await() }.exceptionOrNull()
            assertTrue(failure is AgentRunCancelledException)
            assertFalse(second.isCancelled)
        } finally {
            release.countDown()
            stopping.await()
            jobs.awaitAll()
        }
        assertEquals(0, scheduler.snapshot().getJSONArray("queued").length())
    }

    @Test fun cancelledCoroutineCannotEnterNativeWorkEvenWithAnEmptyQueue() = runBlocking {
        val scheduler = LocalInferenceScheduler()
        var entered = false
        val job = launch {
            currentCoroutineContext().cancel()
            scheduler.executeSuspend(RunLifecycle(), WorkloadType.USER_TASK) { entered = true }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(entered)
        assertFalse(scheduler.foregroundBusy())
        assertEquals(0, scheduler.snapshot().getJSONArray("queued").length())
    }

    @Test fun pausedForegroundDoesNotPreemptRunningMaintenanceUntilResumed() = runBlocking {
        val scheduler = LocalInferenceScheduler()
        val owner = RunLifecycle()
        val foreground = RunLifecycle().apply { pause() }
        val entered = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        val maintenance = async {
            scheduler.executeSuspend(owner, WorkloadType.NIGHTLY_CONSOLIDATION) {
                owner.register { stop.complete(Unit) }.use {
                    entered.complete(Unit)
                    stop.await()
                }
            }
        }
        try {
            withTimeout(2_000) { entered.await() }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                scheduler.executeSuspend(foreground, WorkloadType.FOREGROUND_CHAT) { "ready" }
            }
            assertFalse(owner.isCancelled)
            assertEquals(1, scheduler.snapshot().getJSONArray("queued").length())
            foreground.resume()
            assertEquals("ready", withTimeout(2_000) { waiting.await() })
            assertTrue(owner.abortFailure is AgentModelFailure)
        } finally {
            stop.complete(Unit)
            foreground.cancel()
            maintenance.cancelAndJoin()
        }
    }

    @Test fun pressureDefersMaintenanceWithoutEnteringNativeCodeButKeepsForegroundUsable() {
        for (pressure in listOf(ResourcePressure(lowMemory = true), ResourcePressure(batterySaver = true), ResourcePressure(thermalThrottled = true))) {
            val scheduler = LocalInferenceScheduler { pressure }
            val blocked = assertThrows(AgentModelFailure::class.java) {
                scheduler.execute(controller("background", RunSource.NOTE_CONSOLIDATION), WorkloadType.NIGHTLY_CONSOLIDATION) { fail("Native code must not run") }
            }
            assertEquals("RESOURCE_YIELD", blocked.code)
            assertEquals("ready", scheduler.execute(controller("foreground", RunSource.CHAT), WorkloadType.FOREGROUND_CHAT) { "ready" })
            assertEquals(0, scheduler.snapshot().getJSONArray("queued").length())
        }
    }

    @Test fun pressureChangesCancelBackgroundResourcesWithoutAUserCancellation() = runBlocking {
        var pressure = ResourcePressure()
        val scheduler = LocalInferenceScheduler { pressure }
        val entered = CountDownLatch(1); val released = CountDownLatch(1)
        val background = controller("maintenance", RunSource.NOTE_CONSOLIDATION)
        val work = async(Dispatchers.IO) { runCatching {
            scheduler.execute(background, WorkloadType.NIGHTLY_CONSOLIDATION) {
                val binding = background.register { released.countDown() }
                try { entered.countDown(); check(released.await(3, TimeUnit.SECONDS)); background.throwIfStopped() }
                finally { binding.close() }
            }
        } }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            pressure = ResourcePressure(lowMemory = true); scheduler.pressureChanged()
            assertTrue(withTimeout(3000) { work.await() }.exceptionOrNull() is AgentModelFailure)
            assertFalse(background.isUserCancelled)
        } finally { background.cancel(); work.cancelAndJoin() }
    }

    private fun controller(id: String, source: RunSource) = RunLifecycle().also {
        it.bindExecutionIdentity(RunRequest(RunId(id), source, RunMode.TASK, HostId("native-android")))
    }

    @Test fun stoppingOneModelCancelsActiveAndQueuedOwnersWithoutStoppingAnotherModel() = runBlocking {
        val scheduler = LocalInferenceScheduler()
        val active = controller("active", RunSource.CHAT)
        val queued = controller("queued", RunSource.CHAT)
        val other = controller("other", RunSource.CHAT)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val running = async(Dispatchers.IO) { runCatching { scheduler.execute(active, WorkloadType.FOREGROUND_CHAT, "one") {
            val binding = active.register { release.countDown() }
            try { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); active.throwIfStopped() }
            finally { binding.close() }
        } } }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val waiting = async(Dispatchers.IO) { runCatching { scheduler.execute(queued, WorkloadType.FOREGROUND_CHAT, "one") { fail("Stopped queue must not execute") } } }
        val separate = async(Dispatchers.IO) { scheduler.execute(other, WorkloadType.FOREGROUND_CHAT, "two") { "other result" } }
        try {
            withTimeout(2_000) { while (scheduler.snapshot().getJSONArray("queued").length() < 2) delay(5) }
            scheduler.stopModel("one").use {
                assertTrue(withTimeout(2_000) { running.await() }.isFailure)
                assertTrue(withTimeout(2_000) { waiting.await() }.isFailure)
                assertEquals("other result", withTimeout(2_000) { separate.await() })
                assertFalse(other.isCancelled)
                assertThrows(IllegalStateException::class.java) {
                    scheduler.execute(controller("blocked", RunSource.CHAT), WorkloadType.FOREGROUND_CHAT, "one") { fail("Stop barrier must reject") }
                }
            }
            assertEquals("restarted", scheduler.execute(controller("restart", RunSource.CHAT), WorkloadType.FOREGROUND_CHAT, "one") { "restarted" })
        } finally { release.countDown(); active.cancel(); queued.cancel(); other.cancel(); running.cancelAndJoin(); waiting.cancelAndJoin(); separate.cancelAndJoin() }
    }
}
