package io.github.mangi.nexo.ui.voice.assistant

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.voice.NexoSpeechState
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun NexoSpeechFeedback(
    speech: NexoSpeechState,
    colors: NexoVoicePanelColors,
    onOpenSpeechSettings: () -> Unit,
) {
    val message = speech.message ?: speech.errorRes?.let { stringResource(it) }
    val dark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val dotColor = if (speech.feedbackIsError) {
        if (dark) Color(0xFFFF6B6B) else Color(0xFFE5484D)
    } else {
        MiuixTheme.colorScheme.primary
    }
    val actionTint = MiuixTheme.colorScheme.primary
    val actionBackground = actionTint.copy(alpha = if (dark) 0.20f else 0.10f)

    AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = fadeIn(tween(180)) + expandVertically(
            expandFrom = Alignment.Bottom,
            animationSpec = tween(200, easing = FastOutSlowInEasing),
        ),
        exit = fadeOut(tween(120)) + shrinkVertically(
            shrinkTowards = Alignment.Bottom,
            animationSpec = tween(160, easing = FastOutSlowInEasing),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(CircleShape)
                    .background(colors.chipBackground)
                    .border(0.75.dp, colors.chipStroke, CircleShape)
                    .then(
                        if (speech.configureAvailable) {
                            Modifier.clickable(onClick = onOpenSpeechSettings)
                        } else {
                            Modifier
                        },
                    )
                    .padding(
                        start = 14.dp,
                        end = if (speech.configureAvailable) 6.dp else 14.dp,
                        top = 5.dp,
                        bottom = 5.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                NexoSingleLineText(
                    text = message.orEmpty(),
                    color = colors.inputPrimary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (speech.configureAvailable) {
                    Spacer(modifier = Modifier.width(2.dp))
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(actionBackground)
                            .clickable(onClick = onOpenSpeechSettings)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        NexoSingleLineText(
                            text = stringResource(R.string.speech_open_settings),
                            color = actionTint,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}
