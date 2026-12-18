package io.github.zhh_lgtm.nexo.voice

import java.io.IOException

enum class SpeechErrorCode {
    CONFIGURATION, CREDENTIALS, PERMISSION, AUDIO, NETWORK, TIMEOUT, AUTHENTICATION,
    RATE_LIMITED, SERVER, PROTOCOL, NO_SPEECH, BACKPRESSURE, STORAGE,
}

class SpeechFailure(val code: SpeechErrorCode, val userMessage: String) : IOException(userMessage)
