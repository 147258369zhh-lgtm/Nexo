package io.github.mangi.nexo.agent.model

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class EmbeddingRequestOutcome { RUNNING, SUCCESS, FAILED, CANCELED, UNKNOWN }
enum class EmbeddingRequestAdmission { NEW, DUPLICATE_IN_FLIGHT, TERMINAL_NO_REPLAY, ID_CONFLICT }

data class EmbeddingRequestRecord(
    val requestId: String,
    val modelId: String,
    val payloadDigest: String,
    val outcome: EmbeddingRequestOutcome,
)

/** Request ID is created by the caller and reused only for a transport retry of this invocation. */
data class EmbeddingRequest(
    val requestId: String = UUID.randomUUID().toString(),
    val modelId: String,
    val modelSha256: String,
    val modelPath: String,
    val cachePath: String,
    val backend: String,
    val cpuThreads: Int,
    val inputText: String? = null,
) {
    init {
        require(requestId.isNotBlank() && modelId.isNotBlank())
        require(modelSha256.matches(Regex("[a-fA-F0-9]{64}")))
        require(modelPath.isNotBlank() && cachePath.isNotBlank() && backend in setOf("CPU", "GPU", "NPU"))
        require(cpuThreads in 1..256)
        require(inputText == null || inputText.isNotBlank() && inputText.length <= 16_000)
    }

    fun digest(): String = MessageDigest.getInstance("SHA-256").digest(
        listOf(requestId, modelId, modelSha256, modelPath, cachePath, backend, cpuThreads.toString(), inputText.orEmpty())
            .joinToString("\u0000").toByteArray(Charsets.UTF_8),
    ).joinToString("") { "%02x".format(it) }
}

interface EmbeddingRequestPersistence {
    fun read(): String?
    fun write(value: String)
}

class EmbeddingRequestLedger(
    private val maxEntries: Int = 256,
    private val persistence: EmbeddingRequestPersistence? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var records = LinkedHashMap<String, EmbeddingRequestRecord>()

    init {
        require(maxEntries in 1..2048)
        decode(persistence?.read()).forEach { records[it.requestId] = it }
        var recovered = false
        records.entries.toList().forEach { (id, record) ->
            if (record.outcome == EmbeddingRequestOutcome.RUNNING) {
                records[id] = record.copy(outcome = EmbeddingRequestOutcome.UNKNOWN)
                recovered = true
            }
        }
        if (recovered) persist()
    }

    fun admit(request: EmbeddingRequest): EmbeddingRequestAdmission = synchronized(lock) {
        val digest = request.digest()
        val current = records[request.requestId]
        if (current != null) {
            if (current.modelId != request.modelId || current.payloadDigest != digest) return@synchronized EmbeddingRequestAdmission.ID_CONFLICT
            return@synchronized if (current.outcome == EmbeddingRequestOutcome.RUNNING) EmbeddingRequestAdmission.DUPLICATE_IN_FLIGHT
            else EmbeddingRequestAdmission.TERMINAL_NO_REPLAY
        }
        val pending = LinkedHashMap(records)
        pending[request.requestId] = EmbeddingRequestRecord(request.requestId, request.modelId, digest, EmbeddingRequestOutcome.RUNNING)
        trim(pending)
        persist(pending)
        records = pending
        EmbeddingRequestAdmission.NEW
    }

    fun finish(requestId: String, outcome: EmbeddingRequestOutcome): Boolean = synchronized(lock) {
        require(outcome != EmbeddingRequestOutcome.RUNNING)
        val current = records[requestId] ?: return@synchronized false
        if (current.outcome != EmbeddingRequestOutcome.RUNNING) return@synchronized false
        val pending = LinkedHashMap(records)
        pending[requestId] = current.copy(outcome = outcome)
        persist(pending)
        records = pending
        true
    }

    fun markActiveUnknown(modelId: String): Int = synchronized(lock) {
        val pending = LinkedHashMap(records)
        var changed = 0
        records.entries.toList().forEach { (id, record) ->
            if (record.modelId == modelId && record.outcome == EmbeddingRequestOutcome.RUNNING) {
                pending[id] = record.copy(outcome = EmbeddingRequestOutcome.UNKNOWN)
                changed++
            }
        }
        if (changed > 0) {
            persist(pending)
            records = pending
        }
        changed
    }

    fun outcome(requestId: String): EmbeddingRequestOutcome? = synchronized(lock) { records[requestId]?.outcome }
    private fun trim(records: LinkedHashMap<String, EmbeddingRequestRecord>) {
        while (records.size > maxEntries) {
            val removable = records.entries.firstOrNull { it.value.outcome != EmbeddingRequestOutcome.RUNNING } ?: break
            records.remove(removable.key)
        }
    }
    private fun persist(records: Map<String, EmbeddingRequestRecord> = this.records) {
        val json = JSONArray().also { array -> records.values.forEach { row ->
            array.put(JSONObject().put("requestId", row.requestId).put("modelId", row.modelId)
                .put("payloadDigest", row.payloadDigest).put("outcome", row.outcome.name))
        } }.toString()
        persistence?.write(json)
    }
    private fun decode(raw: String?): List<EmbeddingRequestRecord> = runCatching {
        if (raw.isNullOrBlank()) return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            val outcome = runCatching { EmbeddingRequestOutcome.valueOf(row.getString("outcome")) }.getOrNull() ?: return@mapNotNull null
            EmbeddingRequestRecord(row.getString("requestId"), row.getString("modelId"), row.getString("payloadDigest"), outcome)
        }
    }.getOrDefault(emptyList())
}

class EmbeddingRequestFilePersistence(context: Context) : EmbeddingRequestPersistence {
    private val atomicFile = AtomicFile(File(context.applicationContext.noBackupFilesDir, "embedding-request-journal-v1.json"))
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
