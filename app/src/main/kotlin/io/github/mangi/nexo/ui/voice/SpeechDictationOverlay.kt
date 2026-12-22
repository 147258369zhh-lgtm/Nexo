package io.github.mangi.nexo.ui.voice

import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.mangi.nexo.agent.voice.NexoSpeechPhase
import io.github.mangi.nexo.agent.voice.SpeechInputController
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoBackdrop
import io.github.mangi.nexo.ui.components.LocalNexoRootBackdrop
import io.github.mangi.nexo.ui.components.NexoMotion
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.scaledNexoCorner
import io.github.mangi.nexo.ui.components.smoothShape
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 对话输入栏上方的非模态「液态声波灵动舱」：
 * 点击语音按钮后从底部锚点以 Q 弹果冻曲线向上生长展开，关闭时反向吸入收拢，不遮挡输入框正文且无需重复转写文本。
 */
@Composable
internal fun SpeechDictationOverlay(
    controller: SpeechInputController,
    visible: Boolean,
    onStart: () -> Unit,
    onDismiss: () -> Unit,
    onFinish: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val hasError = state.error != null
    val effectiveVisible = visible || hasError
    var keepMounted by remember { mutableStateOf(effectiveVisible) }
    val popProgress = remember { Animatable(if (effectiveVisible) 1f else 0f) }

    LaunchedEffect(effectiveVisible) {
        if (effectiveVisible) {
            keepMounted = true
            if (popProgress.value < 0.1f) {
                popProgress.snapTo(0.02f)
            }
            popProgress.animateTo(
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.54f, stiffness = 430f),
            )
        } else if (keepMounted) {
            popProgress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 155, easing = FastOutSlowInEasing),
            )
            keepMounted = false
        }
    }

    if (!keepMounted && !effectiveVisible) return

    val context = LocalContext.current
    val request = rememberSpeechPermission {
        onStart()
        controller.start()
    }
    val density = LocalDensity.current
    val gapPx = with(density) { 10.dp.roundToPx() }
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val dismissAll = {
        controller.cancel()
        onDismiss()
    }

    if (effectiveVisible) {
        BackHandler(onBack = dismissAll)
    }

    Box(Modifier.fillMaxWidth()) {
        Popup(
            alignment = Alignment.BottomCenter,
            offset = IntOffset(0, -gapPx),
            properties = PopupProperties(focusable = false),
        ) {
            // Popup runs in its own PopupWindow: isolate it from MainActivity's LayerBackdrop so
            // cross-window coordinate/FBO mismatches cannot bleed torn dark streaks across the capsule.
            CompositionLocalProvider(
                LocalNexoRootBackdrop provides null,
                LocalNexoBackdrop provides null,
            ) {
            val maxRisePx = with(density) { 26.dp.toPx() }
            val tokens = LocalNexoDesignTokens.current
            val isGlassSkin = tokens.skin.isGlass
            val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
            val scaledRadius = remember(tokens.cornerRadiusScale) {
                28.dp.scaledNexoCorner(tokens.cornerRadiusScale)
            }
            val capsuleShape = remember(scaledRadius) { smoothShape(scaledRadius) }
            val frostedBacking = remember(isGlassSkin, isDark) {
                when {
                    !isGlassSkin -> Color.Transparent
                    isDark -> Color(0xFF151923).copy(alpha = 0.90f)
                    else -> Color(0xFFF8FAFE).copy(alpha = 0.92f)
                }
            }

            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .widthIn(min = 296.dp, max = 356.dp)
                    .graphicsLayer {
                        val p = popProgress.value
                        this.alpha = p.coerceIn(0f, 1f)
                        this.scaleX = 0.42f + 0.58f * p
                        this.scaleY = 0.34f + 0.66f * p
                        this.translationY = (1f - p) * maxRisePx
                        this.transformOrigin = TransformOrigin(0.68f, 1f)
                    }
                    .nexoGlassSurface(
                        cornerRadius = 28.dp,
                        accent = accent,
                        elevated = true,
                        selected = false,
                        shadowElevation = 6.dp,
                        backdrop = null,
                    ),
            ) {
                if (isGlassSkin) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .padding(1.dp)
                            .background(frostedBacking, capsuleShape),
                    )
                }
                Row(
                    modifier = Modifier
                        .widthIn(min = 296.dp, max = 356.dp)
                        .padding(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Box(
                    modifier = Modifier.size(46.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ComposerVoiceOrb(
                        active = state.active,
                        level = { controller.state.value.level },
                        modifier = Modifier.size(46.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.5.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        hasError -> colors.error
                                        state.active -> accent
                                        else -> colors.onSurfaceVariantSummary.copy(alpha = 0.45f)
                                    },
                                ),
                        )
                        Text(
                            text = when {
                                hasError -> state.error.orEmpty()
                                state.phase == NexoSpeechPhase.RECOGNIZING -> "正在收尾识别…"
                                state.active -> "正在聆听你的声音"
                                else -> "已暂停 · 点按继续"
                            },
                            style = MiuixTheme.textStyles.footnote1.copy(
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = if (hasError) colors.error else colors.onSurface,
                            maxLines = if (hasError) 2 else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!hasError) {
                        NexoFluidSpectrumWave(
                            active = state.active,
                            level = { controller.state.value.level },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(20.dp),
                            barCount = 19,
                            primaryColor = accent,
                            secondaryColor = Color(0xFFA855F7),
                        )
                    } else if (state.configureAvailable) {
                        Text(
                            text = "点按进入语音设置 →",
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                            color = accent,
                            modifier = Modifier.clickable { openSpeechSettings(context) },
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DictationCapsuleAction(
                        icon = NexoIcons.Close,
                        label = "取消听写",
                        onClick = dismissAll,
                        size = 34.dp,
                        tint = colors.onSurfaceVariantSummary,
                    )
                    DictationCapsuleAction(
                        icon = if (state.active) NexoIcons.Pause else NexoIcons.PlayArrow,
                        label = if (state.active) "暂停听写" else if (hasError) "重试听写" else "继续听写",
                        enabled = !state.active || state.phase == NexoSpeechPhase.LISTENING,
                        onClick = { if (state.active) controller.finish() else request() },
                        size = 36.dp,
                        tint = colors.onSurface,
                        morphKey = state.active,
                    )
                    if (!hasError) {
                        DictationPrimaryFinishAction(
                            label = "完成听写",
                            onClick = onFinish,
                        )
                    }
                }
                }
            }
            }
        }
    }
}

@Composable
@SuppressLint("UnusedContentLambdaTargetStateParameter")
private fun DictationCapsuleAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    size: androidx.compose.ui.unit.Dp = 36.dp,
    tint: Color = MiuixTheme.colorScheme.onSurface,
    morphKey: Boolean? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .size(size)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.86f, label = "dict-act-$label")
            .nexoControlSurface(
                cornerRadius = size / 2,
                elevated = true,
                pressed = pressed && enabled,
                shadowElevation = 1.dp,
            )
            .semantics { contentDescription = label }
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (morphKey != null) {
            AnimatedContent(
                targetState = morphKey,
                transitionSpec = {
                    (fadeIn(tween(120)) + scaleIn(NexoMotion.jellyBounceSpring(), initialScale = 0.65f))
                        .togetherWith(fadeOut(tween(80)) + scaleOut(tween(80), targetScale = 0.65f))
                },
                label = "dict-icon-morph",
            ) { _ ->
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    modifier = Modifier.size(18.dp),
                    tint = tint.copy(alpha = if (enabled) 0.94f else 0.35f),
                )
            }
        } else {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(17.dp),
                tint = tint.copy(alpha = if (enabled) 0.90f else 0.35f),
            )
        }
    }
}

@Composable
private fun DictationPrimaryFinishAction(
    label: String,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(38.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.84f, label = "dict-finish")
            .shadow(
                elevation = 4.dp,
                shape = CircleShape,
                clip = false,
                ambientColor = colors.primary.copy(alpha = 0.24f),
                spotColor = colors.primary.copy(alpha = 0.32f),
            )
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(
                    listOf(colors.primary.copy(alpha = 0.95f), colors.primary),
                ),
                CircleShape,
            )
            .border(0.75.dp, Color.White.copy(alpha = 0.45f), CircleShape)
            .semantics { contentDescription = label }
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = NexoIcons.Check,
            contentDescription = label,
            modifier = Modifier.size(19.dp),
            tint = colors.onPrimary,
        )
    }
}
