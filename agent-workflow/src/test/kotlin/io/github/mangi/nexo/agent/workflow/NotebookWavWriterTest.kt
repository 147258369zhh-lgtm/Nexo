package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.pcmToWav
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NotebookWavWriterTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun recoveryDropsOnlyAnIncompleteFinalSampleAndPreservesOversizedInput() {
        val file = temp.newFile()
        val header = pcmToWav(ByteArray(0))
        file.writeBytes(header + byteArrayOf(1, 2, 3))
        assertEquals(2L, repairNotebookRecording(file))
        assertArrayEquals(pcmToWav(byteArrayOf(1, 2)), file.readBytes())
        val oversized = header.size + NOTEBOOK_MAX_PCM_BYTES + 2
        RandomAccessFile(file, "rw").use { it.setLength(oversized) }
        assertThrows(IllegalArgumentException::class.java) { repairNotebookRecording(file) }
        assertEquals(oversized, file.length())
        assertArrayEquals(pcmToWav(byteArrayOf(1, 2)), file.inputStream().use { it.readNBytes(header.size + 2) })
    }
}
