package io.github.mangi.nexo.ui.voice.assistant

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.voice.NexoSpeechPhase
import io.github.mangi.nexo.agent.voice.NexoSpeechState
import io.github.mangi.nexo.agent.voice.NexoVoicePhase
import io.github.mangi.nexo.agent.voice.NexoVoiceUiState
import io.github.mangi.nexo.ui.components.NexoMotion
import io.github.mangi.nexo.ui.components.NexoShapes
import io.github.mangi.nexo.ui.components.rememberIsForegroundAnimationActive
import kotlinx.coroutines.flow.first
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.role

@Composable
internal fun AssistantComposer(
    state: NexoVoiceUiState,
    input: String,
    speech: NexoSpeechState,
    recognitionEnabled: Boolean,
    inputFocusRequestKey: Int,
    onInputFocus: () -> Unit,
    onMicrophone: (holdToTalk: Boolean) -> Unit,
    onCancelSpeech: () -> Unit,
    onFinishSpeech: () -> Unit,
    onStopSpeaking: () -> Unit,
    onOpenSpeechSettings: () -> Unit,
    onKeyboard: () -> Unit,
    keyboardVisible: Boolean,
    colors: NexoVoicePanelColors,
    onInputChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    onToggleDuplexMute: ((muted: Boolean) -> Unit)? = null,
) {
    var duplexMuted by remember { mutableStateOf(speech.duplexMuted) }
    var prevBargeInArmed by remember { mutableStateOf(speech.bargeInArmed) }
    LaunchedEffect(speech.duplexMuted) {
        duplexMuted = speech.duplexMuted
    }
    LaunchedEffect(speech.bargeInArmed, speech.speaking, speech.active, speech.duplexMuted) {
        if (speech.bargeInArmed && !prevBargeInArmed && !speech.duplexMuted) {
            duplexMuted = false
        } else if (!speech.bargeInArmed && !speech.speaking && !speech.active && !speech.duplexMuted) {
            duplexMuted = false
        }
        prevBargeInArmed = speech.bargeInArmed
    }
    val showDuplexBar = recognitionEnabled && (speech.bargeInArmed || duplexMuted)
    Column(
        modifier = modifier,
    ) {
        if (recognitionEnabled) NexoSpeechFeedback(speech, colors, onOpenSpeechSettings)
        AnimatedVisibility(
            visible = showDuplexBar,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(140)),
        ) {
            AssistantDuplexStatusRow(
                muted = duplexMuted,
                colors = colors,
                onToggleMute = { nextMuted ->
                    duplexMuted = nextMuted
                    if (onToggleDuplexMute != null) {
                        onToggleDuplexMute(nextMuted)
                    } else if (nextMuted) {
                        onCancelSpeech()
                    } else {
                        onMicrophone(false)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
            )
        }
        AnimatedContent(
            // 按住说话期间保持输入栏：切换布局会移除正被按住的按钮，松手事件随之丢失。
            targetState = recognitionEnabled && speech.active && !speech.holdToTalk && state.messages.isEmpty(),
            transitionSpec = {
                fadeIn(tween(250)) togetherWith fadeOut(tween(160)) using
                    SizeTransform(clip = false)
            },
            contentAlignment = Alignment.BottomCenter,
            label = "assistant_input_mode",
        ) { voiceMode ->
            if (voiceMode) {
                AssistantVoiceEntry(speech, input, colors, onKeyboard, onFinishSpeech)
            } else {
                AssistantInputBar(
                    state = state,
                    input = input,
                    speech = speech,
                    recognitionEnabled = recognitionEnabled,
                    inputFocusRequestKey = inputFocusRequestKey,
                    onInputFocus = onInputFocus,
                    onMicrophone = onMicrophone,
                    onCancelSpeech = onCancelSpeech,
                    onFinishSpeech = onFinishSpeech,
                    onStopSpeaking = onStopSpeaking,
                    keyboardVisible = keyboardVisible,
                    colors = colors,
                    onInputChange = onInputChange,
                    onSubmit = onSubmit,
                    onStop = onStop,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun AssistantInputBar(
    state: NexoVoiceUiState,
    input: String,
    speech: NexoSpeechState,
    recognitionEnabled: Boolean,
    inputFocusRequestKey: Int,
    onInputFocus: () -> Unit,
    onMicrophone: (holdToTalk: Boolean) -> Unit,
    onCancelSpeech: () -> Unit,
    onFinishSpeech: () -> Unit,
    onStopSpeaking: () -> Unit,
    keyboardVisible: Boolean,
    colors: NexoVoicePanelColors,
    onInputChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val canSubmit = input.isNotBlank() && !speech.active
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val windowInfo = LocalWindowInfo.current
    val inputEnabled = !speech.active
    LaunchedEffect(inputFocusRequestKey, inputEnabled) {
        if (inputFocusRequestKey < 0 || !inputEnabled) return@LaunchedEffect
        // 输入栏挂载且浮窗取得焦点后再连接 IME，避免动画切换时请求落在尚不存在的输入框上。
        withFrameNanos { }
        snapshotFlow { windowInfo.isWindowFocused }.first { it }
        focusRequester.requestFocus()
        withFrameNanos { }
        keyboard?.show()
    }
    var textFocused by remember { mutableStateOf(false) }
    val inputHighlighted = textFocused || keyboardVisible
    val inputBackground by animateColorAsState(
        targetValue = if (inputHighlighted) colors.focusedInput else colors.input,
        animationSpec = tween(180, easing = LinearOutSlowInEasing),
        label = "assistant_input_background",
    )
    val inputBorder by animateColorAsState(
        targetValue = if (inputHighlighted) {
            colors.inputPrimary.copy(alpha = 0.22f)
        } else {
            colors.chipStroke
        },
        animationSpec = tween(180, easing = LinearOutSlowInEasing),
        label = "assistant_input_border",
    )
    val contentColor = colors.inputPrimary
    val hintColor = colors.inputTertiary
    val inputShape = NexoShapes.input
    val inputBrush = Brush.linearGradient(
        colors = listOf(
            inputBackground.copy(alpha = (inputBackground.alpha * 0.92f).coerceAtMost(1f)),
            inputBackground,
            inputBackground.copy(alpha = (inputBackground.alpha * 0.82f).coerceAtMost(1f)),
        ),
    )
    val trailingIcon = when {
        speech.active -> R.drawable.ic_assistant_stop
        canSubmit -> R.drawable.ic_assistant_send
        state.phase == NexoVoicePhase.PROCESSING -> R.drawable.ic_assistant_stop
        speech.speaking -> R.drawable.ic_assistant_voice
        canSubmit || !recognitionEnabled -> R.drawable.ic_assistant_send
        else -> R.drawable.ic_assistant_voice
    }
    val trailingDescription = when {
        speech.active -> R.string.voice_finish_speech
        canSubmit -> R.string.voice_send
        state.phase == NexoVoicePhase.PROCESSING -> R.string.action_stop
        speech.speaking -> R.string.voice_interrupt_speak
        canSubmit || !recognitionEnabled -> R.string.voice_send
        else -> R.string.voice_tap_to_speak
    }
    val trailingAction = when {
        speech.active -> onFinishSpeech
        canSubmit -> onSubmit
        state.phase == NexoVoicePhase.PROCESSING -> onStop
        speech.speaking -> ({ onMicrophone(false) })
        canSubmit || !recognitionEnabled -> onSubmit
        else -> { { onMicrophone(false) } }
    }
    Row(
        modifier = modifier
            .heightIn(min = 54.dp)
            .clip(inputShape)
            .background(inputBrush)
            .border(
                if (inputHighlighted) 1.dp else 0.75.dp,
                inputBorder,
                inputShape,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .padding(start = 18.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 朗读中留一个安静的停止入口：不想说话时也能立刻收声。
        AnimatedVisibility(
            visible = speech.speaking,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(140)),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onStopSpeaking),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_assistant_stop),
                        contentDescription = stringResource(R.string.voice_stop_speaking),
                        modifier = Modifier.size(16.dp),
                        tint = colors.inputSecondary,
                    )
                }
                Spacer(Modifier.width(8.dp))
            }
        }
        BasicTextField(
            value = input,
            onValueChange = onInputChange,
            modifier = Modifier
                .weight(1f)
                .padding(end = 6.dp, top = 8.dp, bottom = 8.dp)
                .onFocusChanged {
                    if (it.isFocused && !textFocused) onInputFocus()
                    textFocused = it.isFocused
                }
                .focusRequester(focusRequester),
            enabled = inputEnabled,
            textStyle = TextStyle(
                color = contentColor,
                fontSize = 15.sp,
                lineHeight = 22.sp,
            ),
            cursorBrush = SolidColor(contentColor),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (canSubmit) onSubmit() }),
            maxLines = 4,
            minLines = 1,
            decorationBox = { innerTextField ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (input.isEmpty()) {
                        Text(
                            text = stringResource(
                                when {
                                    speech.holdToTalk -> R.string.voice_release_to_send
                                    speech.speaking && speech.bargeInArmed -> R.string.voice_interrupt_hint
                                    speech.speaking -> R.string.voice_speaking_hint
                                    else -> R.string.voice_input_hint
                                },
                            ),
                            color = hintColor,
                            fontSize = 15.sp,
                            lineHeight = 22.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
        )
        AssistantTrailingButton(
            iconRes = trailingIcon,
            contentDescription = stringResource(trailingDescription),
            tint = contentColor,
            enabled = speech.phase != NexoSpeechPhase.RECOGNIZING &&
                (recognitionEnabled || canSubmit || state.phase == NexoVoicePhase.PROCESSING),
            holdToTalkAvailable = recognitionEnabled && !speech.active && !canSubmit && state.phase != NexoVoicePhase.PROCESSING,
            halo = speech.speaking && speech.bargeInArmed,
            prominent = canSubmit,
            onClick = trailingAction,
            onHoldStart = { onMicrophone(true) },
            onHoldEnd = onFinishSpeech,
            onHoldCancel = onCancelSpeech,
        )
        if (state.phase == NexoVoicePhase.PROCESSING && recognitionEnabled && !speech.active) {
            AssistantTrailingButton(iconRes = R.drawable.ic_assistant_voice, contentDescription = "语音补充",
                tint = contentColor, enabled = true, holdToTalkAvailable = true, halo = false,
                prominent = false,
                onClick = { onMicrophone(false) }, onHoldStart = { onMicrophone(true) }, onHoldEnd = onFinishSpeech, onHoldCancel = onCancelSpeech)
        }
    }
}

/**
 * 输入栏尾部按钮。空闲时长按进入按住说话：松手发送，手指移出按钮取消；
 * 长按触发后不再派发点击，避免松手时又按旧状态开始一次新的录音。
 */
@Composable
private fun AssistantTrailingButton(
    iconRes: Int,
    contentDescription: String,
    tint: Color,
    enabled: Boolean,
    holdToTalkAvailable: Boolean,
    halo: Boolean,
    prominent: Boolean = false,
    onClick: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit,
    onHoldCancel: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val currentClick by rememberUpdatedState(onClick)
    val currentHoldAvailable by rememberUpdatedState(holdToTalkAvailable)
    val currentHoldStart by rememberUpdatedState(onHoldStart)
    val currentHoldEnd by rememberUpdatedState(onHoldEnd)
    val currentHoldCancel by rememberUpdatedState(onHoldCancel)
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.9f else 1f,
        animationSpec = NexoMotion.pressSpring(),
        label = "assistant_trailing_scale",
    )
    val interactionShape = NexoShapes.button
    val primary = MiuixTheme.colorScheme.primary
    val buttonBrush = if (prominent) {
        Brush.linearGradient(
            listOf(
                primary.copy(alpha = 0.96f),
                Color(0xFF5AA7FF),
                primary.copy(alpha = 0.90f),
            ),
        )
    } else {
        Brush.linearGradient(listOf(Color.White.copy(alpha = 0.07f), Color.White.copy(alpha = 0.015f)))
    }
    val buttonStroke = if (prominent) Color.White.copy(alpha = 0.34f) else tint.copy(alpha = 0.12f)
    val iconTint = if (!enabled) tint.copy(alpha = 0.34f) else if (prominent) Color.White else tint
    // 朗读中话筒确实在听：用一圈缓慢呼吸的描边表示“说句话就能打断”。
    val animateHalo = halo && rememberIsForegroundAnimationActive()
    val haloAlphaState = if (animateHalo) {
        val haloTransition = rememberInfiniteTransition(label = "assistant_mic_halo")
        haloTransition.animateFloat(
            initialValue = 0.10f,
            targetValue = 0.42f,
            animationSpec = infiniteRepeatable(
                animation = tween(1200, easing = LinearOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "assistant_mic_halo_alpha",
        )
    } else {
        null
    }
    Box(
        modifier = Modifier
            .size(44.dp)
            .shadow(
                elevation = if (prominent) 7.dp else 0.dp,
                shape = interactionShape,
                ambientColor = primary.copy(alpha = 0.20f),
                spotColor = primary.copy(alpha = 0.30f),
            )
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(interactionShape)
            .background(buttonBrush)
            .border(0.8.dp, buttonStroke, interactionShape)
            .then(
                if (halo) {
                    Modifier.drawWithContent {
                        drawContent()
                        val strokePx = 1.2.dp.toPx()
                        drawCircle(
                            color = tint.copy(alpha = haloAlphaState?.value ?: 0.24f),
                            radius = (size.minDimension - strokePx) * 0.5f,
                            style = Stroke(width = strokePx),
                        )
                    }
                } else {
                    Modifier
                },
            )
            // 手势检测不产生无障碍动作；读屏用户只需要点击语义，按住说话依赖触摸时长不适合读屏。
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!enabled) disabled()
                onClick { if (enabled) currentClick(); enabled }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                var holding = false
                detectTapGestures(
                    onPress = {
                        pressed = true
                        val released = tryAwaitRelease()
                        pressed = false
                        if (holding) {
                            holding = false
                            if (released) currentHoldEnd() else currentHoldCancel()
                        }
                    },
                    onLongPress = {
                        if (currentHoldAvailable) {
                            holding = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            currentHoldStart()
                        }
                    },
                    onTap = { currentClick() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = if (prominent) 0.26f else 0.05f),
                            Color.Transparent,
                            Color.Black.copy(alpha = if (prominent) 0.06f else 0f),
                        ),
                    ),
                ),
        )
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            modifier = Modifier.size(24.dp),
            tint = iconTint,
        )
    }
}

@Composable
private fun AssistantVoiceEntry(
    speech: NexoSpeechState,
    input: String,
    colors: NexoVoicePanelColors,
    onKeyboard: () -> Unit,
    onFinishSpeech: () -> Unit,
) {
    val controls = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(400)
        controls.animateTo(1f, tween(180))
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = input.ifBlank {
                stringResource(
                    if (speech.phase == NexoSpeechPhase.RECOGNIZING) {
                        R.string.voice_recognizing
                    } else {
                        R.string.voice_listening
                    },
                )
            },
            fontSize = 15.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.Medium,
            color = Color.White,
            style = TextStyle(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.45f),
                    offset = Offset(0f, 1f),
                    blurRadius = 3f,
                ),
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        AssistantRoundButton(
            iconRes = R.drawable.ic_assistant_keyboard_float,
            contentDescription = stringResource(R.string.voice_use_keyboard),
            colors = colors,
            progress = controls.value,
            enabled = controls.value >= 0.5f,
            onClick = onKeyboard,
        )
        Spacer(Modifier.width(10.dp))
        AssistantRoundButton(
            iconRes = R.drawable.ic_assistant_stop,
            contentDescription = stringResource(R.string.voice_finish_speech),
            colors = colors,
            progress = controls.value,
            enabled = controls.value >= 0.5f && speech.phase != NexoSpeechPhase.RECOGNIZING,
            onClick = onFinishSpeech,
        )
    }
}

@Composable
private fun AssistantDuplexStatusRow(
    muted: Boolean,
    colors: NexoVoicePanelColors,
    onToggleMute: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MiuixTheme.colorScheme.primary
    val pillShape = RoundedCornerShape(50)
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .clip(pillShape)
                .background(if (muted) colors.chipBackground else primary.copy(alpha = 0.16f))
                .border(
                    width = 0.75.dp,
                    color = if (muted) colors.chipStroke else primary.copy(alpha = 0.36f),
                    shape = pillShape,
                )
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (muted) colors.inputSecondary else primary),
            )
            Text(
                text = if (muted) "双工已静音" else "双工监听中",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (muted) colors.inputSecondary else colors.inputPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.weight(1f))
        Row(
            modifier = Modifier
                .clip(pillShape)
                .background(colors.chipBackground)
                .border(0.75.dp, colors.chipStroke, pillShape)
                .clickable(role = Role.Button) { onToggleMute(!muted) }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = if (muted) NexoIcons.Mic else NexoIcons.MicOff,
                contentDescription = if (muted) "恢复双工监听" else "静音双工监听",
                tint = colors.inputPrimary,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = if (muted) "恢复监听" else "双工静音",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = colors.inputPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AssistantRoundButton(
    iconRes: Int,
    contentDescription: String,
    colors: NexoVoicePanelColors,
    progress: Float,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .graphicsLayer {
                alpha = progress
                scaleX = 0.88f + progress * 0.12f
                scaleY = 0.88f + progress * 0.12f
            }
            .clip(CircleShape)
            .background(colors.chipBackground)
            .border(0.75.dp, colors.chipStroke, CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = colors.inputPrimary,
            modifier = Modifier.size(20.dp),
        )
    }
}
