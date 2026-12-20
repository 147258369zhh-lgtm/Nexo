package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The caller supplies one authorized recognizer for the whole recording and runs on an IO dispatcher. */
suspend fun transcribeNotebookWav(
    file: File,
    recognize: suspend (pcm: ByteArray, wav: ByteArray) -> String,
): String {
    require(file.length() <= NOTEBOOK_MAX_PCM_BYTES + 65536L) { "录音超过长度限制" }
    if (file.length() <= SpeechCaptureFormat.MAX_BYTES + 44L) {
        val wav = file.readBytes()
        return recognize(notepadWavPcm(wav), wav)
    }
    // Long recordings use the recorder's fixed WAV header. Only hold one minute of audio at a time.
    return RandomAccessFile(file, "r").use { input ->
        require(notebookRecordingPcmSize(input, requireCheckpoint = true) > 0) { "没有可转写的录音" }
        buildString {
            while (input.filePointer < input.length()) {
                currentCoroutineContext().ensureActive()
                val size = minOf(SpeechCaptureFormat.MAX_BYTES.toLong(), input.length() - input.filePointer)
                val bytes = ByteArray(size.toInt())
                input.readFully(bytes)
                if (isNotEmpty()) appendLine()
                val wav = pcmToWav(bytes)
                append(recognize(notepadWavPcm(wav), wav))
                require(length <= 256_000) { "转写文字超过单篇笔记上限，原录音已保留" }
            }
        }
    }
}
