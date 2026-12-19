package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import android.Manifest
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.InputMethodManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.RuntimeModelPreferences
import io.github.mangi.nexo.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.nexo.agent.overlay.OverlayHost
import io.github.mangi.nexo.agent.overlay.OverlaySurface
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.application.conversation.AgentMessageUi
import io.github.mangi.nexo.application.conversation.UserMessageUi
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.model.supportsLiveRecognition
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionSurface
import io.github.zhh_lgtm.nexo.voice.LocalVoiceSessionCoordinator
import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import io.github.zhh_lgtm.nexo.voice.VoiceSessionPhase
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

/**
 * Nexo 数字助理的用户界面窗口。
 *
 * 系统助理会话承接电源键入口并采集上下文；这里固定使用全屏 TYPE_APPLICATION_OVERLAY，
 * 让输入法、动画和厂商助手式浮窗拥有同一个窗口生命周期，并与 [OverlayHost] 协调互斥避让。
 */
internal open class NexoAssistantOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancellationExecutor = Executors.newSingleThreadExecutor { Thread(it, "NexoAssistantRuntimeCancel") }
    private val runtimeClient = AgentRuntimeClient(this, AndroidAgentLogger)
    private val overlayOwnerId = "voice-assistant-${UUID.randomUUID()}"
    private val overlayProjection by lazy(LazyThreadSafetyMode.NONE) {
        checkNotNull(AssistantOverlayViewFactory.installed) { "Assistant overlay renderer not installed" }.createProjection()
    }
    private var deltaFlushJob: Job? = null
    private var speechLevel by mutableFloatStateOf(0f)
    private var speechWaveform by mutableStateOf(FloatArray(SpeechInputState.WAVEFORM_SAMPLES))
    private var speechState by mutableStateOf(NexoSpeechState())
    private var asrSpeech by mutableStateOf(NexoSpeechState())
    private var playbackSpeaking by mutableStateOf(false)
    private var bargeInArmed by mutableStateOf(false)
    private var duplexMuted by mutableStateOf(false)
    private var speechSettings by mutableStateOf<SpeechSettings?>(null)
    private var speechHeld = false
    private var pendingHoldToTalk = false
    private var holdToTalkGeneration = 0L
    private var continuousVoiceConversation = false
    private var awaitingVoiceFollowUp = false
    private val speechForeground by lazy { AssistantSpeechForeground(this) }
    private val voiceEngine: VoiceSessionEngine = VoiceSessionEngine.shared
    private val duplexAudioGroup = Any()
    private val playback by lazy {
        SpeechPlaybackController(
            this, scope,
            beforePlayback = speechForeground::playback,
            afterPlayback = speechForeground::playbackStopped,
            createOutput = {
                SpeechPcmOutput(
                    voiceCommunication = duplex.active || SpeechBargeInMonitor.isCommunicationCaptureActive,
                )
            },
            duplexAudioGroup = duplexAudioGroup,
            sessionEngine = voiceEngine,
            sessionSurface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            sessionOwnerId = overlayOwnerId,
        )
    }
    private val duplex: DuplexSpeechController by lazy {
        DuplexSpeechController(
            this, scope, duplexAudioGroup,
            foreground = { active -> if (active) speechForeground.monitoring() else speechForeground.monitoringStopped() },
            playbackActive = { playbackSpeaking },
            onInterrupted = { playback.stopSmoothly() },
            onUnavailable = { message ->
                voiceSession.setBargeInEnabled(true)
                updateSpeechState(NexoSpeechState(message = message))
            },
            onUtterance = { capture -> speechInput.start(capturedAudio = capture) },
            onCaptureStatus = { available -> bargeInArmed = available; publishSpeechState() },
            endpointSilenceMs = { speechSettings?.autoSendSilenceMs ?: 2_000 },
        )
    }
    private val voiceSession: LocalVoiceSessionCoordinator by lazy {
        LocalVoiceSessionCoordinator(
            monotonicMillis = SystemClock::elapsedRealtime,
            info = AndroidAgentLogger::info,
            warn = AndroidAgentLogger::warn,
            scope = scope,
            stopSpeaking = { fadeMs -> playback.stopSmoothly(fadeMs) },
            startListening = { startSpeechInternal() },
            startListeningWithCapture = { capture -> startSpeechInternal(holdToTalk = false, capturedAudio = capture) },
            monitorFactory = { SpeechBargeInMonitor(this) },
            onMonitorLevel = { level -> speechLevel = level },
            onMonitoringChanged = { active -> if (active) speechForeground.monitoring() else speechForeground.monitoringStopped() },
            surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            onKernelStateChanged = { snap ->
                voiceEngine.syncFromCoordinator(
                    ownerId = overlayOwnerId,
                    surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
                    snapshot = snap,
                    bargeInDetail = voiceSession.state.value.bargeInDetail,
                )
            },
        )
    }
    private val speechInput: SpeechInputController by lazy {
        SpeechInputController(
            context = this, scope = scope, automaticEndpoint = true, duplexAudioGroup = duplexAudioGroup,
            beforeCapture = speechForeground::recording, afterCapture = speechForeground::recordingStopped,
            sessionEngine = voiceEngine,
            sessionSurface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            sessionOwnerId = overlayOwnerId,
            onSessionFinished = {
                speechHeld = false
                pendingHoldToTalk = false
                duplex.recognitionFinished()
            },
            onResult = speechResult@{ text ->
                val wasDuplex = duplex.active
                if (wasDuplex) duplex.transcript(text)
                duplex.recognitionFinished()
                updateSpeechState(NexoSpeechState())
                val duplexTarget = activeRunId?.takeIf { wasDuplex }
                if (duplexTarget != null) {
                    scope.launch {
                        val accepted = runtimeClient.supplement(duplexTarget, text)
                        if (accepted != AgentRuntimeClient.SupplementOutcome.ACCEPTED) {
                            withContext(Dispatchers.Main.immediate) { inputText = text }
                        }
                    }
                    return@speechResult
                }
                submitPromptInternal(text, fromSpeech = true)
            },
        )
    }
    private var conversationKey = "nexo_assistant_${UUID.randomUUID()}"
    private var conversationHistory = emptyList<ConversationMessage>()

    private var windowManager: WindowManager? = null
    private var windowSurface: AssistantOverlayViewFactory.Surface? = null
    private val windowView: View? get() = windowSurface?.view
    private var windowParams: LayoutParams? = null
    private var detachingWindowView: View? = null
    private val windowDetachCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var backInvoked: Pair<OnBackInvokedDispatcher, OnBackInvokedCallback>? = null
    private var runJob: Job? = null
    private var dismissalJob: Job? = null
    private var activeRunId: String? = null
    private var entryGeneration = 0L
    private var presentedEntryGeneration = -1L
    private var entryInputPending = false
    private var entryEntranceComplete by mutableStateOf(false)
    private var entryContentReady = false
    private var entryScreenContextId: String? = null
    private var entryScreenContextMessenger: Messenger? = null
    private var hiddenForForegroundOperation = false
    private var handoffInProgress by mutableStateOf(false)
    private var handoffExitRequested by mutableStateOf(false)
    private var inputText by mutableStateOf("")
    private var inputFocusRequestKey by mutableIntStateOf(-1)
    private var uiState by mutableStateOf(NexoVoiceUiState())

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        activeService = this
        OverlayHost.shared.register(OverlaySurface.VOICE_ASSISTANT_PANEL, overlayOwnerId)
        voiceEngine.attachSurface(
            surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            ownerId = overlayOwnerId,
            overlaySurface = OverlaySurface.VOICE_ASSISTANT_PANEL,
            activateImmediately = false,
            onPreempted = { scope.launch(Dispatchers.Main.immediate) { stopSpeechSession() } },
        )
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        collectVoiceFlows()
    }

    private fun collectVoiceFlows() {
        scope.launch(Dispatchers.Main.immediate) {
            SpeechSettingsRepository.settingsFlow().collect { settings ->
                val wasEnabled = speechSettings?.recognitionEnabled == true
                speechSettings = settings
                if (wasEnabled && !settings.recognitionEnabled) {
                    cancelSpeech()
                    if (windowView != null && activeRunId == null) entryInputPending = true
                }
                presentEntryInput()
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            var previousInputActive = false
            speechInput.state.collect { state ->
                speechLevel = state.level
                speechWaveform = state.waveform
                if (state.preview.isNotBlank()) inputText = state.preview
                if (duplex.active) {
                    duplex.transcript(state.preview)
                    if (previousInputActive && !state.active) duplex.recognitionFinished()
                }
                previousInputActive = state.active
                updateSpeechState(
                    NexoSpeechState(
                        phase = state.phase,
                        message = state.error,
                        configureAvailable = state.configureAvailable,
                        feedbackIsError = state.error != null,
                        holdToTalk = speechHeld && state.active,
                    ),
                )
                if (!duplex.active) {
                    if (state.active) voiceSession.onListeningStarted() else voiceSession.onListeningEnded()
                }
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            playback.state.collect { state ->
                if (state.messageId == null) {
                    if (playbackSpeaking) { playbackSpeaking = false; publishSpeechState() }
                    voiceSession.onSpeakingEnded()
                } else {
                    if (!playbackSpeaking) { playbackSpeaking = true; publishSpeechState() }
                    voiceSession.onSpeakingStarted()
                }
                if (awaitingVoiceFollowUp && !state.loading && state.messageId == null && state.error == null) {
                    awaitingVoiceFollowUp = false
                    scheduleVoiceFollowUp()
                }
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            voiceSession.state.collect { session ->
                if (!duplex.active && session.bargeInArmed != bargeInArmed) {
                    bargeInArmed = session.bargeInArmed
                    if (playbackSpeaking) publishSpeechState()
                }
            }
        }
        scope.launch(Dispatchers.Default) {
            LocalSpeechRuntime.states.collect { states -> voiceEngine.syncLocalReadiness(states) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AssistantSpeechForeground.ACTION_STOP -> {
                duplex.stop(); voiceSession.release(); speechInput.cancel(); playback.stop()
            }
            ACTION_SHOW -> {
                val messenger = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_SCREEN_CONTEXT_MESSENGER, Messenger::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_SCREEN_CONTEXT_MESSENGER)
                }
                showEntry(intent.getStringExtra(EXTRA_SCREEN_CONTEXT_ID), messenger)
            }
            ACTION_HANDOFF_READY -> finishHandoff()
            else -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val settings = speechSettings ?: return
        val phase = voiceSession.state.value.phase
        val targets = LocalVoiceResourcePolicy.releaseTargets(
            level = level,
            speaking = phase == VoiceSessionPhase.SPEAKING || phase == VoiceSessionPhase.STOPPING,
            listening = phase == VoiceSessionPhase.LISTENING,
        )
        if (targets.isEmpty()) return
        val speakingNow = playbackSpeaking
        scope.launch(Dispatchers.Default) {
            if (LocalSpeechKind.TTS in targets && speakingNow) {
                withContext(Dispatchers.Main.immediate) { playback.stop(); voiceSession.onSpeakingEnded() }
            }
            targets.forEach { kind ->
                val id = if (kind == LocalSpeechKind.TTS) settings.localTtsModelId else settings.localAsrModelId
                if (id.isNotBlank()) runCatching { LocalSpeechRuntime.release(id) }
            }
            AndroidAgentLogger.info("Nexo local speech released for memory: kinds=${targets.joinToString(",")}")
        }
    }

    override fun onDestroy() {
        entryGeneration++
        releaseEntryScreenContext()
        cancelCurrentRun()
        removeWindow()
        voiceEngine.detachSurface(overlayOwnerId)
        OverlayHost.shared.setActive(OverlaySurface.VOICE_ASSISTANT_PANEL, false)
        OverlayHost.shared.unregister(OverlaySurface.VOICE_ASSISTANT_PANEL, overlayOwnerId)
        speechForeground.stop()
        scope.cancel()
        cancellationExecutor.shutdown()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    private fun releaseEntryScreenContext() {
        NexoAssistantScreenContexts.release(this, entryScreenContextId)
        entryScreenContextId = null
        entryScreenContextMessenger = null
    }

    private fun showEntry(screenContextId: String?, screenContextMessenger: Messenger?) {
        if (!Settings.canDrawOverlays(this)) {
            NexoAssistantScreenContexts.release(this, screenContextId)
            AndroidAgentLogger.warnThrottled("nexo_assistant_overlay_permission_missing") {
                "Nexo assistant overlay permission is missing"
            }
            stopSelf()
            return
        }
        dismissalJob?.cancel(); dismissalJob = null
        cancelCurrentRun()
        if (entryScreenContextId != screenContextId) {
            NexoAssistantScreenContexts.release(this, entryScreenContextId)
        }
        entryScreenContextId = screenContextId
        entryScreenContextMessenger = screenContextMessenger
        removeWindow()
        val generation = ++entryGeneration
        presentedEntryGeneration = -1L
        conversationKey = "nexo_assistant_${UUID.randomUUID()}"
        conversationHistory = emptyList()
        entryInputPending = true; entryEntranceComplete = false; entryContentReady = false
        inputFocusRequestKey = -1; inputText = ""; uiState = NexoVoiceUiState()
        hiddenForForegroundOperation = false; handoffInProgress = false; handoffExitRequested = false
        presentEntry(generation)
    }

    private fun presentEntry(generation: Long) {
        if (generation != entryGeneration || presentedEntryGeneration == generation) return
        presentedEntryGeneration = generation
        showWindow()
        if (windowView == null) { stopSelf(); return }
        presentEntryInput()
    }

    private fun presentEntryInput() {
        if (!entryInputPending || windowView == null || activeRunId != null) return
        val settings = speechSettings ?: return
        val canRecord = settings.recognitionEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!canRecord && (!entryEntranceComplete || !entryContentReady)) return
        entryInputPending = false
        if (canRecord) {
            startSpeech()
        } else {
            if (settings.recognitionEnabled) updateSpeechState(NexoSpeechState(errorRes = R.string.voice_audio_permission))
            showKeyboard()
        }
    }

    private fun updateSpeechState(value: NexoSpeechState) { asrSpeech = value; publishSpeechState() }

    private fun publishSpeechState() {
        val canonical = voiceSession.state.value.canonical
        speechState = if (playbackSpeaking) {
            asrSpeech.copy(
                phase = NexoSpeechPhase.IDLE,
                speaking = true,
                bargeInArmed = bargeInArmed,
                duplexMuted = duplexMuted,
                canonical = canonical,
            )
        } else {
            asrSpeech.copy(
                bargeInArmed = bargeInArmed,
                duplexMuted = duplexMuted,
                canonical = canonical,
            )
        }
    }

    private fun toggleDuplexMuted(muted: Boolean) {
        duplexMuted = muted
        if (duplex.active) {
            duplex.setMuted(muted)
            if (muted) speechInput.cancel()
        } else {
            voiceSession.setBargeInEnabled(!muted)
            if (muted) bargeInArmed = false
        }
        publishSpeechState()
    }

    private fun startSpeech(holdToTalk: Boolean = false) {
        if (speechSettings?.recognitionEnabled != true || activeRunId != null) return
        pendingHoldToTalk = holdToTalk
        if (holdToTalk) holdToTalkGeneration++
        when (voiceSession.state.value.phase) {
            VoiceSessionPhase.SPEAKING -> { voiceSession.requestListening(); return }
            VoiceSessionPhase.LISTENING, VoiceSessionPhase.STOPPING -> return
            else -> Unit
        }
        startSpeechInternal(holdToTalk)
    }

    private fun startSpeechInternal(holdToTalk: Boolean = pendingHoldToTalk, capturedAudio: SpeechAudioCapture? = null) {
        if (duplex.active && capturedAudio == null) {
            if (!holdToTalk) {
                pendingHoldToTalk = false
                return
            }
            val holdGen = ++holdToTalkGeneration
            pendingHoldToTalk = true
            speechHeld = true
            duplex.stop(); voiceSession.setBargeInEnabled(true)
            scope.launch(Dispatchers.Main.immediate) {
                duplex.awaitStopped()
                if (!pendingHoldToTalk || holdGen != holdToTalkGeneration || windowView == null || hiddenForForegroundOperation) return@launch
                startSpeechInternal(holdToTalk = true)
            }
            return
        }
        pendingHoldToTalk = false
        if (activeRunId != null || speechSettings?.recognitionEnabled != true || speechInput.state.value.active) {
            speechHeld = false
            capturedAudio?.cancel(); return
        }
        entryInputPending = false; awaitingVoiceFollowUp = false
        if (playbackSpeaking) playback.stop()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            capturedAudio?.cancel()
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                dismissAndStop()
            } catch (_: RuntimeException) {
                updateSpeechState(NexoSpeechState(errorRes = R.string.voice_audio_permission))
            }
            return
        }
        inputFocusRequestKey = -1; inputText = ""
        updateSoftInput(visible = false)
        windowView?.let { view ->
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
        }
        speechLevel = 0f; speechWaveform = FloatArray(SpeechInputState.WAVEFORM_SAMPLES); speechHeld = holdToTalk
        updateSpeechState(NexoSpeechState(phase = NexoSpeechPhase.STARTING, holdToTalk = holdToTalk))
        voiceSession.onListeningStarted()
        speechInput.start(holdToTalk = holdToTalk, capturedAudio = capturedAudio)
    }

    private fun scheduleVoiceFollowUp() {
        if (duplex.active) return
        scope.launch(Dispatchers.Main.immediate) {
            delay(320L)
            if (continuousVoiceConversation && activeRunId == null && windowView?.isShown == true &&
                !hiddenForForegroundOperation && !speechInput.state.value.active && !playbackSpeaking &&
                speechSettings?.recognitionEnabled == true && getSystemService(PowerManager::class.java).isInteractive &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                startSpeech()
            }
        }
    }

    private fun finishSpeech() {
        holdToTalkGeneration++
        pendingHoldToTalk = false
        speechHeld = false
        speechInput.finish()
    }

    private fun stopSpeechSession() {
        holdToTalkGeneration++
        pendingHoldToTalk = false
        speechHeld = false
        duplexMuted = false
        duplex.stop(); voiceSession.stopSpeakingNow(); speechInput.cancel()
        continuousVoiceConversation = false; awaitingVoiceFollowUp = false
        updateSpeechState(NexoSpeechState()); voiceSession.onListeningEnded()
    }

    private fun cancelSpeech() { stopSpeechSession() }
    private fun switchToKeyboard() { stopSpeechSession(); showKeyboard() }

    private fun showWindow() {
        if (windowView != null) return
        val generation = entryGeneration
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val factory = AssistantOverlayViewFactory.installed ?: return
        val surface = factory.create(
            this, this, playback,
            state = {
                AssistantOverlayViewFactory.State(
                    panel = uiState, speech = speechState,
                    recognitionEnabled = speechSettings?.recognitionEnabled,
                    playbackEnabled = speechSettings?.let { it.tts != TtsProvider.NONE } == true,
                    entranceComplete = entryEntranceComplete, input = inputText,
                    inputFocusRequestKey = inputFocusRequestKey, canRequestHandoff = activeRunId == null,
                    handoffRunning = handoffInProgress, exitRequested = handoffExitRequested,
                )
            },
            callbacks = AssistantOverlayViewFactory.Callbacks(
                onEntranceFinished = { if (generation == entryGeneration) { entryEntranceComplete = true; presentEntryInput() } },
                onContentReady = { if (generation == entryGeneration) { entryContentReady = true; presentEntryInput() } },
                onInputFocus = {
                    entryInputPending = false
                    if (!speechState.active && speechState.hasFeedback) updateSpeechState(NexoSpeechState())
                },
                speechLevel = { speechLevel }, speechWaveform = { speechWaveform },
                onMicrophone = ::startSpeech, onCancelSpeech = ::cancelSpeech,
                onFinishSpeech = ::finishSpeech, onStopSpeaking = { voiceSession.stopSpeakingNow() },
                onSpeechSettingsOpened = ::dismissAndStop, onKeyboard = ::switchToKeyboard,
                onInputChange = {
                    inputText = it
                    if (!speechState.active && speechState.hasFeedback) updateSpeechState(NexoSpeechState())
                },
                onSuggestionClick = ::submitPrompt, onSubmit = ::submitInput,
                onStop = ::stopCurrentRun, onClose = ::dismissAndStop, onOpenConversation = ::openConversation,
                onToggleDuplexMute = ::toggleDuplexMuted,
            ),
        )
        val view = surface.view
        val params = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_HARDWARE_ACCELERATED or LayoutParams.FLAG_NOT_TOUCH_MODAL or
                LayoutParams.FLAG_SHOW_WHEN_LOCKED or LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                LayoutParams.FLAG_LAYOUT_NO_LIMITS or LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START; dimAmount = 0f; setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING or LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            title = "NexoAssistantOverlay"
        }
        runCatching { wm.addView(view, params) }.onFailure { throwable ->
            runCatching { surface.disposeComposition() }
            AndroidAgentLogger.warnThrottled("nexo_assistant_overlay_add_failed") {
                "Nexo assistant overlay addView failed: type=${throwable.javaClass.simpleName}"
            }
            return
        }
        windowManager = wm; windowSurface = surface; windowParams = params
        OverlayHost.shared.setActive(OverlaySurface.VOICE_ASSISTANT_PANEL, true)
        voiceEngine.attachSurface(
            surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            ownerId = overlayOwnerId,
            overlaySurface = OverlaySurface.VOICE_ASSISTANT_PANEL,
            activateImmediately = true,
            onPreempted = { scope.launch(Dispatchers.Main.immediate) { stopSpeechSession() } },
        )
        registerSystemBackCallback(view)
        view.requestFocus()
    }

    private fun registerSystemBackCallback(view: View) {
        unregisterSystemBackCallback()
        val dispatcher = view.findOnBackInvokedDispatcher() ?: run {
            AndroidAgentLogger.warn("Nexo assistant overlay back dispatcher unavailable"); return
        }
        val callback = OnBackInvokedCallback(::dismissAndStop)
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        backInvoked = dispatcher to callback
    }

    private fun unregisterSystemBackCallback() {
        val (dispatcher, callback) = backInvoked ?: return; backInvoked = null
        runCatching { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }

    private fun showKeyboard(status: NexoVoiceStatus = NexoVoiceStatus.InputRequest) {
        entryInputPending = false
        uiState = uiState.copy(phase = NexoVoicePhase.READY, status = status)
        updateSoftInput(visible = true); inputFocusRequestKey++
    }

    private fun submitInput() {
        val prompt = inputText.trim()
        if (prompt.isBlank()) return
        activeRunId?.let { target ->
            inputText = ""
            scope.launch {
                val accepted = runtimeClient.supplement(target, prompt)
                if (accepted != AgentRuntimeClient.SupplementOutcome.ACCEPTED) withContext(Dispatchers.Main.immediate) {
                    inputText = prompt
                    updateSpeechState(NexoSpeechState(message = "补充未确认，请核对当前任务"))
                }
            }
            return
        }
        submitPrompt(prompt)
    }

    private fun submitPrompt(prompt: String) = submitPromptInternal(prompt, fromSpeech = false)

    private fun submitPromptInternal(prompt: String, fromSpeech: Boolean) {
        val normalized = prompt.trim()
        if (normalized.isBlank() || activeRunId != null) return
        val liveDuplex = speechSettings?.let { it.duplexConversation && it.recognitionEnabled && it.asr.supportsLiveRecognition() } == true
        continuousVoiceConversation = fromSpeech && (speechSettings?.continuousConversation == true || liveDuplex)
        awaitingVoiceFollowUp = false; entryInputPending = false; inputFocusRequestKey = -1
        speechInput.cancel()
        duplexMuted = false
        if (fromSpeech && liveDuplex) { voiceSession.setBargeInEnabled(false); duplex.start() }
        else { duplex.stop(); voiceSession.setBargeInEnabled(true) }
        updateSpeechState(NexoSpeechState())
        if (voiceSession.state.value.phase == VoiceSessionPhase.SPEAKING) voiceSession.stopSpeakingNow() else playback.stop()
        voiceSession.onThinking()
        val screenContextId = entryScreenContextId; val screenContextMessenger = entryScreenContextMessenger
        entryScreenContextId = null; entryScreenContextMessenger = null
        inputText = ""
        val runId = UUID.randomUUID().toString()
        activeRunId = runId
        uiState = uiState.copy(
            phase = NexoVoicePhase.PROCESSING,
            status = NexoVoiceStatus.Reasoning,
            messages = uiState.messages + UserMessageUi(id = "user-$runId", content = normalized),
        )
        updateSoftInput(visible = false)
        runJob = scope.launch {
            val speechConfig = if (fromSpeech) SpeechSettingsRepository.settings() else null
            val screen = NexoAssistantScreenContexts.snapshot(applicationContext, screenContextId, screenContextMessenger)
            val runImages = listOfNotNull(screen.image)
            val config = RuntimeModelPreferences.loadConfig()
            val payload = AgentExternalArchivePayload(userText = normalized, conversationKey = conversationKey, title = normalized.take(40))
            fun runVoiceRequest() = runtimeClient.run(
                request = AgentRuntimeWire.RunRequest(
                    runId = runId, prompt = normalized,
                    onDeviceOnly = RunProcessingConstraint.fromUserText(normalized),
                    assistantScreenContext = screen.text,
                    config = config.copy(supportsSearchSuggestions = true),
                    images = runImages, history = conversationHistory,
                    handoff = AgentRuntimeWire.EntryHandoff(
                        id = "$conversationKey:$runId",
                        source = AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE,
                        payload = payload.toJson(),
                        dismissEntrySurfaceOnForegroundOperation = true,
                    ),
                ),
                onEvent = { event -> handleRuntimeEvent(runId, event) },
            )
            val result = if (!fromSpeech) runVoiceRequest() else {
                val timing = RuntimePhaseMetrics.Timer(applicationContext, RuntimePhase.VOICE_AGENT, runId)
                try {
                    runVoiceRequest().also { timing.finish(if (it.ok) RuntimePhaseOutcome.SUCCESS else RuntimePhaseOutcome.FAILURE) }
                } catch (error: Exception) {
                    timing.finish(RuntimePhaseMetrics.outcome(error)); throw error
                }
            }
            withContext(Dispatchers.Main.immediate) {
                if (activeRunId != runId) return@withContext
                flushPendingDelta(runId); activeRunId = null; runJob = null
                val snapshot = result.contextSnapshot
                if (snapshot != null) conversationHistory = snapshot.messages
                else if (result.ok) {
                    conversationHistory = conversationHistory +
                        AgentConversationCodec.durableUserMessage(normalized, runImages) + result.transcript
                }
                uiState = uiState.copy(
                    phase = if (result.ok) NexoVoicePhase.READY else NexoVoicePhase.ERROR,
                    status = if (result.ok) NexoVoiceStatus.Completed else NexoVoiceStatus.Failed(result.error),
                    messages = overlayProjection.finishRun(runId, result, uiState.messages),
                )
                val interactive = getSystemService(PowerManager::class.java).isInteractive
                if (!hiddenForForegroundOperation && windowView?.isShown == true && result.ok && interactive &&
                    speechConfig?.autoSpeak == true && speechConfig.tts != TtsProvider.NONE
                ) {
                    val messageId = uiState.messages.filterIsInstance<AgentMessageUi>().lastOrNull()?.id ?: runId
                    if (!duplex.userSpeaking) playback.speak(messageId, result.content, settings = speechConfig, runId = runId)
                    awaitingVoiceFollowUp = continuousVoiceConversation
                } else if (continuousVoiceConversation && result.ok && !hiddenForForegroundOperation && interactive) {
                    awaitingVoiceFollowUp = true; scheduleVoiceFollowUp()
                } else if (!result.ok && fromSpeech) {
                    continuousVoiceConversation = false
                }
                if (!hiddenForForegroundOperation) updateSoftInput(visible = false)
                else resumeAfterForegroundOperation()
            }
            runtimeClient.ackResult(runId)
        }
    }

    private fun resumeAfterForegroundOperation() {
        hiddenForForegroundOperation = false; entryInputPending = true
        entryEntranceComplete = true; entryContentReady = true
        presentedEntryGeneration = -1L; entryGeneration++
        scope.launch(Dispatchers.Main.immediate) {
            delay(220L)
            if (activeRunId == null && windowView == null) { showWindow(); presentEntryInput() }
        }
    }

    private fun handleRuntimeEvent(runId: String, event: AgentEvent) {
        scope.launch(Dispatchers.Main.immediate) {
            if (activeRunId != runId) return@launch
            if (AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event)) hideForForegroundOperation()
            if (event is AgentEvent.AssistantBlockDelta) {
                if (event.kind == AgentEvent.AssistantBlockKind.TOOL_CALL || event.delta.isEmpty()) return@launch
                overlayProjection.appendDelta(runId, event)?.let { uiState = overlayProjection.applyEvent(runId, it, uiState) }
                if (deltaFlushJob?.isActive != true) {
                    deltaFlushJob = scope.launch(Dispatchers.Main.immediate) {
                        delay(50); deltaFlushJob = null
                        if (activeRunId == runId) flushPendingDelta(runId)
                    }
                }
            } else {
                flushPendingDelta(runId)
                uiState = overlayProjection.applyEvent(runId, event, uiState)
            }
        }
    }

    private fun flushPendingDelta(runId: String) {
        deltaFlushJob?.cancel(); deltaFlushJob = null
        overlayProjection.flushDelta(runId)?.let { uiState = overlayProjection.applyEvent(runId, it, uiState) }
    }

    private fun stopCurrentRun() {
        val runId = activeRunId ?: run { dismissAndStop(); return }
        flushPendingDelta(runId); activeRunId = null
        requestRuntimeCancellation(runId); runJob?.cancel(); runJob = null
        uiState = uiState.copy(
            phase = NexoVoicePhase.READY, status = NexoVoiceStatus.Stopped,
            messages = overlayProjection.stopRun(runId, uiState.messages),
        )
        updateSoftInput(visible = true); inputFocusRequestKey++
    }

    private fun cancelCurrentRun() {
        holdToTalkGeneration++; pendingHoldToTalk = false; speechHeld = false; duplexMuted = false
        duplex.stop(); voiceSession.release(); playback.stop(); speechInput.cancel()
        updateSpeechState(NexoSpeechState())
        val runId = activeRunId ?: return
        flushPendingDelta(runId); activeRunId = null
        requestRuntimeCancellation(runId); runJob?.cancel(); runJob = null
    }

    private fun requestRuntimeCancellation(runId: String) {
        runCatching { cancellationExecutor.execute { runtimeClient.cancelRun(runId) } }
    }

    private fun updateSoftInput(visible: Boolean) {
        val wm = windowManager ?: return; val view = windowView ?: return; val params = windowParams ?: return
        params.softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
            if (visible) LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE else LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun hideForForegroundOperation(onComplete: ((Boolean) -> Unit)? = null) {
        hiddenForForegroundOperation = true
        NexoVoiceInteractionSession.requestHideForForegroundOperation(this)
        removeWindow(onComplete)
    }

    private fun removeWindow(onComplete: ((Boolean) -> Unit)? = null) {
        entryInputPending = false
        holdToTalkGeneration++
        pendingHoldToTalk = false
        if (!hiddenForForegroundOperation) {
            speechHeld = false
            duplex.stop()
        }
        voiceSession.release(); playback.stop()
        if (!duplex.active) speechInput.cancel()
        if (!duplex.active && !speechInput.state.value.active) {
            speechForeground.stop()
        }
        updateSpeechState(NexoSpeechState())
        unregisterSystemBackCallback()
        detachingWindowView?.let { detaching ->
            OverlayHost.shared.setActive(OverlaySurface.VOICE_ASSISTANT_PANEL, false)
            onComplete?.let(windowDetachCallbacks::add)
            if (!detaching.isAttachedToWindow) finishWindowDetach(success = true)
            return
        }
        val surface = windowSurface; val view = surface?.view; val wm = windowManager
        if (view == null || wm == null || !view.isAttachedToWindow) {
            windowSurface = null; windowParams = null; windowManager = null
            OverlayHost.shared.setActive(OverlaySurface.VOICE_ASSISTANT_PANEL, false)
            onComplete?.invoke(true)
            return
        }
        onComplete?.let(windowDetachCallbacks::add)
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                v.removeOnAttachStateChangeListener(this); finishWindowDetach(success = true)
            }
        }
        detachingWindowView = view
        view.addOnAttachStateChangeListener(attachListener)
        val removed = runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(view.windowToken, 0)
            wm.removeView(view); surface.disposeComposition(); true
        }.getOrElse { throwable ->
            view.removeOnAttachStateChangeListener(attachListener)
            AndroidAgentLogger.warnThrottled("nexo_assistant_overlay_remove_failed") {
                "Nexo assistant overlay removeView failed: type=${throwable.javaClass.simpleName}"
            }
            false
        }
        OverlayHost.shared.setActive(OverlaySurface.VOICE_ASSISTANT_PANEL, false)
        if (!removed) { finishWindowDetach(success = false); return }
        windowSurface = null; windowParams = null; windowManager = null
        if (!view.isAttachedToWindow) { view.removeOnAttachStateChangeListener(attachListener); finishWindowDetach(success = true) }
    }

    private fun finishWindowDetach(success: Boolean) {
        detachingWindowView = null
        val callbacks = windowDetachCallbacks.toList(); windowDetachCallbacks.clear()
        callbacks.forEach { it(success) }
    }

    private fun dismissAndStop() {
        if (dismissalJob?.isActive == true) return
        entryGeneration++; releaseEntryScreenContext(); cancelCurrentRun()
        handoffExitRequested = true
        dismissalJob = scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS); removeWindow(); stopSelf()
        }
    }

    private fun openConversation() {
        if (handoffInProgress || activeRunId != null || uiState.messages.isEmpty()) return
        handoffInProgress = true
        AndroidAgentLogger.info("Nexo assistant handoff requested")
        updateSoftInput(visible = false)
        val intent = NexoUiContract.launchIntent(this)
            .setAction(ACTION_OPEN_CONVERSATION).putExtra(EXTRA_CONVERSATION_KEY, conversationKey)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        val creatorOptions = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                pendingIntentCreatorBackgroundActivityStartMode = backgroundActivityStartMode()
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            this, HANDOFF_REQUEST_CODE, intent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            creatorOptions.toBundle(),
        )
        val senderOptions = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                pendingIntentBackgroundActivityStartMode = backgroundActivityStartMode()
            }
        }
        runCatching { pendingIntent.send(this, 0, null, null, null, null, senderOptions.toBundle()) }.onFailure {
            handoffInProgress = false
            AndroidAgentLogger.warn("Nexo assistant handoff activity launch failed")
            return
        }
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_TIMEOUT_MS)
            if (handoffInProgress) {
                AndroidAgentLogger.warn("Nexo assistant handoff timed out waiting for chat")
                handoffInProgress = false
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun backgroundActivityStartMode(): Int =
        if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
        else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED

    private fun finishHandoff() {
        if (!handoffInProgress || handoffExitRequested) return
        AndroidAgentLogger.info("Nexo assistant handoff chat ready")
        handoffExitRequested = true
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS); handoffInProgress = false; removeWindow(); stopSelf()
        }
    }

    internal companion object {
        const val ACTION_SHOW = "io.github.mangi.nexo.agent.voice.SHOW"
        const val ACTION_OPEN_CONVERSATION = "io.github.mangi.nexo.agent.voice.OPEN_CONVERSATION"
        const val EXTRA_CONVERSATION_KEY = "io.github.mangi.nexo.agent.voice.extra.CONVERSATION_KEY"
        private const val EXTRA_SCREEN_CONTEXT_ID = AssistantScreenContextBridge.EXTRA_CONTEXT_ID
        private const val EXTRA_SCREEN_CONTEXT_MESSENGER = AssistantScreenContextBridge.EXTRA_MESSENGER
        private const val ACTION_HANDOFF_READY = "io.github.mangi.nexo.agent.voice.HANDOFF_READY"
        private const val HANDOFF_TIMEOUT_MS = 5_000L
        private const val HANDOFF_EXIT_DURATION_MS = 220L
        private const val HANDOFF_REQUEST_CODE = 0x455441
        private const val FOREGROUND_DISMISS_TIMEOUT_MS = 2_000L
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeService: NexoAssistantOverlayService? = null

        fun dismissForForegroundOperation(context: Context): Boolean {
            val service = activeService
            if (service == null) {
                NexoVoiceInteractionSession.requestHideForForegroundOperation(context)
                return true
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.hideForForegroundOperation()
                return service.windowView == null && service.detachingWindowView == null
            }
            val dismissed = CompletableFuture<Boolean>()
            mainHandler.post {
                val current = activeService
                when {
                    current == null -> {
                        NexoVoiceInteractionSession.requestHideForForegroundOperation(context)
                        dismissed.complete(true)
                    }
                    current !== service -> dismissed.complete(false)
                    else -> current.hideForForegroundOperation(dismissed::complete)
                }
            }
            return try {
                dismissed.get(FOREGROUND_DISMISS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (_: Exception) {
                false
            }
        }

        fun show(context: Context, screenContextId: String?, screenContextMessenger: Messenger? = null) {
            context.applicationContext.startService(
                Intent(context.applicationContext, NexoAssistantOverlayService::class.java)
                    .setAction(ACTION_SHOW)
                    .putExtra(EXTRA_SCREEN_CONTEXT_ID, screenContextId)
                    .apply { if (screenContextMessenger != null) putExtra(EXTRA_SCREEN_CONTEXT_MESSENGER, screenContextMessenger) },
            )
        }

        fun dismiss(context: Context) {
            context.applicationContext.stopService(Intent(context.applicationContext, NexoAssistantOverlayService::class.java))
        }

        fun notifyHandoffReady(context: Context) {
            context.applicationContext.startService(
                Intent(context.applicationContext, NexoAssistantOverlayService::class.java).setAction(ACTION_HANDOFF_READY),
            )
        }
    }
}
