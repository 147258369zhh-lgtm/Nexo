package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.SpeechCredentialField as Field

/** Non-secret connection metadata. Secrets stay with the existing encrypted storage owners. */
enum class ServiceConnection(val title: String, val category: String, vararg val labels: String) {
    WEB_DEEPSEEK("DeepSeek · 独立网页连接", "网页", "API Key"),
    WEB_SEARCH("自定义搜索", "网页", "API Key"),
    WEB_FETCH("自定义读取", "网页", "API Key"),
    CLOUD_DEEPSEEK("DeepSeek · 独立云连接", "云能力", "API Key"),
    CLOUD_BAILIAN("阿里百炼 · 独立云连接", "云能力", "API Key"),
    CLOUD_BAIDU("百度智能云", "云能力", "API Key", "Secret Key"),
    CLOUD_TENCENT("腾讯云", "云能力", "Secret ID", "Secret Key"),
    QWEN_ASR("千问 · 识别", "语音", "API Key"),
    QWEN_TTS("千问 · 朗读", "语音", "API Key"),
    DEEPSEEK_ASR("DeepSeek · 识别", "语音", "API Key"),
    DEEPSEEK_TTS("DeepSeek · 朗读", "语音", "API Key"),
    MIMO_ASR("小米 MiMo · 识别", "语音", "API Key"),
    MIMO_TTS("小米 MiMo · 朗读", "语音", "API Key"),
    DOUBAO_ASR("豆包 · 识别", "语音", "API Key / Access Token"),
    DOUBAO_TTS("豆包 · 朗读", "语音", "API Key / Access Token"),
    GEMINI_TTS("Gemini · 朗读", "语音", "API Key"),
    MINIMAX_TTS("MiniMax · 朗读", "语音", "API Key"),
    AZURE_ASR("Azure · 识别", "语音", "订阅密钥"),
    AZURE_TTS("Azure · 朗读", "语音", "订阅密钥"),
    BAIDU_ASR("百度 · 识别", "语音", "API Key", "Secret Key"),
    BAIDU_TTS("百度 · 朗读", "语音", "API Key", "Secret Key"),
    IFLYTEK_ASR("讯飞 · 识别", "语音", "API Key", "API Secret"),
    IFLYTEK_TTS("讯飞 · 朗读", "语音", "API Key", "API Secret"),
    TENCENT_ASR("腾讯 · 识别", "语音", "Secret ID", "Secret Key"),
    TENCENT_TTS("腾讯 · 朗读", "语音", "Secret ID", "Secret Key"),
    OSS("阿里 OSS · 录音中转", "语音", "AccessKey ID", "AccessKey Secret");

    val speech: List<Field> get() = when (this) {
        QWEN_ASR -> listOf(Field.QWEN_ASR)
        QWEN_TTS -> listOf(Field.QWEN_TTS)
        DEEPSEEK_ASR -> listOf(Field.DEEPSEEK_ASR)
        DEEPSEEK_TTS -> listOf(Field.DEEPSEEK_TTS)
        MIMO_ASR -> listOf(Field.XIAOMI_ASR)
        MIMO_TTS -> listOf(Field.XIAOMI_TTS)
        DOUBAO_ASR -> listOf(Field.DOUBAO_ASR)
        DOUBAO_TTS -> listOf(Field.DOUBAO_TTS)
        GEMINI_TTS -> listOf(Field.GEMINI_TTS)
        MINIMAX_TTS -> listOf(Field.MINIMAX_TTS)
        AZURE_ASR -> listOf(Field.AZURE_ASR)
        AZURE_TTS -> listOf(Field.AZURE_TTS)
        BAIDU_ASR -> listOf(Field.BAIDU_ASR_API_KEY, Field.BAIDU_ASR_SECRET_KEY)
        BAIDU_TTS -> listOf(Field.BAIDU_TTS_API_KEY, Field.BAIDU_TTS_SECRET_KEY)
        IFLYTEK_ASR -> listOf(Field.IFLYTEK_ASR_API_KEY, Field.IFLYTEK_ASR_API_SECRET)
        IFLYTEK_TTS -> listOf(Field.IFLYTEK_TTS_API_KEY, Field.IFLYTEK_TTS_API_SECRET)
        TENCENT_ASR -> listOf(Field.TENCENT_ASR_SECRET_ID, Field.TENCENT_ASR_SECRET_KEY)
        TENCENT_TTS -> listOf(Field.TENCENT_TTS_SECRET_ID, Field.TENCENT_TTS_SECRET_KEY)
        OSS -> listOf(Field.OSS_KEY_ID, Field.OSS_KEY_SECRET)
        else -> emptyList()
    }
}
