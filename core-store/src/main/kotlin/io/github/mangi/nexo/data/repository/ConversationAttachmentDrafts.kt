package io.github.mangi.nexo.data.repository

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.zhh_lgtm.nexo.kernel.api.AgentFileReference
import io.github.zhh_lgtm.nexo.kernel.api.FileReferenceKind
import io.github.zhh_lgtm.nexo.kernel.api.PendingFileReferenceDraft
import io.github.zhh_lgtm.nexo.kernel.api.PendingImageDraft
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject

/** Serialized IO, atomic metadata and owned image bytes. No picker permission is needed after save. */
class ConversationAttachmentDrafts internal constructor(
    private val context: Context,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    class Lease internal constructor(val subject: ConversationSubject, internal val epoch: Long, internal val generation: Long)
    private val lock = Any()
    private val epochs = mutableMapOf<ConversationSubject, Long>()
    private var generation = 0L
    private val pending = mutableMapOf<ConversationSubject, ConversationAttachments>()
    private val failures = mutableMapOf<ConversationSubject, Throwable>()
    private var clearFailure: Throwable? = null
    private class Command(val run: suspend () -> Unit, val fail: (Throwable) -> Unit)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val worker = scope.launch(Dispatchers.IO) { for (command in commands) command.run() }
    init {
        worker.invokeOnCompletion { failure ->
            commands.close(failure)
            while (true) {
                val command = commands.tryReceive().getOrNull() ?: break
                command.fail(failure ?: IllegalStateException("Attachment draft store closed"))
            }
        }
    }
    private val directory get() = File(context.filesDir, "conversation_attachment_drafts")
    // These bytes may also be referenced by an accepted message. Clearing drafts must not delete them.
    private val blobs get() = File(context.filesDir, "conversation_attachment_images")

    fun open(subject: ConversationSubject): Lease = synchronized(lock) { Lease(subject, epochs[subject] ?: 0, generation) }
    fun isValid(lease: Lease): Boolean = synchronized(lock) {
        lease.generation == generation && lease.epoch == (epochs[lease.subject] ?: 0)
    }
    private fun file(subject: ConversationSubject) = AtomicFile(File(directory, digest(subject.key) + ".json"))

    private fun <T> enqueue(block: suspend () -> T): Deferred<T> {
        val result = CompletableDeferred<T>()
        if (commands.trySend(Command({ result.completeWith(runCatching { block() }) }, { result.completeExceptionally(it) })).isFailure)
            result.completeExceptionally(IllegalStateException("Attachment draft store closed"))
        return result
    }

    suspend fun load(lease: Lease): ConversationAttachments = enqueue {
        if (!isValid(lease)) return@enqueue ConversationAttachments()
        synchronized(lock) { pending[lease.subject] } ?: run {
            val source = file(lease.subject)
            if (!source.baseFile.exists() && !File(source.baseFile.path + ".bak").exists()) ConversationAttachments()
            else decode(source.openRead().bufferedReader().use { it.readText() })
        }
    }.await()

    fun save(lease: Lease, value: ConversationAttachments): Deferred<Unit> = synchronized(lock) {
        if (!isValid(lease)) return@synchronized CompletableDeferred(Unit)
        val frozen = value.snapshot()
        pending[lease.subject] = frozen
        enqueue {
            try {
                // Commands admitted before a delete/import finish before its queued clear.
                write(lease.subject, frozen)
                synchronized(lock) {
                    if (pending[lease.subject] === frozen) pending.remove(lease.subject)
                    failures.remove(lease.subject)
                }
                Unit
            } catch (failure: Exception) {
                synchronized(lock) { failures[lease.subject] = failure }
                throw failure
            }
        }
    }

    fun remove(subject: ConversationSubject): Deferred<Unit> = synchronized(lock) {
        epochs[subject] = (epochs[subject] ?: 0) + 1
        pending.remove(subject)
        enqueue {
            try {
                deleteMetadata(subject)
                synchronized(lock) { failures.remove(subject) }
                Unit
            } catch (failure: Exception) {
                synchronized(lock) { failures[subject] = failure }
                throw failure
            }
        }
    }

    fun clearAll(): Deferred<Unit> = synchronized(lock) {
        generation++
        epochs.clear()
        pending.clear()
        enqueue {
            try {
                check(directory.deleteRecursively()) { "Cannot clear attachment drafts" }
                synchronized(lock) {
                    failures.clear()
                    clearFailure = null
                }
            } catch (failure: Exception) {
                synchronized(lock) { clearFailure = failure }
                throw failure
            }
        }
    }

    suspend fun flush() { enqueue { synchronized(lock) { clearFailure ?: failures.values.firstOrNull() }?.let { throw it } }.await() }

    /** Own bytes before a meeting submission so history/backup do not depend on data URLs or grants. */
    suspend fun materialize(value: ConversationAttachments): ConversationAttachments {
        val frozen = value.snapshot()
        return enqueue { owned(frozen) }.await()
    }

    private fun ConversationAttachments.snapshot() = copy(
        images = images.toList(), files = files.toList(), selectedSkillIds = selectedSkillIds.toList(),
    )

    private fun owned(value: ConversationAttachments): ConversationAttachments {
        require(value.images.size <= 24 && value.files.size <= 64) { "Too many draft attachments" }
        require(value.selectedSkillIds.size <= 3) { "Too many selected Skills" }
        return value.copy(images = value.images.map { image ->
            image.copy(uri = ownImage(image.uri), dataUrl = ownImage(image.dataUrl))
        })
    }

    private fun ownImage(reference: String): String {
        val maxImageBytes = AgentRuntimeLimitsStore.current().imageSingleMaxMb.toLong().coerceAtLeast(1L) * 1024L * 1024L
        val maxBase64Chars = (maxImageBytes * 4L / 3L + 4096L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val bytes = when {
            reference.startsWith("data:image/", true) -> {
                val encoded = reference.substringAfter("base64,", "")
                require(encoded.isNotEmpty() && encoded.length <= maxBase64Chars) { "Invalid attachment image" }
                Base64.decode(encoded, Base64.DEFAULT)
            }
            reference.startsWith("file:") -> File(Uri.parse(reference).path ?: "").takeIf(File::isFile)?.let { source ->
                val length = source.length()
                require(length in 1..maxImageBytes) { "Attachment image too large" }
                source.inputStream().buffered().use { input ->
                    val data = ByteArray(length.toInt())
                    java.io.DataInputStream(input).readFully(data)
                    check(input.read() == -1) { "Attachment changed during import" }
                    data
                }
            }
            else -> null
        } ?: return reference
        require(bytes.isNotEmpty() && bytes.size.toLong() <= maxImageBytes) { "Attachment image too large" }
        check((blobs.isDirectory || blobs.mkdirs() || blobs.isDirectory) && !Files.isSymbolicLink(blobs.toPath())) {
            "Cannot create attachment storage"
        }
        val target = AtomicFile(File(blobs, digestBytes(bytes) + ".image"))
        synchronized(blobLock) {
            if (!target.committed(bytes)) atomicWrite(target, bytes)
        }
        return fileUri(target.baseFile)
    }

    private fun deleteMetadata(subject: ConversationSubject) {
        val target = file(subject)
        target.delete()
        check(listOf("", ".bak", ".new").all {
            Files.notExists(File(target.baseFile.path + it).toPath(), NOFOLLOW_LINKS)
        }) { "Cannot delete attachment draft" }
    }

    private fun write(subject: ConversationSubject, value: ConversationAttachments) {
        if (value.isEmpty) { deleteMetadata(subject); return }
        val stable = owned(value)
        check((directory.isDirectory || directory.mkdirs()) && !Files.isSymbolicLink(directory.toPath())) {
            "Cannot create draft storage"
        }
        atomicWrite(file(subject), encode(stable).toByteArray(Charsets.UTF_8))
    }

    private fun AtomicFile.committed(bytes: ByteArray): Boolean =
        listOf(".new", ".bak").all { Files.notExists(File(baseFile.path + it).toPath(), NOFOLLOW_LINKS) } &&
            baseFile.hasExactBytes(bytes)

    private fun atomicWrite(target: AtomicFile, bytes: ByteArray) {
        check(listOf("", ".new", ".bak").none { Files.isSymbolicLink(File(target.baseFile.path + it).toPath()) }) {
            "Invalid attachment destination"
        }
        val output = target.startWrite()
        try { output.write(bytes); target.finishWrite(output) }
        catch (failure: Throwable) {
            try { target.failWrite(output) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        if (!target.committed(bytes)) {
            // AtomicFile may report success but leave the staged file when replacing an existing file.
            val staged = File(target.baseFile.path + ".new")
            check(staged.hasExactBytes(bytes) && Files.notExists(File(target.baseFile.path + ".bak").toPath(), NOFOLLOW_LINKS)) {
                "Cannot verify staged attachment draft"
            }
            Files.move(staged.toPath(), target.baseFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            check(target.committed(bytes)) { "Cannot commit attachment draft" }
        }
    }

    fun encode(value: ConversationAttachments): String = JSONObject().put("version", 1)
        .put("images", JSONArray().apply { value.images.forEach { image -> put(JSONObject()
            .put("id", image.id).put("uri", portable(image.uri)).put("preview", portable(image.dataUrl)).put("mime", image.mimeType)) } })
        .put("files", JSONArray().apply { value.files.forEach { file -> put(JSONObject()
            .put("id", file.id).put("name", file.reference.displayName).put("path", portable(file.reference.absolutePath))
            .put("kind", file.reference.kind.name).put("sourceUri", file.reference.sourceUri)) } })
        .put("selectedSkillIds", JSONArray().apply { value.selectedSkillIds.forEach { put(it) } }).toString()

    fun decode(encoded: String): ConversationAttachments {
        val root = JSONObject(encoded)
        require(root.getInt("version") == 1) { "Unsupported attachment draft version" }
        val images = root.getJSONArray("images")
        val files = root.getJSONArray("files")
        val selectedSkillIds = root.optJSONArray("selectedSkillIds")?.let { array ->
            require(array.length() <= 3) { "Too many selected Skills" }
            (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf(String::isNotBlank) }
        }.orEmpty()
        require(images.length() <= 24 && files.length() <= 64)
        return ConversationAttachments(
            List(images.length()) { index -> images.getJSONObject(index).let {
                PendingImageDraft(it.getString("id"), local(it.getString("uri")), local(it.getString("preview")), it.getString("mime"))
            } },
            List(files.length()) { index -> files.getJSONObject(index).let {
                PendingFileReferenceDraft(it.getString("id"), AgentFileReference(it.getString("name"), local(it.getString("path")),
                    FileReferenceKind.valueOf(it.getString("kind")), it.optString("sourceUri").takeIf(String::isNotEmpty)))
            } },
            selectedSkillIds.distinct(),
        )
    }

    private fun portable(reference: String): String {
        val path = if (reference.startsWith("file:")) Uri.parse(reference).path.orEmpty() else reference
        val prefix = if (reference.startsWith("file:")) context.filesDir.toURI().path.trimEnd('/') + "/"
            else context.filesDir.absolutePath + File.separator
        return if (path.startsWith(prefix)) (if (reference.startsWith("file:")) "nexo-file:" else "nexo-path:") + path.removePrefix(prefix) else reference
    }
    private fun local(reference: String): String {
        val isUri = reference.startsWith("nexo-file:")
        if (!isUri && !reference.startsWith("nexo-path:")) return reference
        val relative = reference.substringAfter(':')
        val target = File(context.filesDir, relative).canonicalFile
        require(target.path.startsWith(context.filesDir.canonicalPath + File.separator)) { "Invalid attachment path" }
        return if (isUri) fileUri(target) else target.path
    }

    internal fun close() { commands.close(); worker.cancel() }

    private fun fileUri(file: File): String =
        if (File.separatorChar == '/') Uri.fromFile(file).toString() else file.toURI().toString()

    companion object {
        private val blobLock = Any()
        private fun digest(value: String) = digestBytes(value.toByteArray(Charsets.UTF_8))
        private fun digestBytes(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        @Volatile private var instance: ConversationAttachmentDrafts? = null
        fun get(context: Context): ConversationAttachmentDrafts = synchronized(this) {
            val app = context.applicationContext
            instance?.takeIf { it.context === app } ?: ConversationAttachmentDrafts(app).also { instance?.close(); instance = it }
        }
    }
}
