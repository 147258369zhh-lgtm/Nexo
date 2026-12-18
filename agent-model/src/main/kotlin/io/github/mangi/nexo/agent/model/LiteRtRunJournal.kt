package io.github.mangi.nexo.agent.model

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

enum class LiteRtRunOutcome { RUNNING, SUCCESS, FAILED, CANCELED, UNKNOWN }
enum class LiteRtRunAdmission { NEW, DUPLICATE_IN_FLIGHT, TERMINAL_NO_REPLAY, ID_CONFLICT }

data class LiteRtRunRecord(
    val runId: String,
    val modelId: String,
    val requestDigest: String,
    val outcome: LiteRtRunOutcome,
    val updatedAtMs: Long,
    val detailCode: String? = null,
)

/** Main-process journal for one LiteRT generation attempt; prompts are never persisted. */
class LiteRtRunJournal(
    private val persistence: Persistence,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = 256,
) {
    interface Persistence { fun read(): String?; fun write(value: String) }
    private val lock = Any()
    private var records = linkedMapOf<String, LiteRtRunRecord>()

    init {
        require(maxEntries in 1..2_048)
        decode(persistence.read()).forEach { records[it.runId] = it }
        var recovered = false
        records.entries.toList().forEach { (id, record) ->
            if (record.outcome == LiteRtRunOutcome.RUNNING) {
                records[id] = record.copy(outcome = LiteRtRunOutcome.UNKNOWN, updatedAtMs = nowMs(), detailCode = "PROCESS_RESTARTED")
                recovered = true
            }
        }
        if (recovered) persist()
    }

    fun admit(runId: String, modelId: String, requestDigest: String): LiteRtRunAdmission = synchronized(lock) {
        require(runId.isNotBlank() && modelId.isNotBlank() && requestDigest.matches(Regex("[a-f0-9]{64}")))
        val previous = records[runId]
        if (previous != null) {
            if (previous.modelId != modelId || previous.requestDigest != requestDigest) return@synchronized LiteRtRunAdmission.ID_CONFLICT
            return@synchronized if (previous.outcome == LiteRtRunOutcome.RUNNING) LiteRtRunAdmission.DUPLICATE_IN_FLIGHT
            else LiteRtRunAdmission.TERMINAL_NO_REPLAY
        }
        val pending = LinkedHashMap(records)
        pending[runId] = LiteRtRunRecord(runId, modelId, requestDigest, LiteRtRunOutcome.RUNNING, nowMs())
        trim(pending)
        persist(pending)
        records = pending
        LiteRtRunAdmission.NEW
    }

    fun finish(runId: String, outcome: LiteRtRunOutcome, detailCode: String? = null): Boolean = synchronized(lock) {
        require(outcome != LiteRtRunOutcome.RUNNING)
        val current = records[runId] ?: return@synchronized false
        if (current.outcome != LiteRtRunOutcome.RUNNING) return@synchronized false
        val pending = LinkedHashMap(records)
        pending[runId] = current.copy(outcome = outcome, updatedAtMs = nowMs(), detailCode = detailCode?.take(80))
        persist(pending)
        records = pending
        true
    }

    fun markUnknown(runId: String, detailCode: String = "BINDER_DIED"): Boolean =
        finish(runId, LiteRtRunOutcome.UNKNOWN, detailCode)

    fun record(runId: String): LiteRtRunRecord? = synchronized(lock) { records[runId] }

    private fun trim(records: LinkedHashMap<String, LiteRtRunRecord>) {
        while (records.size > maxEntries) {
            val removable = records.entries.firstOrNull { it.value.outcome != LiteRtRunOutcome.RUNNING } ?: break
            records.remove(removable.key)
        }
    }

    private fun persist(records: Map<String, LiteRtRunRecord> = this.records) = persistence.write(JSONArray().also { array -> records.values.forEach { row ->
        array.put(JSONObject().put("runId", row.runId).put("modelId", row.modelId)
            .put("requestDigest", row.requestDigest).put("outcome", row.outcome.name)
            .put("updatedAtMs", row.updatedAtMs).put("detailCode", row.detailCode))
    } }.toString())

    private fun decode(raw: String?): List<LiteRtRunRecord> = runCatching {
        if (raw.isNullOrBlank()) return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            val outcome = runCatching { LiteRtRunOutcome.valueOf(row.getString("outcome")) }.getOrNull() ?: return@mapNotNull null
            LiteRtRunRecord(row.getString("runId"), row.getString("modelId"), row.getString("requestDigest"),
                outcome, row.optLong("updatedAtMs"), row.optString("detailCode").takeIf(String::isNotBlank))
        }
    }.getOrDefault(emptyList())

    companion object {
        fun runId(sessionId: String, requestId: String): String {
            require(sessionId.isNotBlank() && requestId.isNotBlank())
            return "litert:$sessionId:$requestId"
        }

        fun digest(runId: String, modelId: String, systemPrompt: String, messagesJson: String,
            outputTokenCeiling: Int?, allowSpeculativeText: Boolean): String {
            val input = listOf(runId, modelId, systemPrompt, messagesJson, outputTokenCeiling?.toString().orEmpty(),
                allowSpeculativeText.toString()).joinToString("\u0000")
            return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

class LiteRtRunFilePersistence(context: Context) : LiteRtRunJournal.Persistence {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "litert-run-journal-v1.json"))
    override fun read(): String? = runCatching { file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrNull()
    override fun write(value: String) {
        val stream = file.startWrite()
        try {
            stream.write(value.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (failure: Throwable) {
            file.failWrite(stream)
            throw failure
        }
    }
}
