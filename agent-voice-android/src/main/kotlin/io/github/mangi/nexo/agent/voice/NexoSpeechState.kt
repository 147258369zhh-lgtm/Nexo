package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.application.api.VoiceSessionSnapshot

enum class NexoSpeechPhase { IDLE, STARTING, LISTENING, RECOGNIZING }

data class NexoSpeechState(
    val phase: NexoSpeechPhase = NexoSpeechPhase.IDLE,
    val errorRes: Int? = null,
    val message: String? = null,
    val configureAvailable: Boolean = false,
    val feedbackIsError: Boolean = true,
    /** 用户正按住麦克风说话：松手才结束，界面保持输入栏而不切到语音态。 */
    val holdToTalk: Boolean = false,
    /** 助手正在朗读：此时麦克风默认闭合，界面入口变成“打断”。 */
    val speaking: Boolean = false,
    /** 朗读期间回声消除可用，说一句话就能打断。 */
    val bargeInArmed: Boolean = false,
    /** 用户手动暂停双工监听/打断采集（不终止当前朗读）。 */
    val duplexMuted: Boolean = false,
    /** Task-facing phase; independent duplex capture is reported by bargeInArmed. */
    val canonical: VoiceSessionSnapshot = VoiceSessionSnapshot(),
) {
    val active: Boolean get() = phase != NexoSpeechPhase.IDLE
    val hasFeedback: Boolean get() = !message.isNullOrBlank() || errorRes != null
}
