package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

class SpeechCliBridgeHandler(
    private val asrRunner: suspend (audioPath: String, mode: String, language: String?) -> JSONObject,
    private val ttsRunner: suspend (text: String, outPath: String, voice: String?, language: String?, localOnly: Boolean, runId: String?) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "speech"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("speech", "asr", "Transcribe an audio file using Nexo local Sherpa-ONNX or cloud ASR", EffectClass.READ),
        CliBridgeCommand("speech", "tts", "Synthesize speech to a WAV file in /workspace", EffectClass.REVERSIBLE_WRITE),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "asr" -> handleAsr(request)
        "tts" -> handleTts(request)
        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported speech action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun handleAsr(request: CliBridgeRequest): CliBridgeResponse {
        val audioPath = (request.args["path"] ?: request.args["file"] ?: request.positional.firstOrNull()).orEmpty().trim()
        if (audioPath.isBlank()) {
            return CliBridgeResponse.error("MISSING_AUDIO_PATH", "Usage: nexo speech asr <audio-path> [--local|--cloud]")
        }
        val mode = when {
            request.args["local"].equals("true", ignoreCase = true) -> "local"
            request.args["cloud"].equals("true", ignoreCase = true) -> "cloud"
            else -> "auto"
        }
        val language = request.args["language"]?.trim()?.takeIf(String::isNotEmpty)
        return cliResult {
            val payload = asrRunner(audioPath, mode, language)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("SPEECH_ASR_FAILED", err.message ?: "Speech transcription failed")
        }
    }

    private suspend fun handleTts(request: CliBridgeRequest): CliBridgeResponse {
        val outPath = (request.args["out"] ?: request.args["output"]).orEmpty().trim()
        val text = (request.args["text"] ?: request.positional.joinToString(" ")).trim()
        if (text.isBlank() || outPath.isBlank()) {
            return CliBridgeResponse.error(
                "MISSING_ARGUMENT",
                "Usage: nexo speech tts <text> --out <workspace-wav-path> [--voice <id>] [--local]",
            )
        }
        val voice = request.args["voice"]?.trim()?.takeIf(String::isNotEmpty)
        val language = request.args["language"]?.trim()?.takeIf(String::isNotEmpty)
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        return cliResult {
            val payload = ttsRunner(text, outPath, voice, language, localOnly, request.runId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("SPEECH_TTS_FAILED", err.message ?: "Speech synthesis failed")
        }
    }

    companion object {
        /** Parses standard PCM16 RIFF WAV into 16 kHz mono PCM16 bytes for local ASR runtimes. */
        fun extractPcm16kMono(wav: ByteArray): ByteArray {
            if (wav.size < 4 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF") return wav
            require(wav.size >= 44 && String(wav, 8, 4, Charsets.US_ASCII) == "WAVE") { "Invalid WAV header" }
            val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            val riffSize = buf.getInt(4)
            require(riffSize in 36..(wav.size - 8)) { "Invalid RIFF length" }
            val end = riffSize + 8
            var offset = 12
            var channels = 0
            var sampleRate = 0
            while (offset <= end - 8) {
                val chunkId = String(wav, offset, 4, Charsets.US_ASCII)
                val chunkSize = buf.getInt(offset + 4)
                val dataOffset = offset + 8
                require(chunkSize in 0..(end - dataOffset)) { "Invalid WAV chunk length" }
                if (chunkId == "fmt ") {
                    require(chunkSize >= 16 && buf.getShort(dataOffset).toInt() == 1) { "Expected PCM WAV" }
                    channels = buf.getShort(dataOffset + 2).toInt()
                    sampleRate = buf.getInt(dataOffset + 4)
                    val bitsPerSample = buf.getShort(dataOffset + 14).toInt()
                    require(channels > 0 && sampleRate >= 8_000 && bitsPerSample == 16) { "Expected PCM16 WAV" }
                } else if (chunkId == "data") {
                    require(channels > 0 && chunkSize > 0 && chunkSize % (channels * 2) == 0) { "Invalid WAV frames" }
                    return resample(buf, dataOffset, chunkSize / (channels * 2), channels, sampleRate)
                }
                require(chunkSize % 2 == 0 || chunkSize < end - dataOffset) { "Missing WAV padding" }
                offset = dataOffset + chunkSize + (chunkSize and 1)
            }
            throw IllegalArgumentException("Missing WAV data")
        }

        private fun resample(
            buf: ByteBuffer,
            pcmStart: Int,
            totalFrames: Int,
            channels: Int,
            sampleRate: Int,
        ): ByteArray {
            val outputFrames = (totalFrames.toLong() * 16_000L / sampleRate).coerceAtLeast(1L)
            require(outputFrames <= Int.MAX_VALUE / 2) { "WAV output too large" }
            val mono = ShortArray(totalFrames) { frame ->
                var sum = 0
                for (ch in 0 until channels) {
                    sum += buf.getShort(pcmStart + (frame * channels + ch) * 2).toInt()
                }
                (sum / channels).toShort()
            }
            val resampled = if (sampleRate == 16_000) {
                mono
            } else {
                ShortArray(outputFrames.toInt()) { idx ->
                    val srcPos = (idx.toDouble() * sampleRate) / 16_000.0
                    val lo = srcPos.toInt().coerceIn(0, mono.lastIndex)
                    val hi = (lo + 1).coerceAtMost(mono.lastIndex)
                    val frac = srcPos - lo
                    (mono[lo] + (mono[hi] - mono[lo]) * frac).toInt().toShort()
                }
            }
            val out = ByteArray(resampled.size * 2)
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(resampled)
            return out
        }
    }
}

class VisionCliBridgeHandler(
    private val ocrRunner: suspend (imagePath: String, localOnly: Boolean, modelId: String?) -> JSONObject,
    private val askRunner: suspend (imagePath: String, prompt: String, localOnly: Boolean, modelId: String?) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "vision"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("vision", "ocr", "Extract text from an image or document via Nexo OCR / vision pipeline", EffectClass.READ),
        CliBridgeCommand("vision", "ask", "Ask a question about an image using Nexo vision model pipeline", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "ocr" -> handleOcr(request)
        "ask" -> handleAsk(request)
        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported vision action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun handleOcr(request: CliBridgeRequest): CliBridgeResponse {
        val imagePath = (request.args["path"] ?: request.args["image"] ?: request.positional.firstOrNull()).orEmpty().trim()
        if (imagePath.isBlank()) {
            return CliBridgeResponse.error("MISSING_IMAGE_PATH", "Usage: nexo vision ocr <image-path> [--local] [--model <id>]")
        }
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        val modelId = request.args["model"]?.trim()?.takeIf(String::isNotEmpty)
        return cliResult {
            val payload = ocrRunner(imagePath, localOnly, modelId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("VISION_OCR_FAILED", err.message ?: "Vision OCR failed")
        }
    }

    private suspend fun handleAsk(request: CliBridgeRequest): CliBridgeResponse {
        val imagePath = (request.args["path"] ?: request.args["image"] ?: request.positional.getOrNull(0)).orEmpty().trim()
        val prompt = (
            request.args["prompt"]
                ?: if (request.args["path"] == null && request.args["image"] == null) {
                    request.positional.drop(1).joinToString(" ")
                } else {
                    request.positional.joinToString(" ")
                }
            ).trim()
        if (imagePath.isBlank() || prompt.isBlank()) {
            return CliBridgeResponse.error("MISSING_ARGUMENT", "Usage: nexo vision ask <image-path> <prompt> [--local] [--model <id>]")
        }
        val localOnly = request.args["local"].equals("true", ignoreCase = true)
        val modelId = request.args["model"]?.trim()?.takeIf(String::isNotEmpty)
        return cliResult {
            val payload = askRunner(imagePath, prompt, localOnly, modelId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("VISION_ASK_FAILED", err.message ?: "Vision query failed")
        }
    }
}
