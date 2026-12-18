package io.github.mangi.nexo.agent.skill

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

enum class SkillArchiveQuotaReason {
    ARCHIVE_TOO_LARGE,
    INSUFFICIENT_STAGING_SPACE,
}

class SkillArchiveQuotaException(
    val reason: SkillArchiveQuotaReason,
    message: String,
) : IOException(message)

/** Bounds archive bytes separately from extraction and checks the actual destination volume. */
class SkillArchiveQuota(
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {
    fun copyArchive(
        openStream: () -> InputStream,
        target: File,
        declaredBytes: Long = -1L,
        maxArchiveBytes: Long = MAX_ARCHIVE_BYTES,
        digest: MessageDigest? = null,
        checkCancelled: () -> Unit = {},
    ): Long {
        require(maxArchiveBytes >= 0)
        val archiveLimit = minOf(maxArchiveBytes, MAX_ARCHIVE_BYTES)
        val stagingDirectory = requireNotNull(target.parentFile)
        fun archiveTooLarge(): Nothing = throw SkillArchiveQuotaException(
            SkillArchiveQuotaReason.ARCHIVE_TOO_LARGE,
            "Skill 归档超过 $archiveLimit 字节上限",
        )
        checkCancelled()
        if (declaredBytes > archiveLimit) archiveTooLarge()
        requireStagingSpace(stagingDirectory, declaredBytes.coerceAtLeast(0))

        var total = 0L
        openStream().use { input ->
            // Keep writes unbuffered so later free-space probes account for earlier chunks.
            target.outputStream().use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    checkCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > archiveLimit - total) archiveTooLarge()
                    requireStagingSpace(stagingDirectory, count.toLong())
                    output.write(buffer, 0, count)
                    digest?.update(buffer, 0, count)
                    total += count
                }
            }
        }
        requireStagingSpace(stagingDirectory)
        return total
    }

    /** Best-effort headroom for filesystem metadata, install journals and recovery. Not a reservation. */
    fun requireStagingSpace(stagingDirectory: File, nextWriteBytes: Long = 0L) {
        val usableBytes = usableSpace(stagingDirectory)
        if (usableBytes < MIN_FREE_BYTES || nextWriteBytes > usableBytes - MIN_FREE_BYTES) {
            throw SkillArchiveQuotaException(
                SkillArchiveQuotaReason.INSUFFICIENT_STAGING_SPACE,
                "Skill 暂存空间不足（需保留 ${MIN_FREE_BYTES / 1024 / 1024} MiB 可用空间）",
            )
        }
    }

    companion object {
        const val MAX_ARCHIVE_BYTES = 128L * 1024 * 1024
        const val MIN_FREE_BYTES = 32L * 1024 * 1024
        const val COPY_BUFFER_BYTES = 64 * 1024
    }
}
