package io.github.mangi.nexo.ui.voice.assistant

import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.ui.components.LocalVoiceApproval
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.nexo.agent.voice.AssistantOverlayViewFactory
import io.github.mangi.nexo.agent.voice.SpeechPlaybackController
import io.github.mangi.nexo.application.conversation.AgentMessageUi
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.AppearanceSettingsRepository
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.voice.LocalSpeechPlayback
import io.github.mangi.nexo.ui.voice.LocalSpeechPlaybackEnabled
import io.github.mangi.nexo.ui.voice.SpeechPlaybackErrors
import io.github.mangi.nexo.ui.voice.openSpeechSettings
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled

internal object ComposeAssistantOverlayViewFactory : AssistantOverlayViewFactory {
    override fun createProjection() = AssistantOverlayRunProjection()

    override fun create(
        context: Context,
        owner: SavedStateRegistryOwner,
        playback: SpeechPlaybackController,
        state: () -> AssistantOverlayViewFactory.State,
        callbacks: AssistantOverlayViewFactory.Callbacks,
    ): AssistantOverlayViewFactory.Surface {
        val view = ComposeView(context).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isFocusableInTouchMode = true
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow()
                    .collectAsStateWithLifecycle(initialValue = AppearanceSettings())
                AgentAppTheme(appearance = appearance, applyInterfaceScale = false) {
                    val current = state()
                    // ColorOS 在 Overlay 窗口切换期间可能短暂使用软件画布；RuntimeShader
                    // 无法在该画布绘制，因此浮窗统一使用 Miuix 的圆角回退路径。
                    CompositionLocalProvider(
                        LocalSquircleEnabled provides false,
                        LocalVoiceApproval provides { approvalId: String ->
                            try {
                                context.startActivity(NexoUiContract.launchIntent(context)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                                PendingApprovalInboxService.openSheet(approvalId = approvalId)
                                callbacks.onClose()
                            } catch (failure: android.content.ActivityNotFoundException) {
                                android.util.Log.w("NexoVoice", "Cannot open approval inbox", failure)
                            } catch (failure: SecurityException) {
                                android.util.Log.w("NexoVoice", "Cannot open approval inbox", failure)
                            }
                        },
                        LocalSpeechPlayback provides playback,
                        LocalSpeechPlaybackEnabled provides current.playbackEnabled,
                    ) {
                        SpeechPlaybackErrors(playback)
                        NexoVoicePanel(
                            state = current.panel,
                            speech = current.speech,
                            recognitionEnabled = current.recognitionEnabled,
                            entranceComplete = current.entranceComplete,
                            onEntranceFinished = callbacks.onEntranceFinished,
                            onContentReady = callbacks.onContentReady,
                            onInputFocus = callbacks.onInputFocus,
                            speechLevel = callbacks.speechLevel,
                            speechWaveform = callbacks.speechWaveform,
                            onMicrophone = callbacks.onMicrophone,
                            onCancelSpeech = callbacks.onCancelSpeech,
                            onFinishSpeech = callbacks.onFinishSpeech,
                            onStopSpeaking = callbacks.onStopSpeaking,
                            onOpenSpeechSettings = {
                                openSpeechSettings(context)
                                callbacks.onSpeechSettingsOpened()
                            },
                            onKeyboard = callbacks.onKeyboard,
                            input = current.input,
                            inputFocusRequestKey = current.inputFocusRequestKey,
                            onInputChange = callbacks.onInputChange,
                            onSuggestionClick = callbacks.onSuggestionClick,
                            onSubmit = callbacks.onSubmit,
                            onStop = callbacks.onStop,
                            onClose = callbacks.onClose,
                            canOpenConversation = current.canRequestHandoff &&
                                current.panel.messages.any { it is AgentMessageUi && it.content.isNotBlank() },
                            handoffRunning = current.handoffRunning,
                            exitRequested = current.exitRequested,
                            onOpenConversation = callbacks.onOpenConversation,
                            onToggleDuplexMute = callbacks.onToggleDuplexMute,
                        )
                    }
                }
            }
        }
        return AssistantOverlayViewFactory.Surface(view, view::disposeComposition)
    }
}
