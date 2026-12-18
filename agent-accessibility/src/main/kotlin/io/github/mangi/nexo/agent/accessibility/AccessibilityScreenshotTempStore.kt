package io.github.mangi.nexo.agent.accessibility

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID

/** Bounded, one-shot handoff for screenshots crossing the same-UID accessibility Binder. */
class AccessibilityScreenshotTempStore(
    private val cacheRoot: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val directory = File(cacheRoot, DIRECTORY_NAME).canonicalFile

    fun write(writer: (OutputStream) -> Boolean): String? = synchronized(LOCK) { runCatching {
        cleanup()
        check(directory.isDirectory || directory.mkdirs())
        val file = File(directory, "shot_${UUID.randomUUID()}.png")
        val successful = try {
            FileOutputStream(file).use(writer)
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
        if (!successful || !file.isFile || file.length() !in 1..MAX_FILE_BYTES) {
            file.delete()
            return null
        }
        file.setLastModified(nowMillis())
        cleanup()
        file.absolutePath.takeIf { file.exists() }
    }.getOrNull() }

    /** The path must be a cache entry owned by this store; it is deleted even on decode failure. */
    fun <T> consume(path: String, read: (File) -> T): T? = synchronized(LOCK) {
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        if (file.parentFile != directory || !FILE_NAME.matches(file.name) ||
            !file.isFile || file.length() !in 1..MAX_FILE_BYTES || nowMillis() - file.lastModified() > MAX_AGE_MS
        ) {
            if (file.parentFile == directory && FILE_NAME.matches(file.name)) file.delete()
            cleanup()
            return null
        }
        try { read(file) } catch (_: Throwable) { null } finally {
            file.delete()
            cleanup()
        }
    }

    fun cleanup() {
        synchronized(LOCK) {
        if (!directory.isDirectory) return
        val entries = directory.listFiles()?.filter { it.isFile && FILE_NAME.matches(it.name) }
            ?.sortedByDescending(File::lastModified).orEmpty()
        var kept = 0
        var bytes = 0L
        entries.forEach { file ->
            val age = nowMillis() - file.lastModified()
            if (age < 0 || age > MAX_AGE_MS || file.length() > MAX_FILE_BYTES ||
                kept >= MAX_FILE_COUNT || bytes + file.length() > MAX_TOTAL_BYTES
            ) {
                file.delete()
            } else {
                kept++
                bytes += file.length()
            }
        }
        directory.listFiles()?.filter(File::isDirectory)?.forEach(File::deleteRecursively)
        }
    }

    companion object {
        const val DIRECTORY_NAME = "a11y_ipc"
        const val MAX_AGE_MS = 5 * 60 * 1000L
        const val MAX_FILE_BYTES = 24L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 48L * 1024 * 1024
        const val MAX_FILE_COUNT = 4
        private val FILE_NAME = Regex("shot_[0-9a-f-]{36}\\.png")
        private val LOCK = Any()
    }
}
