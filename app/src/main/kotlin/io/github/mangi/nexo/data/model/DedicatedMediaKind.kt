package io.github.mangi.nexo.data.model

/** Catalog labels are informational; invocation still requires a concrete, authorized adapter. */
internal enum class DedicatedMediaKind(val input: List<String>, val output: List<String>) {
    TRANSCRIPTION(listOf("audio"), listOf("text")),
    SPEECH(listOf("text"), listOf("audio")),
    MUSIC(listOf("text"), listOf("music")),
    VIDEO(listOf("text"), listOf("video"));

    companion object {
        private val transcription = Regex("(?:^|[-_/])(?:whisper|asr|paraformer|sensevoice|gummy|transcribe)(?:$|[-_/.])")
        private val speech = Regex("(?:^|[-_/])(?:tts|cosyvoice|sambert)(?:$|[-_/.0-9])")
        private val music = Regex("(?:^|[-_/])(?:music|lyria|suno|udio)(?:$|[-_/.0-9])")
        private val video = Regex("(?:^|[-_/])(?:t2v|i2v|r2v|ti2v|veo|seedance|sora|kling|runway|luma|hailuo|vidu|cogvideo|pika|video-generation)(?:$|[-_/.0-9])")

        fun fromId(modelId: String): DedicatedMediaKind? {
            val id = modelId.trim().lowercase()
            return when {
                transcription.containsMatchIn(id) -> TRANSCRIPTION
                speech.containsMatchIn(id) -> SPEECH
                music.containsMatchIn(id) -> MUSIC
                video.containsMatchIn(id) -> VIDEO
                else -> null
            }
        }
    }
}
