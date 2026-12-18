package io.github.mangi.nexo.agent.model

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

enum class GgufRequestOutcome { RUNNING, SUCCESS, FAILED, CANCELED, UNKNOWN }
enum class GgufRequestAdmission { NEW, DUPLICATE_IN_FLIGHT, TERMINAL_NO_REPLAY, ID_CONFLICT }

data class GgufRequestRecord(
    val runId: String,
    val recordId: String,
    val requestDigest: String,
    val outcome: GgufRequestOutcome,
    val updatedAtMs: Long,
    val detailCode: String? = null,
)

interface GgufRequestJournalPersistence {
    fun read(): String?
    fun write(value: String)
}

/** Main-process-owned journal for :gguf turns. Prompts are never persisted; RUNNING on restart becomes UNKNOWN. */
class GgufRequestJournal(
    private val persistence: GgufRequestJournalPersistence,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()
    private var entries = linkedMapOf<String, GgufRequestRecord>()

    init {
        require(maxEntries in 1..MAX_ALLOWED_ENTRIES)
        decode(persistence.read()).forEach { entries[it.runId] = it }
        var changed = false
        entries.entries.toList().forEach { (id, record) ->
            if (record.outcome == GgufRequestOutcome.RUNNING) {
                entries[id] = record.copy(
                    outcome = GgufRequestOutcome.UNKNOWN,
                    updatedAtMs = nowMs(),
                    detailCode = "PROCESS_RESTARTED",
                )
                changed = true
            }
        }
        if (changed) persist()
    }

    fun admit(runId: String, recordId: String, requestDigest: String): GgufRequestAdmission = synchronized(lock) {
        require(runId.isNotBlank() && recordId.isNotBlank() && requestDigest.matches(Regex("[a-f0-9]{64}")))
        val existing = entries[runId]
        if (existing != null) {
            if (existing.recordId != recordId || existing.requestDigest != requestDigest) {
                return@synchronized GgufRequestAdmission.ID_CONFLICT
            }
            return@synchronized if (existing.outcome == GgufRequestOutcome.RUNNING) {
                GgufRequestAdmission.DUPLICATE_IN_FLIGHT
            } else {
                GgufRequestAdmission.TERMINAL_NO_REPLAY
            }
        }
        val pending = LinkedHashMap(entries)
        pending[runId] = GgufRequestRecord(
            runId = runId,
            recordId = recordId,
            requestDigest = requestDigest,
            outcome = GgufRequestOutcome.RUNNING,
            updatedAtMs = nowMs(),
        )
        trim(pending)
        persist(pending)
        entries = pending
        GgufRequestAdmission.NEW
    }

    fun finish(runId: String, outcome: GgufRequestOutcome, detailCode: String? = null): Boolean = synchronized(lock) {
        require(outcome != GgufRequestOutcome.RUNNING) { "GGUF_TERMINAL_OUTCOME_REQUIRED" }
        val current = entries[runId] ?: return@synchronized false
        if (current.outcome != GgufRequestOutcome.RUNNING) return@synchronized false
        val pending = LinkedHashMap(entries)
        pending[runId] = current.copy(
            outcome = outcome,
            updatedAtMs = nowMs(),
            detailCode = detailCode?.take(80),
        )
        persist(pending)
        entries = pending
        true
    }

    fun markUnknown(runId: String, detailCode: String = "BINDER_DIED"): Boolean =
        finish(runId, GgufRequestOutcome.UNKNOWN, detailCode)

    fun record(runId: String): GgufRequestRecord? = synchronized(lock) { entries[runId] }

    private fun trim(entries: LinkedHashMap<String, GgufRequestRecord>) {
        while (entries.size > maxEntries) {
            val removable = entries.entries.firstOrNull { it.value.outcome != GgufRequestOutcome.RUNNING } ?: break
            entries.remove(removable.key)
        }
    }

    private fun persist(entries: Map<String, GgufRequestRecord> = this.entries) = persistence.write(
        JSONArray().also { array ->
            entries.values.forEach { row ->
                array.put(
                    JSONObject()
                        .put("runId", row.runId)
                        .put("recordId", row.recordId)
                        .put("requestDigest", row.requestDigest)
                        .put("outcome", row.outcome.name)
                        .put("updatedAtMs", row.updatedAtMs)
                        .put("detailCode", row.detailCode),
                )
            }
        }.toString(),
    )

    private fun decode(raw: String?): List<GgufRequestRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val row = array.optJSONObject(index) ?: return@mapNotNull null
                val outcome = runCatching { GgufRequestOutcome.valueOf(row.getString("outcome")) }.getOrNull()
                    ?: return@mapNotNull null
                GgufRequestRecord(
                    runId = row.getString("runId"),
                    recordId = row.getString("recordId"),
                    requestDigest = row.getString("requestDigest"),
                    outcome = outcome,
                    updatedAtMs = row.optLong("updatedAtMs"),
                    detailCode = row.optString("detailCode").takeIf(String::isNotBlank),
                )
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
        const val MAX_ALLOWED_ENTRIES = 2_048

        fun runId(sessionId: String, requestId: String): String {
            require(sessionId.isNotBlank() && requestId.isNotBlank()) { "GGUF_RUN_ID_REQUIRED" }
            return "gguf:$sessionId:$requestId"
        }

        fun digest(
            runId: String,
            recordId: String,
            systemPrompt: String,
            messagesJson: String,
            outputTokenCeiling: Int?,
        ): String {
            val bytes = listOf(runId, recordId, systemPrompt, messagesJson, outputTokenCeiling?.toString().orEmpty())
                .joinToString("\u0000").toByteArray(Charsets.UTF_8)
            return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }
}

/** Private, non-backed-up storage. Only metadata and a payload digest are written. */
class GgufFileRequestJournalPersistence(context: Context) : GgufRequestJournalPersistence {
    private val atomicFile = AtomicFile(File(context.applicationContext.noBackupFilesDir, "gguf-request-journal-v1.json"))
    override fun read(): String? = runCatching {
        atomicFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()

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
