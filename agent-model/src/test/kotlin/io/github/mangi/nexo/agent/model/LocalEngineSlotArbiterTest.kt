package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LocalEngineSlotArbiterTest {

    @Test
    fun coldInitStartsZeroProcessesAndZeroRam() {
        val events = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hosts = fakeHosts(events)
            val arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                processReaper = { events += "reap($it)" },
            )
            assertTrue(events.isEmpty())
            assertEquals(0, arbiter.state.value.activeProcessCount)
            assertEquals(0, arbiter.state.value.activeTextCount)
            assertEquals(0L, arbiter.state.value.estimatedRamBytes)
            assertNull(arbiter.state.value.activeText)
            assertNull(arbiter.state.value.activeEmbedding)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun strictSingleSlotEvictsAndReapsPriorTextEngineBeforeStartingNextAndOnSameEngineSwap() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val timer = ControllableTimer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hosts = fakeHosts(events)
            val arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                delayFn = timer::delay,
                processReaper = { events += "reap($it)" },
            )
            var maxObservedTextCount = 0
            fun checkInvariant() {
                maxObservedTextCount = maxOf(maxObservedTextCount, arbiter.state.value.activeTextCount)
                assertTrue("activeTextCount must stay <= 1", arbiter.state.value.activeTextCount <= 1)
            }

            arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "litert-a")
            checkInvariant()
            assertEquals(1, arbiter.state.value.activeTextCount)
            assertEquals("litert-a", arbiter.state.value.activeText?.recordId)

            arbiter.acquireText(LocalEngineKind.GGUF_TEXT, "gguf-a")
            checkInvariant()
            assertEquals(LocalEngineKind.GGUF_TEXT, arbiter.state.value.activeText?.kind)

            arbiter.acquireText(LocalEngineKind.MNN_TEXT, "mnn-a")
            checkInvariant()
            assertEquals(LocalEngineKind.MNN_TEXT, arbiter.state.value.activeText?.kind)

            assertEquals(
                listOf(
                    "litert.warmUp(litert-a)",
                    "litert.stop",
                    "reap(1001)",
                    "gguf.warmUp(gguf-a)",
                    "gguf.stop",
                    "reap(2001)",
                    "mnn.warmUp(mnn-a)",
                ),
                events.toList(),
            )
            assertEquals(1, maxObservedTextCount)

            // Same-engine model swap also evicts + reaps old PID strictly before loading replacement.
            events.clear()
            arbiter.acquireText(LocalEngineKind.MNN_TEXT, "mnn-b")
            checkInvariant()
            assertEquals(
                listOf("mnn.stop", "reap(3001)", "mnn.warmUp(mnn-b)"),
                events.toList(),
            )
            assertEquals("mnn-b", arbiter.state.value.activeText?.recordId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun idleAutoReleaseReapsTextAndEmbeddingDownToZeroAndBeginUsePausesTimer() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val timer = ControllableTimer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hosts = fakeHosts(events)
            val arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                delayFn = timer::delay,
                processReaper = { events += "reap($it)" },
            )

            arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "litert-1", idleTimeoutMs = 60_000L)
            arbiter.acquireEmbedding("embed-1", idleTimeoutMs = 30_000L)
            assertEquals(2, arbiter.state.value.activeProcessCount)
            assertTrue(arbiter.state.value.estimatedRamBytes > 0L)

            // Wait until both idle timers are registered.
            timer.awaitPendingCount(2)

            // beginUse pauses text timer; firing embedding timer releases only embedding.
            arbiter.beginUse(LocalEngineKind.LITERT_TEXT, "litert-1")
            timer.awaitPendingCount(1) // text timer cancelled, embedding timer remains
            assertTrue(timer.fireNext())
            withTimeout(2_000) { arbiter.state.first { it.activeEmbedding == null } }
            assertEquals(1, arbiter.state.value.activeProcessCount)
            assertEquals("litert-1", arbiter.state.value.activeText?.recordId)
            assertTrue(events.contains("embedding.stop"))
            assertTrue(events.contains("reap(4001)"))

            // endUse re-arms text idle timer; firing it brings processes & RAM back to 0.
            arbiter.endUse(LocalEngineKind.LITERT_TEXT, "litert-1", idleTimeoutMs = 60_000L)
            timer.awaitPendingCount(1)
            assertTrue(timer.fireNext())
            withTimeout(2_000) { arbiter.state.first { it.activeProcessCount == 0 } }
            assertEquals(0, arbiter.state.value.activeProcessCount)
            assertEquals(0L, arbiter.state.value.estimatedRamBytes)
            assertTrue(events.contains("litert.stop"))
            assertTrue(events.contains("reap(1001)"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun exclusiveVoiceReservationEvictsAllEnginesAndBlocksWarmupUntilReleased() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val timer = ControllableTimer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hosts = fakeHosts(events)
            val arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                delayFn = timer::delay,
                processReaper = { events += "reap($it)" },
            )
            arbiter.acquireText(LocalEngineKind.GGUF_TEXT, "gguf-1")
            arbiter.acquireEmbedding("embed-1")
            assertEquals(2, arbiter.state.value.activeProcessCount)

            val lease = arbiter.reserveVoice(
                ownerId = "live-voice-call",
                mode = LocalVoiceSlotMode.EXCLUSIVE,
                estimatedRamBytes = 250_000_000L,
            )
            assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)
            assertEquals(0, arbiter.state.value.activeProcessCount)
            assertEquals(250_000_000L, arbiter.state.value.estimatedRamBytes)
            assertTrue(events.contains("gguf.stop"))
            assertTrue(events.contains("reap(2001)"))
            assertTrue(events.contains("embedding.stop"))
            assertTrue(events.contains("reap(4001)"))

            // Both automatic and foreground text warmups are blocked while EXCLUSIVE lease is active.
            try {
                arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "litert-blocked", NativeLaunchKind.AUTOMATIC)
                fail("Expected VOICE_SLOT_RESERVED rejection")
            } catch (rejected: LocalEngineSlotRejectedException) {
                assertEquals("VOICE_SLOT_RESERVED", rejected.code)
            }

            arbiter.releaseVoice(lease)
            assertFalse(arbiter.state.value.hasExclusiveVoiceReservation)
            assertEquals(0L, arbiter.state.value.estimatedRamBytes)

            // Warmup succeeds immediately after lease release.
            val loaded = arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "litert-ok")
            assertEquals("litert-ok", loaded.recordId)
            assertEquals(1, arbiter.state.value.activeProcessCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cooperativeVoiceCoexistsWithTextEvictsEmbeddingUnderTightMemoryAndShieldsVoiceDuringRelief() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val timer = ControllableTimer()
        var tightMemory = false
        var lowMemory = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hosts = fakeHosts(events)
            val arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                delayFn = timer::delay,
                isTightMemory = { tightMemory },
                isLowMemory = { lowMemory },
                processReaper = { events += "reap($it)" },
                onVoiceEvict = { level, _ -> events += "voice.evict($level)" },
            )
            arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "litert-1")
            arbiter.acquireEmbedding("embed-1")
            tightMemory = true

            val lease = arbiter.reserveVoice(
                ownerId = "tts-speaker",
                mode = LocalVoiceSlotMode.COOPERATIVE,
                estimatedRamBytes = 150_000_000L,
            )
            // Tight memory evicted embedding while keeping 1 text engine + cooperative voice lease.
            assertNull(arbiter.state.value.activeEmbedding)
            assertEquals("litert-1", arbiter.state.value.activeText?.recordId)
            assertEquals(1, arbiter.state.value.voiceReservations.size)
            assertTrue(events.contains("embedding.stop"))

            // Under low memory while cooperative voice is reserved, active voice is shielded.
            events.clear()
            lowMemory = true
            arbiter.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, critical = false)
            assertFalse(events.any { it.startsWith("voice.evict") })
            assertTrue(events.contains("litert.releaseForMemory(false)"))

            arbiter.releaseVoice(lease)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun memoryPressureFollowsStrictEmbeddingThenIdleVoiceThenTextOrderAndCloudSwitchReleasesIdleText() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val timer = ControllableTimer()
        var lowMemory = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hosts = fakeHosts(events)
            val arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                delayFn = timer::delay,
                isTightMemory = { false },
                isLowMemory = { lowMemory },
                processReaper = { events += "reap($it)" },
                onVoiceEvict = { level, _ -> events += "voice.evict($level)" },
            )
            arbiter.acquireText(LocalEngineKind.MNN_TEXT, "mnn-1")
            arbiter.acquireEmbedding("embed-1")
            events.clear()

            arbiter.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, critical = true)
            assertEquals(
                listOf(
                    "embedding.stop",
                    "reap(4001)",
                    "voice.evict(${ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL})",
                    "mnn.releaseForMemory(true)",
                    "reap(3001)",
                ),
                events.toList(),
            )
            assertEquals(0, arbiter.state.value.activeProcessCount)

            // Switching primary to a cloud model releases idle local text engine + reaps PID.
            events.clear()
            lowMemory = false
            arbiter.acquireText(LocalEngineKind.GGUF_TEXT, "gguf-cloud-test")
            assertEquals(1, arbiter.state.value.activeProcessCount)
            arbiter.onPrimaryModelChanged(isLocalBuiltIn = false, providerId = "openai")
            assertEquals(0, arbiter.state.value.activeProcessCount)
            assertEquals(0L, arbiter.state.value.estimatedRamBytes)
            assertTrue(events.contains("gguf.stop"))
            assertTrue(events.contains("reap(2001)"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun android14BackgroundUiHiddenAndCriticalPressureHonorThresholdsAndIncludeExclusiveWithoutDeadlock() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val timer = ControllableTimer()
        var tightMemory = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hosts = fakeHosts(events)
            lateinit var arbiter: LocalEngineSlotArbiter
            arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                delayFn = timer::delay,
                isTightMemory = { tightMemory },
                isLowMemory = { false }, // Simulates 16GB Android 14-17 device where MemoryInfo.lowMemory stays false.
                processReaper = { events += "reap($it)" },
                onVoiceEvict = { level, includeExclusive ->
                    events += "voice.evict($level,$includeExclusive)"
                    // Verify onVoiceEvict executes outside slotMutex: re-entering arbiter must NOT deadlock.
                    arbiter.releaseVoiceByOwner("voice-owner")
                },
            )

            // TRIM_MEMORY_UI_HIDDEN when RAM is plentiful evicts idle embedding but keeps warm text.
            arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "litert-1")
            arbiter.acquireEmbedding("embed-1")
            events.clear()
            arbiter.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, critical = false)
            assertNull(arbiter.state.value.activeEmbedding)
            assertEquals("litert-1", arbiter.state.value.activeText?.recordId)
            assertTrue(events.contains("embedding.stop"))
            assertFalse(events.any { it.startsWith("litert.releaseForMemory") })

            // TRIM_MEMORY_BACKGROUND evicts idle embedding, idle voice, and idle text even when lowMemory == false.
            arbiter.acquireEmbedding("embed-2")
            events.clear()
            withTimeout(2_000) {
                arbiter.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, critical = false)
            }
            assertEquals(0, arbiter.state.value.activeProcessCount)
            assertTrue(events.contains("embedding.stop"))
            assertTrue(events.contains("voice.evict(${ComponentCallbacks2.TRIM_MEMORY_BACKGROUND},false)"))
            assertTrue(events.contains("litert.releaseForMemory(false)"))

            // Critical pressure with includeExclusive=true evicts EXCLUSIVE voice reservation and busy text even when lowMemory == false.
            arbiter.acquireText(LocalEngineKind.GGUF_TEXT, "gguf-busy")
            (hosts[LocalEngineKind.GGUF_TEXT] as FakeLocalEngineHost).busyFlag = true
            arbiter.reserveVoice("voice-owner", LocalVoiceSlotMode.COOPERATIVE, estimatedRamBytes = 64_000_000L)
            events.clear()
            withTimeout(2_000) {
                arbiter.onMemoryPressure(
                    level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
                    critical = true,
                    includeExclusive = true,
                )
            }
            assertTrue(events.contains("voice.evict(${ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL},true)"))
            assertTrue(events.contains("gguf.releaseForMemory(true)"))
            assertTrue(events.contains("reap(2001)"))
            assertTrue(arbiter.state.value.voiceReservations.isEmpty())
            assertEquals(0, arbiter.state.value.activeProcessCount)

            // TRIM_MEMORY_UI_HIDDEN under tight memory also evicts idle text.
            tightMemory = true
            (hosts[LocalEngineKind.GGUF_TEXT] as FakeLocalEngineHost).busyFlag = false
            arbiter.acquireText(LocalEngineKind.GGUF_TEXT, "gguf-tight")
            events.clear()
            arbiter.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, critical = false)
            assertEquals(0, arbiter.state.value.activeProcessCount)
            assertTrue(events.contains("gguf.releaseForMemory(false)"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hungHostStopTimesOutInternallyAndAlwaysReapsCapturedPid() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hungHost = FakeLocalEngineHost(LocalEngineKind.LITERT_TEXT, "litert", 5000, 500_000_000L, events).apply {
                hangOnStop = true
            }
            val hosts = fakeHosts(events).toMutableMap().apply {
                put(LocalEngineKind.LITERT_TEXT, hungHost)
            }
            val arbiter = LocalEngineSlotArbiter(
                hosts = hosts,
                scope = scope,
                processReaper = { events += "reap($it)" },
                stopHostTimeoutMs = 100L,
            )
            arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "hung-model")
            assertEquals(5001, arbiter.activeHostPid(LocalEngineKind.LITERT_TEXT, "hung-model"))
            events.clear()

            withTimeout(2_000) {
                arbiter.stop(LocalEngineKind.LITERT_TEXT, "hung-model")
            }
            assertTrue("Captured PID must be reaped even when host.stop() hangs", events.contains("reap(5001)"))
            assertNull(arbiter.state.value.activeText)
        } finally {
            scope.cancel()
        }
    }

    private fun fakeHosts(events: CopyOnWriteArrayList<String>): Map<LocalEngineKind, LocalEngineHost> = mapOf(
        LocalEngineKind.LITERT_TEXT to FakeLocalEngineHost(LocalEngineKind.LITERT_TEXT, "litert", 1000, 500_000_000L, events),
        LocalEngineKind.GGUF_TEXT to FakeLocalEngineHost(LocalEngineKind.GGUF_TEXT, "gguf", 2000, 600_000_000L, events),
        LocalEngineKind.MNN_TEXT to FakeLocalEngineHost(LocalEngineKind.MNN_TEXT, "mnn", 3000, 700_000_000L, events),
        LocalEngineKind.EMBEDDING to FakeLocalEngineHost(LocalEngineKind.EMBEDDING, "embedding", 4000, 200_000_000L, events),
    )

    private class FakeLocalEngineHost(
        override val kind: LocalEngineKind,
        private val tag: String,
        private val pidBase: Int,
        private val ramBytes: Long,
        private val events: CopyOnWriteArrayList<String>,
    ) : LocalEngineHost {
        private val mutableStatus = MutableStateFlow(LocalEngineStatus(kind))
        override val status: StateFlow<LocalEngineStatus> = mutableStatus.asStateFlow()
        private var currentRecordId: String? = null
        private var currentPid: Int? = null
        private var pidSeq = 0
        var busyFlag = false
        var hangOnStop = false

        override fun activeRecordId(): String? = currentRecordId
        override fun activeHostPid(): Int? = currentPid
        override fun isBusy(): Boolean = busyFlag
        override fun idleTimeoutMs(): Long = 60_000L
        override fun estimatedRamBytes(recordId: String?): Long = if (recordId != null) ramBytes else 0L

        override suspend fun warmUp(recordId: String, launchKind: NativeLaunchKind): LocalEngineStatus {
            events += "$tag.warmUp($recordId)"
            currentRecordId = recordId
            currentPid = pidBase + (++pidSeq)
            val next = LocalEngineStatus(
                kind = kind,
                phase = LocalEnginePhase.READY,
                recordId = recordId,
                hostPid = currentPid,
                estimatedRamBytes = ramBytes,
            )
            mutableStatus.value = next
            return next
        }

        override suspend fun stop(recordId: String?) {
            if (currentRecordId == null) return
            if (recordId != null && currentRecordId != recordId) return
            events += "$tag.stop"
            if (hangOnStop) awaitCancellation()
            currentRecordId = null
            currentPid = null
            mutableStatus.value = LocalEngineStatus(kind, phase = LocalEnginePhase.STOPPED)
        }

        override suspend fun releaseForMemory(critical: Boolean) {
            events += "$tag.releaseForMemory($critical)"
            if (critical || !busyFlag) {
                currentRecordId = null
                currentPid = null
                mutableStatus.value = LocalEngineStatus(kind, phase = LocalEnginePhase.STOPPED)
            }
        }
    }

    private class ControllableTimer {
        private data class Entry(val durationMs: Long, val gate: CompletableDeferred<Unit> = CompletableDeferred())
        private val pending = CopyOnWriteArrayList<Entry>()
        private val pendingCount = MutableStateFlow(0)

        suspend fun delay(ms: Long) {
            val entry = Entry(ms)
            pending += entry
            pendingCount.value = pending.size
            try {
                entry.gate.await()
            } finally {
                pending.remove(entry)
                pendingCount.value = pending.size
            }
        }

        suspend fun awaitPendingCount(count: Int) {
            withTimeout(2_000) { pendingCount.first { it == count } }
        }

        fun fireNext(): Boolean {
            val next = pending.firstOrNull { !it.gate.isCompleted } ?: return false
            return next.gate.complete(Unit)
        }
    }
}
