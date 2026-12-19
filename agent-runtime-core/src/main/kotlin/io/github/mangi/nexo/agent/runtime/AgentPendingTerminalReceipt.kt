package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.util.AtomicFile
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A staged result can be recovered only after its exact reference is committed in the ledger. */
object AgentPendingTerminalReceipt {
    @Serializable
    data class Receipt(
        val reference: String,
        val handoffId: String,
        val source: String,
        val owner: String,
        val dismissEntrySurface: Boolean,
        val createdAt: Long,
        val result: AgentRuntimeWire.RunResult,
    ) {
        fun completed() = AgentRuntimeWire.CompletedRun(
            AgentRuntimeWire.EntryHandoff(handoffId, source, owner, dismissEntrySurface), result, createdAt,
        )
    }

    @Synchronized
    fun stage(context: Context, handoff: AgentRuntimeWire.EntryHandoff, result: AgentRuntimeWire.RunResult): Receipt {
        require(result.runId.isNotBlank() && result.contextSnapshotRef.isBlank())
        val reference = "nexo-result://${UUID.randomUUID()}"
        val transcript = if (result.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) emptyList() else
            AgentConversationCodec.decodeTranscript(AgentConversationCodec.encodeTranscriptForStorage(result.transcript))
        val receipt = Receipt(reference, handoff.id, handoff.source, handoff.payload,
            handoff.dismissEntrySurfaceOnForegroundOperation, System.currentTimeMillis(), result.copy(transcript = transcript))
        val file = file(context, result.runId)
        check(file.baseFile.parentFile?.let { it.isDirectory || it.mkdirs() || it.isDirectory } == true)
        // AtomicFile.finishWrite only logs a failed rename. Never commit a ledger reference
        // until the replacement is durable and the rename has actually succeeded.
        val target = file.baseFile
        val temp = File.createTempFile("receipt-", ".tmp", target.parentFile)
        try {
            FileOutputStream(temp).use { output ->
                output.write(Json.encodeToString(receipt).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            locked(context) {
                // Finish legacy AtomicFile recovery before replacing its base file.
                if (File(target.path + ".bak").exists()) {
                    file.openRead().close()
                    check(!File(target.path + ".bak").exists()) { "TERMINAL_RECEIPT_RECOVERY_FAILED" }
                }
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
        return receipt
    }

    @Synchronized
    fun read(context: Context, runId: String): Receipt? = locked(context) {
        read(file(context, runId))?.takeIf { it.result.runId == runId }
    }

    internal fun recoverAll(context: Context, onFailure: (Throwable) -> Unit): Sequence<Receipt> =
        directory(context).listFiles().orEmpty().asSequence()
            .filter { it.name.endsWith(".json") }
            .mapNotNull { entry ->
                try {
                    readEntry(context, entry)?.also {
                        check(file(context, it.result.runId).baseFile == entry) { "TERMINAL_RECEIPT_NAME_MISMATCH" }
                    }
                } catch (failure: Exception) {
                    onFailure(failure)
                    null
                }
            }

    /** Never delete a replacement staged while a Room call was suspended. */
    @Synchronized
    internal fun discardIfCurrent(context: Context, snapshot: Receipt) {
        val id = snapshot.result.runId
        locked(context) {
            val current = file(context, id)
            val stored = read(current)
            if (stored?.reference == snapshot.reference && stored.result.runId == id) current.delete()
        }
    }

    @Synchronized
    fun discard(context: Context, runId: String) = locked(context) { file(context, runId).delete() }

    @Synchronized
    private fun readEntry(context: Context, entry: File): Receipt? = locked(context) { read(AtomicFile(entry)) }

    // The app and runtime may race between reading a reference and acknowledging it.
    private inline fun <T> locked(context: Context, action: () -> T): T {
        val lock = File(context.applicationContext.noBackupFilesDir, ".terminal-receipts.lock")
        check(!Files.isSymbolicLink(lock.toPath()))
        return RandomAccessFile(lock, "rw").use { handle -> handle.channel.lock().use { action() } }
    }

    private fun read(file: AtomicFile): Receipt? {
        val input = try { file.openRead() } catch (_: FileNotFoundException) { return null }
        return input.use { Json.decodeFromString<Receipt>(it.readBytes().decodeToString(throwOnInvalidSequence = true)) }
    }

    private fun file(context: Context, runId: String): AtomicFile {
        val hash = MessageDigest.getInstance("SHA-256").digest(runId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return AtomicFile(File(directory(context), "$hash.json"))
    }

    private fun directory(context: Context) = File(context.applicationContext.noBackupFilesDir, "terminal-receipts")
}
