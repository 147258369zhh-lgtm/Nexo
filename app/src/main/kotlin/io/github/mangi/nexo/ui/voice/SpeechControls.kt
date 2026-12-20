package io.github.mangi.nexo.ui.voice

import io.github.mangi.nexo.application.conversation.chatNarration
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.voice.NexoSpeechPhase
import io.github.mangi.nexo.agent.voice.LocalSpeechKind
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntimePhase
import io.github.mangi.nexo.agent.voice.ReadAloudPlaybackService
import io.github.mangi.nexo.agent.voice.SpeechInputController
import io.github.mangi.nexo.agent.voice.SpeechPlaybackController
import io.github.mangi.nexo.agent.voice.VoiceSessionEngine
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionSurface
import java.util.UUID
import io.github.mangi.nexo.ui.MainActivity
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.TailOverlayList
import io.github.mangi.nexo.ui.components.AnswerActionSize
import io.github.mangi.nexo.ui.components.ChatInputActionIconSize
import io.github.mangi.nexo.ui.components.ChatInputActionSize
import io.github.mangi.nexo.ui.components.ComposerActionButtonSize
import io.github.mangi.nexo.ui.components.ComposerActionGlyphSize
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal const val ACTION_SPEECH_SETTINGS = "io.github.mangi.nexo.OPEN_SPEECH_SETTINGS"

internal fun openSpeechSettings(context: Context) {
    context.startActivity(
        Intent(context, io.github.mangi.nexo.ui.MainActivity::class.java).setAction(ACTION_SPEECH_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
    )
}

/** 页面不可见或销毁时终止音频任务。 */
@Composable
internal fun SpeechLifecycle(onStop: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val stop by rememberUpdatedState(onStop)
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); stop() }
    }
}

@Composable
internal fun rememberSpeechInput(onPreview: (String) -> Unit = {}, onResult: (String) -> Unit): SpeechInputController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = LocalVoiceSessionEngine.current
    val ownerId = remember { "chat-composer-${UUID.randomUUID()}" }
    val result by rememberUpdatedState(onResult)
    val preview by rememberUpdatedState(onPreview)
    val controller = remember(context, scope, engine, ownerId) {
        SpeechInputController(
            context = context,
            scope = scope,
            onPreview = { preview(it) },
            sessionEngine = engine,
            sessionSurface = VoiceSessionSurface.CHAT_COMPOSER,
            sessionOwnerId = ownerId,
            onResult = { result(it) },
        )
    }
    DisposableEffect(engine, ownerId, controller) {
        engine.attachSurface(
            surface = VoiceSessionSurface.CHAT_COMPOSER,
            ownerId = ownerId,
            activateImmediately = false,
            onPreempted = { controller.cancel() },
        )
        onDispose { engine.detachSurface(ownerId) }
    }
    SpeechLifecycle { controller.cancel() }
    return controller
}

@Composable
internal fun rememberSpeechPermission(onGranted: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val deniedMessage = stringResource(R.string.speech_mic_permission)
    val action by rememberUpdatedState(onGranted)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) action() else Toast.makeText(context, deniedMessage, Toast.LENGTH_SHORT).show()
    }
    return {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

/** 输入栏听写入口：重绘电容麦克风微雕图标，录音激活时带 Q 弹形变与翡翠/主题声波呼吸底座。 */
@Composable
internal fun SpeechDictationButton(
    controller: SpeechInputController,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onStart: () -> Unit = {},
    onFinish: () -> Unit = controller::finish,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val request = rememberSpeechPermission { if (enabled) { onStart(); controller.start() } }
    val activeAccent = MiuixTheme.colorScheme.primary
    io.github.mangi.nexo.ui.components.NexoGlassIconButton(
        onClick = { if (state.active) onFinish() else request() },
        enabled = enabled && state.phase != NexoSpeechPhase.RECOGNIZING,
        size = ComposerActionButtonSize,
        accent = activeAccent,
        selected = false,
        elevated = false,
        shadowElevation = 0.dp,
        modifier = modifier,
    ) {
        AnimatedContent(
            targetState = state.active,
            transitionSpec = {
                (fadeIn(tween(130)) + scaleIn(io.github.mangi.nexo.ui.components.NexoMotion.jellyBounceSpring(), initialScale = 0.64f))
                    .togetherWith(
                        fadeOut(tween(90)) + scaleOut(tween(90), targetScale = 0.64f),
                    )
            },
            label = "speech-mic-morph",
        ) { active ->
            io.github.mangi.nexo.ui.components.NexoSculptedIcon(
                icon = if (active) Icons.Rounded.Check else io.github.mangi.nexo.ui.components.ConversationActionIcons.StudioMic,
                contentDescription = stringResource(
                    if (active) R.string.speech_dictation_finish else R.string.speech_dictation,
                ),
                size = ComposerActionGlyphSize,
                tint = if (active) {
                    activeAccent
                } else {
                    MiuixTheme.colorScheme.onSurface
                },
            )
        }
    }
}

/** 会话输入栏中的本地 ASR 运行时控制。模型文件保留在磁盘，按钮只加载或释放内存运行时。 */
@Composable
internal fun LocalAsrRuntimeButton(settings: SpeechSettings?) {
    if (settings?.asr != AsrProvider.LOCAL || settings.localAsrModelId.isBlank()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtimeStates by LocalSpeechRuntime.states.collectAsStateWithLifecycle()
    val runtime = runtimeStates[LocalSpeechKind.ASR]
        ?.takeIf { it.recordId == settings.localAsrModelId }
    val starting = runtime?.phase == LocalSpeechRuntimePhase.STARTING
    val stopping = runtime?.phase == LocalSpeechRuntimePhase.STOPPING
    val ready = runtime?.phase == LocalSpeechRuntimePhase.READY
    val enabled = !starting && !stopping
    val label = when {
        starting -> "正在加载本地识别模型"
        stopping -> "正在释放本地识别模型"
        ready -> "卸载本地识别模型"
        else -> "启动本地识别模型"
    }
    io.github.mangi.nexo.ui.components.NexoGlassIconButton(
        onClick = {
            scope.launch {
                try {
                    if (ready) LocalSpeechRuntime.stop(settings.localAsrModelId)
                    else LocalSpeechRuntime.warmUp(settings, LocalSpeechKind.ASR)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Toast.makeText(context, failure.message ?: "本地识别模型操作失败", Toast.LENGTH_SHORT).show()
                }
            }
        },
        enabled = enabled,
        size = ComposerActionButtonSize,
        accent = MiuixTheme.colorScheme.primary,
        selected = ready,
        elevated = false,
        shadowElevation = 0.dp,
    ) {
        io.github.mangi.nexo.ui.components.NexoSculptedIcon(
            icon = if (ready || stopping) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
            contentDescription = label,
            size = ComposerActionGlyphSize,
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}

/** 输入栏上方的听写状态条：录音中显示电平与完成/取消，错误给出设置或关闭出口。 */
@Composable
internal fun SpeechInputFeedback(controller: SpeechInputController, showActiveOverlay: Boolean = true) {
    val state by controller.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    if (state.active && showActiveOverlay) {
        Dialog(
            onDismissRequest = controller::cancel,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            io.github.mangi.nexo.ui.components.ApplyDialogWindowGlassBlur()
            VoiceInputOverlay(
                preview = state.preview.ifBlank { state.progress },
                level = { controller.state.value.level },
                onCancel = controller::cancel,
                onFinish = controller::finish,
            )
        }
        return
    }
    AnimatedVisibility(
        visible = state.error != null,
        enter = fadeIn(tween(160)) + expandVertically(tween(160)),
        exit = fadeOut(tween(100)) + shrinkVertically(tween(140)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .heightIn(min = 38.dp)
                .nexoGlassSurface(
                    cornerRadius = 19.dp,
                    accent = StatusError,
                    selected = true,
                    shadowElevation = 1.5.dp,
                )
                .padding(start = 14.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.error != null) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(StatusError),
                )
            }
            Text(
                text = state.error ?: state.preview.ifBlank { state.progress },
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = if (state.error != null) {
                    MiuixTheme.colorScheme.onSurface
                } else {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.configureAvailable) {
                SpeechFeedbackAction(
                    text = stringResource(R.string.speech_open_settings),
                    primary = true,
                    onClick = { openSpeechSettings(context) },
                )
            }
            IconButton(onClick = controller::cancel, minWidth = 28.dp, minHeight = 28.dp) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_cancel),
                    modifier = Modifier.size(15.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun VoiceInputOverlay(
    preview: String,
    level: () -> Float,
    onCancel: () -> Unit,
    onFinish: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val voiceGlass = io.github.mangi.nexo.ui.app.LocalNexoDesignTokens.current.skin.isGlass
    val popProgress = remember { androidx.compose.animation.core.Animatable(0.05f) }
    LaunchedEffect(Unit) {
        popProgress.animateTo(
            targetValue = 1f,
            animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.54f, stiffness = 430f),
        )
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background.copy(alpha = (if (voiceGlass) 0.18f else 0.34f) * popProgress.value.coerceIn(0f, 1f))),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val p = popProgress.value
        Column(
            modifier = Modifier
                .padding(horizontal = 20.dp, vertical = 28.dp)
                .padding(bottom = 104.dp)
                .widthIn(min = 296.dp, max = 348.dp)
                .graphicsLayer {
                    alpha = p.coerceIn(0f, 1f)
                    scaleX = 0.44f + 0.56f * p
                    scaleY = 0.38f + 0.62f * p
                    translationY = (1f - p) * 72f
                    transformOrigin = TransformOrigin(0.5f, 1f)
                }
                .nexoGlassSurface(
                    cornerRadius = 28.dp,
                    accent = accent,
                    elevated = true,
                    selected = false,
                    shadowElevation = 8.dp,
                )
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(accent, CircleShape),
                )
                Spacer(modifier = Modifier.width(7.dp))
                Text(
                    text = "流体粒子语音舱",
                    color = colors.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "正在聆听",
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Box(
                modifier = Modifier.size(116.dp),
                contentAlignment = Alignment.Center,
            ) {
                ComposerVoiceOrb(
                    active = true,
                    level = level,
                    modifier = Modifier.size(116.dp),
                )
                NexoFluidSpectrumWave(
                    active = true,
                    level = level,
                    modifier = Modifier.size(width = 58.dp, height = 28.dp),
                    barCount = 11,
                    primaryColor = accent,
                    secondaryColor = Color(0xFFA855F7),
                )
            }
            Text(
                text = preview.ifBlank { "请自然说出你的想法…" },
                color = colors.onSurface.copy(alpha = if (preview.isBlank()) 0.58f else 0.92f),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                VoiceOverlayAction(
                    label = stringResource(R.string.action_cancel),
                    icon = Icons.Rounded.Close,
                    onClick = onCancel,
                )
                VoiceOverlayAction(
                    label = stringResource(R.string.action_done),
                    icon = Icons.Rounded.Check,
                    primary = true,
                    onClick = onFinish,
                )
            }
        }
    }
}

@Composable
private fun VoiceInputOrb(
    level: () -> Float,
    phase: Float,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val highlight = MiuixTheme.colorScheme.onPrimary
    Canvas(modifier = modifier) {
        val liveLevel = sqrt(level().coerceIn(0f, 1f))
        val radius = size.minDimension / 2f
        for (index in 0..3) {
            val progress = (phase + index * 0.25f) % 1f
            drawCircle(
                color = accent.copy(alpha = (1f - progress) * 0.20f),
                radius = radius * (0.42f + progress * 0.54f),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.4.dp.toPx()),
            )
        }
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    highlight.copy(alpha = 0.95f),
                    accent.copy(alpha = 0.58f),
                    Color.Transparent,
                ),
                center = center,
                radius = radius * (0.60f + liveLevel * 0.22f),
            ),
            radius = radius * (0.54f + liveLevel * 0.18f),
        )
        val barCount = 9
        val barWidth = 3.2.dp.toPx()
        val gap = 4.2.dp.toPx()
        val totalWidth = barCount * barWidth + (barCount - 1) * gap
        val startX = center.x - totalWidth / 2f
        repeat(barCount) { index ->
            val wave = (sin((phase * PI * 2f) + index * 0.68f).toFloat() + 1f) / 2f
            val barHeight = 8.dp.toPx() + (24.dp.toPx() * (0.32f + liveLevel * 0.72f) * wave)
            drawRoundRect(
                color = highlight.copy(alpha = 0.90f),
                topLeft = Offset(startX + index * (barWidth + gap), center.y - barHeight / 2f),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f),
            )
        }
    }
}

@Composable
private fun VoiceOverlayAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.95f, label = "voice-act-$label")
            .nexoControlSurface(
                cornerRadius = 18.dp,
                accent = colors.primary,
                elevated = false,
                selected = primary,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        NexoSculptedIcon(
            icon = icon,
            contentDescription = null,
            size = 16.dp,
            tint = if (primary) colors.primary else colors.onSurface.copy(alpha = 0.78f),
        )
        Text(
            text = label,
            color = if (primary) colors.primary else colors.onSurface.copy(alpha = 0.78f),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/**
 * 录音电平波形。录音端约 5 次/秒上报 RMS，这里逐帧做包络插值：上升快、回落慢，
 * 说话时跳动跟手，停顿时平滑收回。电平与包络只在绘制阶段读取，帧循环不触发重组。
 */
@Composable
private fun SpeechLevelBars(level: () -> Float) {
    val color = MiuixTheme.colorScheme.primary
    val envelope = remember { FloatArray(LEVEL_BAR_WEIGHTS.size) }
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) withFrameNanos { frame = it }
    }
    Canvas(modifier = Modifier.size(width = 22.dp, height = 16.dp)) {
        frame
        // RMS 与听感近似对数关系，开方后小声说话也能看到明显起伏。
        val input = sqrt(level().coerceIn(0f, 1f))
        val barWidth = 2.5.dp.toPx()
        val gap = (size.width - barWidth * envelope.size) / (envelope.size - 1)
        val minHeight = barWidth
        envelope.indices.forEach { index ->
            val jitter = 1f + (Random.nextFloat() * 2f - 1f) * LEVEL_BAR_JITTER
            val target = (input * LEVEL_BAR_WEIGHTS[index] * jitter).coerceIn(0f, 1f)
            val current = envelope[index]
            envelope[index] = current + (target - current) * if (target > current) LEVEL_ATTACK else LEVEL_RELEASE
            val height = minHeight + (size.height - minHeight) * envelope[index]
            drawRoundRect(
                color = color,
                topLeft = Offset(index * (barWidth + gap), (size.height - height) / 2f),
                size = Size(barWidth, height),
                cornerRadius = CornerRadius(barWidth / 2f),
            )
        }
    }
}

private val LEVEL_BAR_WEIGHTS = floatArrayOf(0.5f, 0.8f, 1f, 0.75f, 0.55f)
private const val LEVEL_ATTACK = 0.4f
private const val LEVEL_RELEASE = 0.15f
private const val LEVEL_BAR_JITTER = 0.04f

@Composable
private fun SpeechFeedbackAction(text: String, primary: Boolean = false, onClick: () -> Unit) {
    val tint = if (primary) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
    val background = if (primary) {
        MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
    } else {
        MiuixTheme.colorScheme.surfaceContainerHigh
    }
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(background)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = tint,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

internal val LocalVoiceSessionEngine = staticCompositionLocalOf<VoiceSessionEngine> { VoiceSessionEngine.shared }
internal val LocalSpeechPlayback = staticCompositionLocalOf<SpeechPlaybackController?> { null }
internal val LocalSpeechPlaybackEnabled = compositionLocalOf { false }
private val LocalChatAutoReadEnabled = compositionLocalOf { false }

/**
 * 聊天页自动朗读：一轮回答在本页流式生成并正常结束后，朗读这一轮的最终回答。
 * 只认在本页看到过流式生成的回答，切换会话、打开历史或停止、失败的回合都不会补读。
 */
@Composable
internal fun SpeechAutoReadAloud(messages: List<AgentChatMessageUi>, isStreaming: Boolean) {
    val controller = LocalSpeechPlayback.current ?: return
    val enabled = LocalChatAutoReadEnabled.current
    var wasEnabled by remember { mutableStateOf(enabled) }
    LaunchedEffect(enabled) {
        if (wasEnabled && !enabled) controller.stop()
        wasEnabled = enabled
    }
    if (!enabled) return // No transcript scan or message-keyed coroutine when narration is off.

    val overlay = messages as? TailOverlayList
    val tail = overlay?.tail as? AgentMessageUi
    val streamingId = when {
        !isStreaming -> null
        tail?.isStreaming == true -> tail.id
        overlay != null && overlay.tail is io.github.mangi.nexo.ui.model.UserMessageUi -> null
        else -> {
            val prefix = overlay?.prefix ?: messages
            remember(prefix) { chatNarration.streamingId(prefix) }
        }
    }
    // The ID is stable across token deltas. Only stream boundaries need an effect.
    var watchedId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(isStreaming, streamingId) {
        if (isStreaming) {
            if (streamingId != null) watchedId = streamingId
        } else {
            val watched = watchedId ?: return@LaunchedEffect
            watchedId = null
            chatNarration.completed(messages, watched)?.let { controller.speak(it.id, it.content) }
        }
    }
}

/**
 * 朗读控制器随聊天页存在；未配置播报服务时朗读入口整体隐藏。
 * 退到后台或锁屏时继续朗读（出声期间由前台播放服务保活），离开聊天页才停止。
 */
@Composable
internal fun SpeechPlaybackHost(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = LocalVoiceSessionEngine.current
    val ownerId = remember { "chat-read-aloud-${UUID.randomUUID()}" }
    val controller = remember(engine, ownerId) {
        val appContext = context.applicationContext
        lateinit var created: SpeechPlaybackController
        var foreground: java.io.Closeable? = null
        created = SpeechPlaybackController(
            context = context,
            scope = scope,
            beforePlayback = { foreground = ReadAloudPlaybackService.start(appContext) { created.stop() } },
            afterPlayback = { foreground?.close(); foreground = null },
            interruptOnScreenOff = false,
            sessionEngine = engine,
            sessionSurface = VoiceSessionSurface.READ_ALOUD,
            sessionOwnerId = ownerId,
        )
        created
    }
    val settings by remember { SpeechSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    DisposableEffect(engine, ownerId, controller) {
        engine.attachSurface(
            surface = VoiceSessionSurface.READ_ALOUD,
            ownerId = ownerId,
            activateImmediately = false,
            onPreempted = { controller.stop() },
        )
        onDispose {
            controller.stop()
            engine.detachSurface(ownerId)
        }
    }
    SpeechPlaybackErrors(controller)
    CompositionLocalProvider(
        LocalVoiceSessionEngine provides engine,
        LocalSpeechPlayback provides controller,
        LocalSpeechPlaybackEnabled provides (settings != null && settings?.tts != TtsProvider.NONE),
        LocalChatAutoReadEnabled provides (settings?.let { it.chatAutoSpeak && it.tts != TtsProvider.NONE } == true),
        content = content,
    )
}

@Composable
internal fun SpeechPlaybackErrors(controller: SpeechPlaybackController) {
    val context = LocalContext.current
    val state by controller.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.error) {
        state.error?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
}

/** 朗读入口与相邻的消息操作共享同一套尺寸与弱化配色，播放中转为停止。 */
@Composable
internal fun SpeechReadAloudButton(messageId: String, text: String) {
    val controller = LocalSpeechPlayback.current ?: return
    if (!LocalSpeechPlaybackEnabled.current) return
    val state by controller.state.collectAsStateWithLifecycle()
    val active = state.messageId == messageId
    IconButton(
        onClick = { if (active) controller.stop() else controller.speak(messageId, text) },
        minWidth = AnswerActionSize,
        minHeight = 34.dp,
    ) {
        Icon(
            imageVector = if (active) {
                io.github.mangi.nexo.ui.components.ChatReplyActionIcons.StopRead
            } else {
                io.github.mangi.nexo.ui.components.ChatReplyActionIcons.ReadAloud
            },
            contentDescription = stringResource(
                if (active) R.string.speech_read_stop else R.string.speech_read_aloud,
            ),
            modifier = Modifier.size(if (active) 14.5.dp else 15.5.dp),
            tint = if (active) {
                MiuixTheme.colorScheme.primary
            } else {
                MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.78f)
            },
        )
    }
}
