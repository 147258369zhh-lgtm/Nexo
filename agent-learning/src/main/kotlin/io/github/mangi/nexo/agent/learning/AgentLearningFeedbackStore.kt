package io.github.mangi.nexo.agent.learning

import android.content.Context
import io.github.mangi.nexo.agent.memory.EpisodicPiiRedactor
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class AgentLearningFeedback(
    val id: String = UUID.randomUUID().toString(),
    val runId: String,
    val outcome: String,
    val rating: Int? = null,
    val correction: String = "",
    val tags: List<String> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
) {
    internal fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("run_id", runId).put("outcome", outcome)
        .put("rating", rating ?: JSONObject.NULL).put("correction", redact(correction).take(2_000))
        .put("tags", JSONArray(tags.take(12).map { redact(it).take(40) })).put("created_at", createdAt)

    private fun redact(text: String): String {
        val result = EpisodicPiiRedactor.redact(text)
        return if (result.redacted) result.text else text
    }
}

/** Bounded local feedback log with redaction before serialization. */
class AgentLearningFeedbackStore internal constructor(
    private val file: File,
    private val lockFile: File,
) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "learning/feedback.jsonl"),
        File(context.applicationContext.noBackupFilesDir, "learning-feedback.lock"),
    )

    // Each tool invocation creates its own store. Keep the stable lock outside the backed-up directory.
    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        lockFile.parentFile?.mkdirs()
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use { action() }
        }
    }

    fun append(feedback: AgentLearningFeedback) {
        require(feedback.runId.isNotBlank())
        require(feedback.rating == null || feedback.rating in 1..5)
        val record = (feedback.toJson().toString() + "\n").toByteArray(Charsets.UTF_8)
        require(record.size <= MAX_BYTES)
        locked {
            file.parentFile?.mkdirs()
            if (file.length() + record.size <= MAX_BYTES) file.appendBytes(record)
            else compactAndAppend(record)
        }
    }

    fun recent(limit: Int = 100): List<AgentLearningFeedback> = locked {
        if (!file.isFile) return@locked emptyList()
        file.readLines(Charsets.UTF_8).asReversed().take(limit.coerceIn(1, 500)).mapNotNull { line ->
            runCatching {
                val json = JSONObject(line)
                AgentLearningFeedback(
                    id = json.optString("id"), runId = json.optString("run_id"),
                    outcome = json.optString("outcome"), rating = json.optInt("rating").takeIf { !json.isNull("rating") },
                    correction = json.optString("correction"), tags = json.optJSONArray("tags")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty(),
                    createdAt = json.optLong("created_at"),
                )
            }.getOrNull()
        }
    }

    private fun compactAndAppend(record: ByteArray) {
        // Reserve space so a stream of large UTF-8 records does not compact the log on every append.
        val keep = ArrayDeque<ByteArray>()
        var budget = MAX_BYTES * 3 / 4 - record.size
        file.forEachLine(Charsets.UTF_8) { line ->
            val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
            keep.addLast(bytes)
            budget -= bytes.size
            while (keep.isNotEmpty() && (budget < 0 || keep.size >= MAX_LINES)) {
                budget += keep.removeFirst().size
            }
        }
        val pending = File.createTempFile("feedback-", ".tmp", lockFile.parentFile)
        try {
            pending.outputStream().use { out ->
                keep.forEach { out.write(it) }
                out.write(record)
                out.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending.toPath())
        }
    }

    private companion object {
        val processLock = Any()
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_LINES = 2_000
    }
}
