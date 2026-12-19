package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig

internal fun MaintenanceEligibility.reason(context: Context, settings: MemoryAutomationSettings, config: ModelConfig?,
    manual: Boolean, budgetExhausted: Boolean = false, now: Long = System.currentTimeMillis()): String? {
    if (MemoryAutomationCapture.activeRuns.get() > 0) return "等待 Agent 任务完成"
    if (io.github.mangi.nexo.agent.workflow.NotebookRecording.state.value.active ||
        io.github.mangi.nexo.agent.voice.LocalSpeechRuntime.hasActiveAudio()) return "等待录音或语音处理结束"
    if (io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.foregroundBusy()) return "等待本地推理结束"
    val visible = AppForegroundState.isVisible
    val embeddedLocal = config?.isEmbeddedLocalTextModel() == true
    if (!manual && embeddedLocal && visible) return "应用在前台"
    return deviceReason(context, settings, embeddedLocal, manual, visible, now, budgetExhausted)
}
