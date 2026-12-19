package io.github.mangi.nexo.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class TtsProvider { NONE, QWEN, DOUBAO, GEMINI, MINIMAX, LOCAL, AZURE, BAIDU, IFLYTEK, TENCENT, XIAOMI, DEEPSEEK }
