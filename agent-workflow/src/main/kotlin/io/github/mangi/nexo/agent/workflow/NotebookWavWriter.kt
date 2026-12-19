package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import java.io.File
import java.io.RandomAccessFile

const val NOTEBOOK_MAX_PCM_BYTES = SpeechCaptureFormat.RATE * 2L * 60 * 60
private val notebookWavHeader = pcmToWav(ByteArray(0))
private const val NOTEBOOK_WAV_HEADER_SIZE = 44

/** Checkpointing a valid WAV header also allows recovery after the Android process is killed. */
class NotebookWavWriter(file: File) : AutoCloseable {
    private val output = RandomAccessFile(file, "rw")
    var bytes: Long = 0; private set
    init {
        try {
            output.setLength(0)
            output.write(notebookWavHeader)
            output.fd.sync()
        } catch (error: Exception) {
            runCatching { output.close() }.onFailure(error::addSuppressed)
            throw error
        }
    }
    fun append(data: ByteArray, count: Int = data.size) {
        require(count in 0..data.size && count % 2 == 0)
        require(bytes + count <= NOTEBOOK_MAX_PCM_BYTES) { "已达到 60 分钟，录音已保存" }
        output.seek(NOTEBOOK_WAV_HEADER_SIZE + bytes); output.write(data, 0, count); bytes += count
    }
    fun checkpoint() {
        output.seek(4); output.writeInt(Integer.reverseBytes((36 + bytes).toInt()))
        output.seek(40); output.writeInt(Integer.reverseBytes(bytes.toInt()))
        output.fd.sync()
    }
    override fun close() { try { checkpoint() } finally { output.close() } }
}

/** Only our own journaled recordings are repaired; arbitrary imported WAV files stay untouched. */
fun repairNotebookRecording(file: File): Long {
    if (!file.exists() || file.length() == 0L) return 0
    RandomAccessFile(file, "rw").use { output ->
        val bytes = notebookRecordingPcmSize(output, requireCheckpoint = false)
        output.setLength(NOTEBOOK_WAV_HEADER_SIZE + bytes)
        output.seek(4); output.writeInt(Integer.reverseBytes((36 + bytes).toInt()))
        output.seek(40); output.writeInt(Integer.reverseBytes(bytes.toInt())); output.fd.sync()
        return bytes
    }
}

/** The two length words can be stale after interruption, but all format bytes must match. */
fun notebookRecordingPcmSize(input: RandomAccessFile, requireCheckpoint: Boolean): Long {
    val header = ByteArray(NOTEBOOK_WAV_HEADER_SIZE)
    input.readFully(header)
    require(header.indices.all { it in 4..7 || it in 40..43 || header[it] == notebookWavHeader[it] }) {
        "录音文件格式无效，原文件已保留"
    }
    val available = input.length() - NOTEBOOK_WAV_HEADER_SIZE
    // A partial final sample is recoverable. An oversized journal is not a valid
    // recorder output and truncating it would irreversibly discard the original.
    require(available <= NOTEBOOK_MAX_PCM_BYTES) { "录音文件不完整，原录音已保留" }
    val bytes = available / 2 * 2
    if (requireCheckpoint) {
        val lengths = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        require(bytes == available && lengths.getInt(4).toLong() == bytes + 36 && lengths.getInt(40).toLong() == bytes) {
            "录音文件不完整，原录音已保留"
        }
    }
    return bytes
}
