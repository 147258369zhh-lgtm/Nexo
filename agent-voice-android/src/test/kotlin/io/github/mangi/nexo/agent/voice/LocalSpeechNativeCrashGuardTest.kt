package io.github.mangi.nexo.agent.voice

import android.app.Application
import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.localmodel.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalSpeechNativeCrashGuardTest {
    private val guard by lazy { speechCrashGuard(context, "1.0/1") }
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("nexo_local_speech_native_crash_guard", Context.MODE_PRIVATE)
    private fun record(id: String) = LocalModelRecord(id = id, displayName = id, fileName = "$id.litertlm", format = LocalModelFormat.LITERT_LM,
        sizeBytes = 100, sha256 = "a".repeat(64), sourceUrl = null, installedAt = 1)

    @Test fun simultaneousAsrAndTtsKeepIndependentActualBackendReceipts() {
        val asr = guard.beginAttempt(record("asr"), LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.CPU, "asr-load")
        val tts = guard.beginAttempt(record("tts"), LocalSpeechKind.TTS, LocalRuntimeBackendPolicy.GPU, "tts-load")
        asr.phase("asr-stream")
        assertEquals("cpu", JSONObject(prefs.getString("active_attempt_ASR", null)!!).getString("backend"))
        assertEquals("gpu", JSONObject(prefs.getString("active_attempt_TTS", null)!!).getString("backend"))
        assertEquals(android.os.Process.myPid(), JSONObject(prefs.getString("active_attempt_ASR", null)!!).getInt("processId"))
        tts.completed()
        assertFalse(prefs.contains("active_attempt_TTS"))
        assertEquals("asr-stream", JSONObject(prefs.getString("active_attempt_ASR", null)!!).getString("phase"))
        asr.completed()
        assertFalse(prefs.contains("active_attempt_ASR"))
    }

    @Test fun repeatedFramesDoNotRewriteTheJournalAndOldLeaseCannotEraseNewerAttempt() {
        val first = guard.beginAttempt(record("asr"), LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.CPU, "load")
        first.phase("stream")
        var writes = 0
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == "active_attempt_ASR") writes++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            repeat(100) { first.phase("stream") }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(0, writes)
            val newer = guard.beginAttempt(record("newer"), LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.GPU, "load-new")
            first.phase("late-frame"); first.completed(); first.phase("even-later")
            assertEquals("newer", JSONObject(prefs.getString("active_attempt_ASR", null)!!).getString("recordId"))
            newer.completed()
            assertFalse(prefs.contains("active_attempt_ASR"))
        } finally { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Test fun onnxCpuCrashBlocksOnlyThatModelAndEngineUntilAnExplicitRetry() {
        val model = record("asr")
        val attempt = guard.beginAttempt(model, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.CPU,
            "decode", engineId = "sherpa-onnx@2.0.4")
        prefs.edit().putString("failures", org.json.JSONArray().put(JSONObject(prefs.getString("active_attempt_ASR", null)!!)).toString()).commit()
        attempt.failed()
        assertTrue(guard.hasNativeFailure(model, LocalSpeechKind.ASR, "sherpa-onnx@2.0.4"))
        assertFalse(guard.hasNativeFailure(model, LocalSpeechKind.TTS, "sherpa-onnx@2.0.4"))
        assertFalse(guard.hasNativeFailure(model, LocalSpeechKind.ASR, "other-engine"))
        assertFalse(guard.hasNativeFailure(model, LocalSpeechKind.ASR, "sherpa-onnx@2.0.1"))
        guard.confirmRetry(model, LocalSpeechKind.ASR, "sherpa-onnx@2.0.4")
        assertFalse(guard.hasNativeFailure(model, LocalSpeechKind.ASR, "sherpa-onnx@2.0.4"))
    }

    @Test fun invalidNeighbourDoesNotRemoveGpuFallbackOrUnrelatedEngineOnRetry() {
        val model = record("asr")
        val gpu = guard.beginAttempt(
            model, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.GPU, "load",
        )
        val gpuRow = JSONObject(prefs.getString("active_attempt_ASR", null)!!)
        val engine = "sherpa-onnx@2.0.4"
        val cpu = guard.beginAttempt(
            model, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.CPU, "decode", engine,
        )
        val rows = org.json.JSONArray().put(gpuRow).put(JSONObject()).put(JSONObject(prefs.getString("active_attempt_ASR", null)!!))
        prefs.edit().putString("failures", rows.toString()).commit()
        gpu.failed()
        cpu.failed()
        assertEquals(LocalRuntimeBackendPolicy.CPU,
            guard.safePolicy(model, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.GPU))
        assertTrue(guard.hasNativeFailure(model, LocalSpeechKind.ASR, engine))
        guard.confirmRetry(model, LocalSpeechKind.ASR, engine)
        assertFalse(guard.hasNativeFailure(model, LocalSpeechKind.ASR, engine))
        assertEquals(LocalRuntimeBackendPolicy.CPU,
            guard.safePolicy(model, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.GPU))
    }

    @Test fun speakerAndWakeKeepSeparateReceiptsFromRecognition() {
        val model = record("voice")
        fun begin(engine: String) = guard.beginAttempt(
            model, LocalSpeechKind.ASR, LocalRuntimeBackendPolicy.CPU, "load", engine,
        )
        val asr = begin("sherpa-onnx@2.0.4")
        val speaker = begin("sherpa-speaker@2.0.4")
        val wake = begin("sherpa-wake@2.0.4")
        wake.completed()
        assertFalse(prefs.contains("active_attempt_WAKE"))
        assertTrue(prefs.contains("active_attempt_SPEAKER"))
        assertTrue(prefs.contains("active_attempt_ASR"))
        speaker.failed()
        assertFalse(prefs.contains("active_attempt_SPEAKER"))
        assertTrue(prefs.contains("active_attempt_ASR"))
        asr.completed()
        assertFalse(prefs.contains("active_attempt_ASR"))
    }
}
