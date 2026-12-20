package io.github.mangi.nexo.agent.skill

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillArchiveQuotaTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun declaredLengthIsCheckedAgainstBothLimitsBeforeOpeningTheStream() {
        val directory = temporaryFolder.newFolder()
        val target = File(directory, "package.zip")
        val quota = SkillArchiveQuota { destination ->
            assertEquals(directory, destination)
            SkillArchiveQuota.MIN_FREE_BYTES + 63L
        }

        val oversized = assertThrows(SkillArchiveQuotaException::class.java) {
            quota.copyArchive({ error("Stream must not open") }, target, declaredBytes = 65, maxArchiveBytes = 64)
        }
        val lowSpace = assertThrows(SkillArchiveQuotaException::class.java) {
            quota.copyArchive({ error("Stream must not open") }, target, declaredBytes = 64, maxArchiveBytes = 64)
        }
        assertEquals(SkillArchiveQuotaReason.ARCHIVE_TOO_LARGE, oversized.reason)
        assertEquals(SkillArchiveQuotaReason.INSUFFICIENT_STAGING_SPACE, lowSpace.reason)
        assertFalse(target.exists())
    }

    @Test
    fun streamCannotExceedTheHardCapWithMissingOrUnderreportedLength() {
        val quota = SkillArchiveQuota { Long.MAX_VALUE }
        val target = temporaryFolder.newFile()
        for (declaredBytes in listOf(-1L, 1L)) {
            val failure = assertThrows(SkillArchiveQuotaException::class.java) {
                quota.copyArchive({ ByteArray(65).inputStream() }, target, declaredBytes, maxArchiveBytes = 64)
            }
            assertEquals(SkillArchiveQuotaReason.ARCHIVE_TOO_LARGE, failure.reason)
            assertEquals(0L, target.length())
        }
        assertEquals(64L, quota.copyArchive({ ByteArray(64).inputStream() }, target, maxArchiveBytes = 64))
        assertEquals(64L, target.length())
    }

    @Test
    fun streamsArchiveLargerThan32MiB() {
        val target = temporaryFolder.newFile()
        val size = 33L * 1024 * 1024
        val quota = SkillArchiveQuota { Long.MAX_VALUE }
        val input = object : java.io.InputStream() {
            var remaining = size
            override fun read(): Int {
                if (remaining == 0L) return -1
                remaining--
                return 0
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0L) return -1
                val count = minOf(length.toLong(), remaining).toInt()
                java.util.Arrays.fill(bytes, offset, offset + count, 0.toByte())
                remaining -= count
                return count
            }
        }
        assertEquals(size, quota.copyArchive({ input }, target))
        assertEquals(size, target.length())
    }

    @Test
    fun streamingRechecksSpaceAndStopsBeforeWritingTheNextChunk() {
        val target = temporaryFolder.newFile()
        val chunkBytes = SkillArchiveQuota.COPY_BUFFER_BYTES
        val initialUsableSpace = SkillArchiveQuota.MIN_FREE_BYTES + chunkBytes
        val quota = SkillArchiveQuota { initialUsableSpace - target.length() }

        val failure = assertThrows(SkillArchiveQuotaException::class.java) {
            quota.copyArchive({ ByteArray(chunkBytes + 1).inputStream() }, target)
        }

        assertEquals(SkillArchiveQuotaReason.INSUFFICIENT_STAGING_SPACE, failure.reason)
        assertEquals(chunkBytes.toLong(), target.length())
    }
}
