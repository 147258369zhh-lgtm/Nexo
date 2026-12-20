package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.agent.model.LocalEngineSlotArbiter
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalSpeechReservationTest {
    private object Host : LocalSpeechHost {
        override val applicationVersion = "1/1"
        override lateinit var arbiter: LocalEngineSlotArbiter
        override fun initialize(context: Context) = Unit
        override fun record(recordId: String): LocalModelRecord? = null
        override fun artifactFile(context: Context, record: LocalModelRecord) = error("No native model expected")
    }

    private fun CoroutineScope.installArbiter(tight: () -> Boolean = { false }): LocalEngineSlotArbiter {
        Host.arbiter = LocalEngineSlotArbiter(hosts = emptyMap(), scope = this, isTightMemory = tight)
        LocalSpeechRuntime.bindHost(Host)
        return Host.arbiter
    }

    @Test fun failedVoiceLookupClosesOnlyItsOwnerAndKeepsOriginalFailure() = runBlocking {
        val arbiter = installArbiter()
        val kind = LocalSpeechKind.TTS
        val previous = LocalSpeechRuntime.reserveSlot(kind, "A", LocalVoiceSlotMode.EXCLUSIVE)
        val closed = mutableListOf<Pair<LocalSpeechKind, String>>()
        val inferenceFailure = IllegalStateException("listVoices failed")
        val teardownFailure = IllegalStateException("close failed")
        try {
            val failure = runCatching {
                LocalSpeechRuntime.operate(kind, "B", LocalVoiceSlotMode.EXCLUSIVE, close = { k, id ->
                    closed += k to id
                    throw teardownFailure
                }) {
                    throw inferenceFailure
                }
            }.exceptionOrNull()
            assertEquals(listOf(kind to "B"), closed)
            assertEquals("listVoices failed", failure?.message)
            // Coroutine stack-trace recovery can wrap the original exception in a copy.
            assertTrue(generateSequence(failure) { it.cause }.any { it === inferenceFailure })
            assertSame(teardownFailure, inferenceFailure.suppressed.single())
            assertEquals(previous, arbiter.state.value.voiceReservations.single())
            assertEquals(LocalSpeechRuntimePhase.FAILED, LocalSpeechRuntime.states.value[kind]?.phase)
        } finally {
            LocalSpeechRuntime.releaseSlot(kind, "A")
        }
    }

    @Test fun throwingCloseDoesNotStrandExclusiveSlot() = runBlocking {
        val arbiter = installArbiter()
        val kind = LocalSpeechKind.ASR
        LocalSpeechRuntime.reserveSlot(kind, "broken", LocalVoiceSlotMode.EXCLUSIVE)
        assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)
        val failure = runCatching {
            LocalSpeechRuntime.releaseOwned(kind, "broken", close = { _, _ -> error("JNI teardown") })
        }.exceptionOrNull()
        assertEquals("JNI teardown", failure?.message)
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())
        assertFalse(arbiter.state.value.hasExclusiveVoiceReservation)
        assertEquals(LocalSpeechRuntimePhase.FAILED, LocalSpeechRuntime.states.value[kind]?.phase)
    }

    @Test fun cancelledOrRejectedReservationNeverStartsInference() = runBlocking {
        for (denied in listOf(CancellationException("stop"), IllegalStateException("busy"))) {
            val arbiter = installArbiter { throw denied }
            var started = false
            val error = runCatching {
                LocalSpeechRuntime.operate(LocalSpeechKind.ASR, "denied", LocalVoiceSlotMode.COOPERATIVE) {
                    started = true
                }
            }.exceptionOrNull()
            assertFalse(started)
            assertEquals(denied.javaClass, error?.javaClass)
            assertEquals(denied.message, error?.message)
            assertFalse(LocalSpeechRuntime.hasActiveAudio())
            assertTrue(arbiter.state.value.voiceReservations.isEmpty())
        }
    }

    @Test fun cancelledAsrOperationKeepsWarmModelAndReservation() = runBlocking {
        val arbiter = installArbiter()
        val kind = LocalSpeechKind.ASR
        val recordId = "warm-asr"
        var closed = false
        try {
            val failure = runCatching {
                LocalSpeechRuntime.operate(
                    kind, recordId, LocalVoiceSlotMode.EXCLUSIVE,
                    close = { _, _ -> closed = true },
                    cachedId = { recordId },
                ) {
                    throw CancellationException("utterance cancelled")
                }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(closed)
            assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)
            assertEquals(recordId, LocalSpeechRuntime.states.value[kind]?.recordId)
            assertEquals(LocalSpeechRuntimePhase.READY, LocalSpeechRuntime.states.value[kind]?.phase)
        } finally {
            LocalSpeechRuntime.releaseSlot(kind, recordId)
        }
    }

    @Test fun cancelledColdAsrOperationReleasesReservation() = runBlocking {
        val arbiter = installArbiter()
        var closed = false
        val failure = runCatching {
            LocalSpeechRuntime.operate(
                LocalSpeechKind.ASR, "cold-asr", LocalVoiceSlotMode.EXCLUSIVE,
                close = { _, _ -> closed = true },
                cachedId = { null },
            ) {
                throw CancellationException("loading cancelled")
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(closed)
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())
    }

    @Test
    fun localSpeechRuntimeReleasesVoiceReservationOnNonCancellationException() = runBlocking {
        val arbiter = installArbiter()

        val failure = runCatching {
            LocalSpeechRuntime.operate(
                kind = LocalSpeechKind.ASR,
                recordId = "asr-failing-model",
                slotMode = LocalVoiceSlotMode.EXCLUSIVE,
            ) {
                assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)
                throw IllegalStateException("native decode error")
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("native decode error", failure?.message)
        assertTrue(
            "LocalVoiceReservation must be released in finally on non-cancellation exceptions",
            arbiter.state.value.voiceReservations.isEmpty(),
        )
        assertFalse(arbiter.state.value.hasExclusiveVoiceReservation)
    }
}
