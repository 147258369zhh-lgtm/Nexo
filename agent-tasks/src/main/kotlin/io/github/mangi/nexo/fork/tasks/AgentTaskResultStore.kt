package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.run.TaskRuntimeReceipt
import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Task-owned receipt: ACK must never leave only a dangling Runtime result id. */
class AgentTaskResultStore(
    context: Context,
    private val encode: (TaskRuntimeReceipt) -> String,
    private val decode: (String) -> TaskRuntimeReceipt,
) : TaskReceiptStore {
    private val root = File(context.applicationContext.filesDir, "workflow-state/automation-results")

    override fun save(taskRunId: String, result: TaskRuntimeReceipt) = synchronized(LOCK) {
        require(taskRunId.isNotBlank() && result.runId.isNotBlank())
        check(root.mkdirs() || root.isDirectory) { "无法创建自动任务结果目录" }
        val file = file(result.runId)
        val receipt = JSONObject().put("taskRunId", taskRunId)
            .put("result", encode(result)).toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(receipt)
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
        // Android AtomicFile can log a failed rename without throwing. Never ACK an older receipt.
        file.openRead().use { input ->
            val buffer = ByteArray(32 * 1024)
            var offset = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(count <= receipt.size - offset) { "任务回执长度不符" }
                for (index in 0 until count) {
                    check(receipt[offset + index] == buffer[index]) { "任务回执写入校验失败" }
                }
                offset += count
            }
            check(offset == receipt.size) { "任务回执写入不完整" }
        }
    }

    override fun read(runtimeRunId: String, taskRunId: String?): TaskRuntimeReceipt? = synchronized(LOCK) {
        val file = file(runtimeRunId)
        if (Files.notExists(file.baseFile.toPath()) && Files.notExists(File(file.baseFile.path + ".bak").toPath())) return null
        val receipt = JSONObject(file.openRead().bufferedReader().use { it.readText() })
        require(taskRunId == null || receipt.opt("taskRunId") == taskRunId) { "任务结果归属不匹配" }
        return decode(receipt.getString("result"))
            .also { require(it.runId == runtimeRunId) }
    }

    /** Take the file snapshot before reading Room. New arrivals must wait for the next sweep. */
    suspend fun prune(
        now: Long = System.currentTimeMillis(),
        maxAgeMillis: Long = MAX_RECEIPT_AGE_MILLIS,
        maxFiles: Int = MAX_RECEIPT_FILES,
        pendingTaskIds: suspend () -> Collection<String>,
    ): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        require(maxAgeMillis > 0 && maxFiles > 0)
        val snapshot = synchronized(LOCK) {
            root.listFiles { file -> file.isFile && file.name.endsWith(".json") }
                .orEmpty().map { file -> file to file.lastModified() }
                .sortedWith(compareByDescending<Pair<File, Long>> { it.second }.thenByDescending { it.first.name })
        }
        if (snapshot.size <= maxFiles && snapshot.none { it.second <= now - maxAgeMillis }) return@withContext 0
        val pending = pendingTaskIds().toHashSet()
        var removed = 0
        for ((index, entry) in snapshot.withIndex()) {
            val operation = kotlinx.coroutines.currentCoroutineContext()
            operation.ensureActive()
            val (file, modified) = entry
            if (index < maxFiles && modified > now - maxAgeMillis) continue
            synchronized(LOCK) {
                if (!file.isFile || file.lastModified() != modified) return@synchronized
                val atomic = AtomicFile(file)
                // Workflow steps may have their own runtime IDs. Protect the entire active task.
                val owner = try {
                    JSONObject(atomic.openRead().bufferedReader().use { it.readText() }).opt("taskRunId") as? String
                } catch (failure: java.io.IOException) {
                    operation.ensureActive()
                    if (failure is java.io.InterruptedIOException || Thread.currentThread().isInterrupted) throw failure
                    android.util.Log.w("NexoTasks", "Skipping unreadable task receipt during retention")
                    return@synchronized
                } catch (failure: org.json.JSONException) {
                    android.util.Log.w("NexoTasks", "Skipping malformed task receipt during retention")
                    return@synchronized
                }
                operation.ensureActive()
                if (owner.isNullOrBlank() || owner in pending || file.lastModified() != modified) return@synchronized
                atomic.delete()
                if (Files.notExists(file.toPath())) removed++
            }
        }
        removed
    }

    private fun file(id: String): AtomicFile {
        val key = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return AtomicFile(File(root, "$key.json"))
    }

    private companion object {
        val LOCK = Any()
        const val MAX_RECEIPT_AGE_MILLIS = 90L * 24L * 60L * 60L * 1_000L
        const val MAX_RECEIPT_FILES = 256
    }
}
