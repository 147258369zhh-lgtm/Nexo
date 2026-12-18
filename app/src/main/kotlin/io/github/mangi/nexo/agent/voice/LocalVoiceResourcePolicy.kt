package io.github.mangi.nexo.agent.voice

import android.content.ComponentCallbacks2
import io.github.zhh_lgtm.nexo.voice.LocalVoiceResourcePolicy as VoicePolicy

@Suppress("DEPRECATION")
internal object LocalVoiceResourcePolicy {
    fun releaseTargets(level: Int, speaking: Boolean, listening: Boolean): List<LocalSpeechKind> =
        VoicePolicy.releaseTargets(
            low = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            critical = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            speaking = speaking,
            listening = listening,
        )
}
