package io.github.zhh_lgtm.nexo.voice

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalRuntimeBackendPolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SpeechCrashGuardTest {
    private class Journal : SpeechCrashGuard.Journal {
        override val processId = 42
        override val processName = "test"
        val rows = mutableMapOf<String, String>()
        var crashed = false
        var failWrite: String? = null
        override fun keys() = rows.keys.toSet()
        override fun read(key: String) = rows[key]
        override fun commit(key: String, value: String?): Boolean {
            if (key == failWrite) return false
            if (value == null) rows.remove(key) else rows[key] = value
            return true
        }
        override fun hasNativeExit(processId: Int, processName: String, since: Long) =
            crashed && processId == this.processId && processName == this.processName
    }

    private val journal = Journal()
    private val model = LocalModelRecord(
        id = "voice", displayName = "Voice", fileName = "voice.litertlm",
        format = LocalModelFormat.LITERT_LM, sizeBytes = 1024, sha256 = "a".repeat(64),
    )
    private val gpu = LocalRuntimeBackendPolicy.GPU
    private val cpu = LocalRuntimeBackendPolicy.CPU
    private val asr = LocalSpeechKind.ASR

    @Test fun legacyReceiptIsReconciledOnceAndOnlyForTheMatchingModelAndKind() {
        SpeechCrashGuard("v1", journal).beginAttempt(model, asr, gpu, "warmup")
        val legacy = JSONObject(journal.rows.remove("active_attempt_ASR")!!)
        legacy.remove("journalSlot")
        legacy.remove("attemptId")
        journal.rows["active_attempt"] = legacy.toString()
        journal.crashed = true
        val restarted = SpeechCrashGuard("v1", journal)
        assertEquals(setOf("failures"), journal.keys())
        assertEquals(cpu, restarted.safePolicy(model, asr, gpu))
        assertEquals(gpu, restarted.safePolicy(model, LocalSpeechKind.TTS, gpu))
        assertEquals(gpu, restarted.safePolicy(model.copy(sha256 = "other"), asr, gpu))
        assertEquals(gpu, SpeechCrashGuard("v2", journal).safePolicy(model, asr, gpu))
        assertEquals(cpu, SpeechCrashGuard("v1", journal).safePolicy(model, asr, gpu))
    }

    @Test fun cleanRestartDoesNotMarkTheModelAsCrashed() {
        SpeechCrashGuard("v1", journal).beginAttempt(model, asr, gpu, "decode")
        assertEquals(gpu, SpeechCrashGuard("v1", journal).safePolicy(model, asr, gpu))
        assertTrue(journal.keys().isEmpty())
    }

    @Test fun cannotStartWithAnUnwritableReceipt() {
        val guard = SpeechCrashGuard("v1", journal)
        journal.failWrite = "active_attempt_ASR"
        assertThrows(IllegalStateException::class.java) { guard.beginAttempt(model, asr, gpu, "load") }
        assertTrue(journal.keys().isEmpty())
    }

    @Test fun failedRecoveryWriteKeepsOriginalReceiptForNextLaunch() {
        SpeechCrashGuard("v1", journal).beginAttempt(model, asr, gpu, "decode")
        journal.crashed = true
        journal.failWrite = "failures"
        val result = runCatching { SpeechCrashGuard("v1", journal) }
        assertTrue(journal.keys().contains("active_attempt_ASR"))
        assertEquals("LOCAL_SPEECH_JOURNAL_WRITE_FAILED", result.exceptionOrNull()?.message)
        journal.failWrite = null
        assertEquals(cpu, SpeechCrashGuard("v1", journal).safePolicy(model, asr, gpu))
        assertEquals(setOf("failures"), journal.keys())
    }
}
