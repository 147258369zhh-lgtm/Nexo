package io.github.mangi.nexo.data.repository

import java.io.ByteArrayInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalModelTransferWriteTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun outputWriteFailureIsDistinguishedFromNetworkFailure() = runBlocking {
        val part = temp.newFile()
        val failure = runCatching {
            copyResponseBody(ByteArrayInputStream(ByteArray(300_000)), part, 0, null, null,
                onProgress = { _, _ -> }, openOutput = { file, _ ->
                    object : FileOutputStream(file) {
                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            throw IOException("disk full")
                        }
                    }
                })
        }.exceptionOrNull()
        assertTrue(failure is ModelWriteException)
        assertEquals("disk full", failure?.cause?.message)
    }
}
