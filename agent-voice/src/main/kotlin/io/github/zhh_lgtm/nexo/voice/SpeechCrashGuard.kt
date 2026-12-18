package io.github.zhh_lgtm.nexo.voice

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalRuntimeBackendPolicy
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * MediaPipe speech runs in native code. A GPU/NPU driver fault can terminate the process before
 * Kotlin can catch it, so persist a synchronous launch breadcrumb and reconcile it with Android's
 * exit history on the next process start. The normal in-process delegate probe still handles
 * ordinary Java exceptions; this guard covers the process-killing path.
 */
class SpeechCrashGuard(
    private val applicationVersion: String,
    private val journal: Journal,
) {
    interface Journal {
        val processName: String
        val processId: Int
        fun keys(): Set<String>
        fun read(key: String): String?
        fun commit(key: String, value: String?): Boolean
        fun hasNativeExit(processId: Int, processName: String, since: Long): Boolean
    }

    private companion object {
        const val KEY_ACTIVE = "active_attempt"
        const val KEY_ACTIVE_PREFIX = "active_attempt_"
        const val KEY_FAILURES = "failures"
        const val ENGINE_ID = "mediapipe-tasks-audio@1.2.2"
        const val MAX_FAILURES = 16
    }

    init {
        reconcile()
    }

    @Synchronized fun beginAttempt(
        record: LocalModelRecord,
        kind: LocalSpeechKind,
        policy: LocalRuntimeBackendPolicy,
        phase: String,
        engineId: String = ENGINE_ID,
    ): SpeechAttemptLease {
        val attempt = SpeechAttempt(
            recordId = record.id,
            modelSha256 = record.sha256,
            kind = kind,
            backend = normalize(policy),
            phase = phase.take(80),
            startedAt = System.currentTimeMillis(),
            processName = journal.processName,
            processId = journal.processId,
            runtimeId = "$applicationVersion/$engineId",
            journalSlot = when { engineId.startsWith("sherpa-speaker") -> "SPEAKER"; engineId.startsWith("sherpa-wake") -> "WAKE"; else -> kind.name },
        )
        check(journal.commit(activeKey(attempt), attempt.encode().toString())) { "LOCAL_SPEECH_JOURNAL_WRITE_FAILED" }
        return SpeechAttemptLease(attempt)
    }

    fun safePolicy(
        record: LocalModelRecord,
        kind: LocalSpeechKind,
        requested: LocalRuntimeBackendPolicy,
    ): LocalRuntimeBackendPolicy {
        val failures = failures()
        fun crashed(backend: String) = failures.any {
            it.recordId == record.id &&
                it.modelSha256 == record.sha256 &&
                it.kind == kind &&
                it.backend == backend &&
                it.runtimeId == runtimeId()
        }
        return when (requested) {
            LocalRuntimeBackendPolicy.NPU -> when {
                !crashed("npu") -> LocalRuntimeBackendPolicy.NPU
                !crashed("gpu") -> LocalRuntimeBackendPolicy.GPU
                else -> LocalRuntimeBackendPolicy.CPU
            }
            LocalRuntimeBackendPolicy.GPU ->
                if (crashed("gpu")) LocalRuntimeBackendPolicy.CPU else LocalRuntimeBackendPolicy.GPU
            LocalRuntimeBackendPolicy.AUTO -> when {
                !crashed("gpu") -> LocalRuntimeBackendPolicy.GPU
                else -> LocalRuntimeBackendPolicy.CPU
            }
            LocalRuntimeBackendPolicy.CPU -> LocalRuntimeBackendPolicy.CPU
        }
    }

    fun fallbackReason(
        record: LocalModelRecord,
        kind: LocalSpeechKind,
        requested: LocalRuntimeBackendPolicy,
    ): String? {
        val safe = safePolicy(record, kind, requested)
        return if (safe != requested && requested != LocalRuntimeBackendPolicy.AUTO) {
            "上次在${requested.name}上发生原生崩溃，已安全切换到${safe.name}"
        } else null
    }

    fun hasNativeFailure(record: LocalModelRecord, kind: LocalSpeechKind, engineId: String): Boolean = failures().any {
        it.recordId == record.id && it.modelSha256 == record.sha256 && it.kind == kind && it.backend == "cpu" &&
            it.runtimeId == "$applicationVersion/$engineId"
    }

    @Synchronized fun confirmRetry(record: LocalModelRecord, kind: LocalSpeechKind, engineId: String) {
        val retained = failures().filterNot {
            it.recordId == record.id && it.modelSha256 == record.sha256 && it.kind == kind &&
                it.runtimeId == "$applicationVersion/$engineId"
        }
        check(journal.commit(KEY_FAILURES, JSONArray(retained.map { it.encode() }).toString())) { "LOCAL_SPEECH_JOURNAL_WRITE_FAILED" }
    }

    private fun reconcile() {
        for (key in listOf(KEY_ACTIVE) + journal.keys().filter { it.startsWith(KEY_ACTIVE_PREFIX) }) {
            val active = journal.read(key)?.let { runCatching { decode(JSONObject(it)) }.getOrNull() }
            if (active != null && journal.hasNativeExit(active.processId, active.processName, active.startedAt - 2_000L)) {
                // Leave the original receipt intact if the recovery write fails.
                recordFailure(active)
            }
            journal.commit(key, null)
        }
    }

    private fun recordFailure(attempt: SpeechAttempt) {
        val all = failures().toMutableList()
        val existing = all.indexOfFirst {
            it.recordId == attempt.recordId &&
                it.modelSha256 == attempt.modelSha256 &&
                it.kind == attempt.kind &&
                it.backend == attempt.backend &&
                it.runtimeId == attempt.runtimeId
        }
        val updated = attempt.copy(phase = attempt.phase, crashedAt = System.currentTimeMillis())
        if (existing >= 0) all[existing] = updated else all += updated
        val array = JSONArray()
        all.sortedByDescending { it.crashedAt }.take(MAX_FAILURES).forEach { array.put(it.encode()) }
        check(journal.commit(KEY_FAILURES, array.toString())) { "LOCAL_SPEECH_JOURNAL_WRITE_FAILED" }
    }

    private fun failures(): List<SpeechAttempt> {
        val raw = journal.read(KEY_FAILURES) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                repeat(array.length()) { index ->
                    val row = array.optJSONObject(index) ?: return@repeat
                    // Keep valid failures even when another engine's row cannot be decoded.
                    runCatching { decode(row) }.getOrNull()?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun activeKey(attempt: SpeechAttempt) = "$KEY_ACTIVE_PREFIX${attempt.journalSlot}"

    @Synchronized private fun writePhase(attempt: SpeechAttempt, phase: String) {
        val key = activeKey(attempt)
        val current = journal.read(key)?.let { runCatching { decode(JSONObject(it)) }.getOrNull() }
        if (current?.attemptId != attempt.attemptId || current.phase == phase) return
        check(journal.commit(key, current.copy(phase = phase).encode().toString())) { "LOCAL_SPEECH_JOURNAL_WRITE_FAILED" }
    }

    @Synchronized private fun clearAttempt(attempt: SpeechAttempt) {
        val key = activeKey(attempt)
        val current = journal.read(key)?.let { runCatching { decode(JSONObject(it)) }.getOrNull() }
        if (current?.attemptId == attempt.attemptId) journal.commit(key, null)
    }

    private fun normalize(policy: LocalRuntimeBackendPolicy): String = when (policy) {
        LocalRuntimeBackendPolicy.NPU -> "npu"
        LocalRuntimeBackendPolicy.GPU, LocalRuntimeBackendPolicy.AUTO -> "gpu"
        LocalRuntimeBackendPolicy.CPU -> "cpu"
    }

    private fun runtimeId(): String = "$applicationVersion/$ENGINE_ID"

    inner class SpeechAttemptLease internal constructor(
        internal val attempt: SpeechAttempt,
    ) {
        private val finished = AtomicBoolean(false)

        fun phase(value: String) {
            if (!finished.get()) writePhase(attempt, value.take(80))
        }

        fun completed() {
            if (!finished.compareAndSet(false, true)) return
            clearAttempt(attempt)
        }

        /** A managed exception is not a native crash and must not poison the next launch. */
        fun failed() = completed()
    }

    internal data class SpeechAttempt(
        val recordId: String,
        val modelSha256: String,
        val kind: LocalSpeechKind,
        val backend: String,
        val phase: String,
        val startedAt: Long,
        val crashedAt: Long = 0L,
        val runtimeId: String,
        val attemptId: String = java.util.UUID.randomUUID().toString(),
        val processName: String = "",
        val processId: Int = 0,
        val journalSlot: String = kind.name,
    ) {
        fun encode(): JSONObject = JSONObject()
            .put("recordId", recordId)
            .put("modelSha256", modelSha256)
            .put("kind", kind.name)
            .put("backend", backend)
            .put("phase", phase)
            .put("startedAt", startedAt)
            .put("crashedAt", crashedAt)
            .put("runtimeId", runtimeId)
            .put("attemptId", attemptId).put("processName", processName).put("processId", processId)
            .put("journalSlot", journalSlot)
    }

    private fun decode(json: JSONObject) = SpeechAttempt(
        recordId = json.getString("recordId"),
        modelSha256 = json.getString("modelSha256"),
        kind = LocalSpeechKind.valueOf(json.getString("kind")),
        backend = json.getString("backend"),
        phase = json.optString("phase"),
        startedAt = json.getLong("startedAt"),
        crashedAt = json.optLong("crashedAt"),
        runtimeId = json.getString("runtimeId"),
        attemptId = json.optString("attemptId", "legacy"),
        processName = json.optString("processName"), processId = json.optInt("processId", 0),
        journalSlot = json.optString("journalSlot", json.getString("kind")).also { require(it in setOf("ASR", "TTS", "SPEAKER", "WAKE")) },
    )
}
