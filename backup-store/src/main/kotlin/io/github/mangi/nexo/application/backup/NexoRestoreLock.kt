package io.github.mangi.nexo.application.backup

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutexLock

/**
 * Cross-operation & cross-process lock + atomic control state machine in `dataDir/nexo_restore_control/`.
 *
 * Combines an in-process [ReentrantLock] (preventing JVM `OverlappingFileLockException`) with an
 * OS-level [FileChannel.lock] so staging and startup apply can never interleave.
 */
object NexoRestoreLock {
    const val CONTROL_DIR_NAME: String = "nexo_restore_control"
    const val STATE_PENDING: String = "pending"
    const val STATE_APPLYING: String = "applying"
    const val STATE_COMMITTED: String = "committed"

    @PublishedApi internal const val LOCK_FILE_NAME = ".restore.lock"
    private const val STATE_FILE_NAME = "state"
    private const val RESULT_FILE_NAME = "result"
    private const val STAGED_DIR_NAME = "staged"
    private const val ROLLBACK_DIR_NAME = "rollback"
    private const val STAGED_SECRETS_FILE_NAME = "secrets.enc"
    private const val PENDING_SETTINGS_FILE_NAME = "pending_settings.json"

    @PublishedApi internal val processLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val processMutexes = ConcurrentHashMap<String, Mutex>()

    fun controlDir(context: Context): File = File(context.applicationContext.dataDir, CONTROL_DIR_NAME)

    fun stateFile(context: Context): File = File(controlDir(context), STATE_FILE_NAME)

    fun resultFile(context: Context): File = File(controlDir(context), RESULT_FILE_NAME)

    fun stagedDir(context: Context): File = File(controlDir(context), STAGED_DIR_NAME)

    fun rollbackDir(context: Context): File = File(controlDir(context), ROLLBACK_DIR_NAME)

    fun stagedSecretsFile(context: Context): File = File(controlDir(context), STAGED_SECRETS_FILE_NAME)

    fun pendingSettingsFile(context: Context): File = File(controlDir(context), PENDING_SETTINGS_FILE_NAME)

    inline fun <T> withExclusiveLock(context: Context, block: () -> T): T {
        val control = controlDir(context)
        control.mkdirs()
        val lockFile = File(control, LOCK_FILE_NAME)
        val key = runCatching { lockFile.canonicalPath }.getOrElse { lockFile.absolutePath }
        val threadLock = processLocks.computeIfAbsent(key) { ReentrantLock() }
        return threadLock.withLock {
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    block()
                }
            }
        }
    }

    /** Coroutine-safe exclusive lock for suspend callers so thread hops never trip [ReentrantLock.unlock]. */
    suspend fun <T> withExclusiveLockSuspend(context: Context, block: suspend () -> T): T {
        val control = controlDir(context)
        control.mkdirs()
        val lockFile = File(control, LOCK_FILE_NAME)
        val key = runCatching { lockFile.canonicalPath }.getOrElse { lockFile.absolutePath }
        val mutex = processMutexes.computeIfAbsent(key) { Mutex() }
        return mutex.withMutexLock {
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    block()
                }
            }
        }
    }

    fun hasPendingRestore(context: Context): Boolean =
        readState(context) in setOf(STATE_PENDING, STATE_APPLYING)

    fun readState(context: Context): String? = readControl(stateFile(context))?.trim()?.takeIf(String::isNotEmpty)

    fun writeState(context: Context, state: String, onPublished: () -> Unit = {}) {
        val file = stateFile(context)
        file.parentFile?.mkdirs()
        writeControl(file, state, onPublished)
    }

    fun deleteState(context: Context) {
        deleteControl(stateFile(context))
    }

    fun readResult(context: Context): String? =
        resultFile(context).takeIf { it.isFile }?.readText(Charsets.UTF_8)

    fun writeResult(context: Context, message: String) {
        val file = resultFile(context)
        file.parentFile?.mkdirs()
        writeControl(file, message)
    }

    fun clearResult(context: Context) {
        deleteControl(resultFile(context))
    }

    @Synchronized
    fun readControl(file: File): String? {
        fun read(path: Path): String? = try {
            String(Files.readAllBytes(path), Charsets.UTF_8)
        } catch (_: NoSuchFileException) {
            null
        }
        return read(File(file.path + ".bak").toPath()) ?: read(file.toPath())
    }

    @Synchronized
    fun writeControl(file: File, text: String, onPublished: () -> Unit = {}) {
        file.parentFile?.mkdirs()
        val target = file.toPath()
        val backup = File(file.path + ".bak").toPath()
        if (Files.exists(backup, NOFOLLOW_LINKS)) {
            Files.move(backup, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDirectory(target.parent)
        }
        val temporary = File(file.path + ".writing")
        try {
            temporary.outputStream().use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            Files.move(temporary.toPath(), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            onPublished()
            syncDirectory(target.parent)
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }

    @Synchronized
    fun deleteControl(file: File) {
        for (suffix in listOf(".new", ".writing", "", ".bak")) {
            Files.deleteIfExists(File(file.path + suffix).toPath())
        }
        file.parentFile?.takeIf { it.isDirectory }?.let { syncDirectory(it.toPath()) }
    }

    fun syncDirectory(directory: Path) {
        if (File.separatorChar == '/') {
            runCatching { FileChannel.open(directory).use { it.force(true) } }
        }
    }
}
