package io.github.mangi.nexo.agent.model

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** One MNN request crossing the private :mnn Binder boundary. Payload is never journaled. */
data class MnnIpcRequest(
    val runId: String,
    val recordId: String,
    val systemPrompt: String,
    val messagesJson: String,
    val outputTokenCeiling: Int? = null,
) {
    init {
        require(runId.isNotBlank()) { "MNN_RUN_ID_REQUIRED" }
        require(recordId.isNotBlank()) { "MNN_RECORD_ID_REQUIRED" }
        require(messagesJson.isNotBlank()) { "MNN_MESSAGES_REQUIRED" }
        require(outputTokenCeiling == null || outputTokenCeiling > 0) { "MNN_OUTPUT_LIMIT_INVALID" }
    }

    companion object {
        /** Binds the per-call UUID to its owning provider session; retries reuse the ProviderRequest. */
        fun runId(sessionId: String, requestId: String): String {
            require(sessionId.isNotBlank() && requestId.isNotBlank()) { "MNN_RUN_ID_REQUIRED" }
            return "mnn:$sessionId:$requestId"
        }

        /** Stable across transport retries for the same request, without retaining prompt text. */
        fun digest(runId: String, recordId: String, systemPrompt: String, messagesJson: String, ceiling: Int?): String {
            val bytes = listOf(runId, recordId, systemPrompt, messagesJson, ceiling?.toString().orEmpty())
                .joinToString("\u0000").toByteArray(Charsets.UTF_8)
            return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }
}

enum class MnnRequestOutcome { RUNNING, SUCCESS, FAILED, CANCELED, UNKNOWN }

data class MnnRequestRecord(
    val runId: String,
    val recordId: String,
    val requestDigest: String,
    val outcome: MnnRequestOutcome,
    val updatedAtMs: Long,
    val detailCode: String? = null,
)

enum class MnnRequestAdmission { NEW, DUPLICATE_IN_FLIGHT, TERMINAL_NO_REPLAY, ID_CONFLICT }

interface MnnRequestJournalPersistence {
    fun read(): String?
    fun write(value: String)
}

/** Main-process-owned journal. A RUNNING entry recovered after process death becomes UNKNOWN. */
class MnnRequestJournal(
    private val persistence: MnnRequestJournalPersistence,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()
    private var entries = linkedMapOf<String, MnnRequestRecord>()

    init {
        require(maxEntries in 1..MAX_ALLOWED_ENTRIES)
        decode(persistence.read()).forEach { entries[it.runId] = it }
        var changed = false
        entries.entries.toList().forEach { (id, record) ->
            if (record.outcome == MnnRequestOutcome.RUNNING) {
                entries[id] = record.copy(outcome = MnnRequestOutcome.UNKNOWN, updatedAtMs = nowMs(), detailCode = "PROCESS_RESTARTED")
                changed = true
            }
        }
        if (changed) persist()
    }

    fun admit(request: MnnIpcRequest): MnnRequestAdmission = synchronized(lock) {
        val digest = MnnIpcRequest.digest(
            request.runId, request.recordId, request.systemPrompt, request.messagesJson, request.outputTokenCeiling,
        )
        val existing = entries[request.runId]
        if (existing != null) {
            if (existing.recordId != request.recordId || existing.requestDigest != digest) return@synchronized MnnRequestAdmission.ID_CONFLICT
            return@synchronized if (existing.outcome == MnnRequestOutcome.RUNNING) {
                MnnRequestAdmission.DUPLICATE_IN_FLIGHT
            } else {
                MnnRequestAdmission.TERMINAL_NO_REPLAY
            }
        }
        val pending = LinkedHashMap(entries)
        pending[request.runId] = MnnRequestRecord(
            runId = request.runId,
            recordId = request.recordId,
            requestDigest = digest,
            outcome = MnnRequestOutcome.RUNNING,
            updatedAtMs = nowMs(),
        )
        trim(pending)
        persist(pending)
        entries = pending
        MnnRequestAdmission.NEW
    }

    fun finish(runId: String, outcome: MnnRequestOutcome, detailCode: String? = null): Boolean = synchronized(lock) {
        require(outcome != MnnRequestOutcome.RUNNING) { "MNN_TERMINAL_OUTCOME_REQUIRED" }
        val current = entries[runId] ?: return@synchronized false
        if (current.outcome != MnnRequestOutcome.RUNNING) return@synchronized false
        val pending = LinkedHashMap(entries)
        pending[runId] = current.copy(outcome = outcome, updatedAtMs = nowMs(), detailCode = detailCode?.take(80))
        persist(pending)
        entries = pending
        true
    }

    fun markUnknown(runId: String, detailCode: String = "BINDER_DIED"): Boolean =
        finish(runId, MnnRequestOutcome.UNKNOWN, detailCode)

    fun record(runId: String): MnnRequestRecord? = synchronized(lock) { entries[runId] }

    private fun trim(entries: LinkedHashMap<String, MnnRequestRecord>) {
        while (entries.size > maxEntries) {
            val removable = entries.entries.firstOrNull { it.value.outcome != MnnRequestOutcome.RUNNING } ?: break
            entries.remove(removable.key)
        }
    }

    private fun persist(entries: Map<String, MnnRequestRecord> = this.entries) = persistence.write(JSONArray().also { array ->
        entries.values.forEach { row ->
            array.put(JSONObject()
                .put("runId", row.runId)
                .put("recordId", row.recordId)
                .put("requestDigest", row.requestDigest)
                .put("outcome", row.outcome.name)
                .put("updatedAtMs", row.updatedAtMs)
                .put("detailCode", row.detailCode))
        }
    }.toString())

    private fun decode(raw: String?): List<MnnRequestRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val row = array.optJSONObject(index) ?: return@mapNotNull null
                val outcome = runCatching { MnnRequestOutcome.valueOf(row.getString("outcome")) }.getOrNull()
                    ?: return@mapNotNull null
                MnnRequestRecord(
                    runId = row.getString("runId"), recordId = row.getString("recordId"),
                    requestDigest = row.getString("requestDigest"), outcome = outcome,
                    updatedAtMs = row.optLong("updatedAtMs"), detailCode = row.optString("detailCode").takeIf(String::isNotBlank),
                )
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
        const val MAX_ALLOWED_ENTRIES = 2_048
    }
}

/** Private, non-backed-up storage. Only metadata and a payload digest are written. */
class MnnFileRequestJournalPersistence(context: Context) : MnnRequestJournalPersistence {
    private val atomicFile = AtomicFile(File(context.applicationContext.noBackupFilesDir, "mnn-request-journal-v1.json"))
    override fun read(): String? = runCatching { atomicFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrNull()
    override fun write(value: String) {
        val stream = atomicFile.startWrite()
        try {
            stream.write(value.toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(stream)
        } catch (failure: Throwable) {
            atomicFile.failWrite(stream)
            throw failure
        }
    }
}
