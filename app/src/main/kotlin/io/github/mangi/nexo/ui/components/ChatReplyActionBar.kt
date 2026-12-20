package io.github.mangi.nexo.ui.components

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.voice.SpeechReadAloudButton
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.TooltipBox
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Custom fine-stroke (1.55dp) minimalist editorial icon set for the AI reply action bar,
 * replacing chunky stock Material filled glyphs.
 */
internal object ChatReplyActionIcons {
    private val stroke = SolidColor(Color.Black)

    val Copy: ImageVector by lazy {
        ImageVector.Builder("NexoCopy", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(9f, 9f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 11f)
                verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 19f, 21f)
                horizontalLineTo(11f); arcTo(2f, 2f, 0f, false, true, 9f, 19f); close()
            }
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(5f, 15f); horizontalLineTo(4f); arcTo(2f, 2f, 0f, false, true, 2f, 13f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 4f, 3f)
                horizontalLineTo(13f); arcTo(2f, 2f, 0f, false, true, 15f, 5f); verticalLineTo(6f)
            }
        }.build()
    }

    val Copied: ImageVector by lazy {
        ImageVector.Builder("NexoCopied", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = stroke, strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4.5f, 12.5f); lineTo(9.5f, 17.5f); lineTo(19.5f, 6.5f)
            }
        }.build()
    }

    val ReadAloud: ImageVector by lazy {
        ImageVector.Builder("NexoReadAloud", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(4f, 9.5f); horizontalLineTo(7.5f); lineTo(12f, 5.5f); verticalLineTo(18.5f)
                lineTo(7.5f, 14.5f); horizontalLineTo(4f); arcTo(1f, 1f, 0f, false, true, 3f, 13.5f)
                verticalLineTo(10.5f); arcTo(1f, 1f, 0f, false, true, 4f, 9.5f); close()
            }
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round) {
                moveTo(15.5f, 8.8f); quadTo(17.6f, 12f, 15.5f, 15.2f)
            }
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round) {
                moveTo(18.4f, 6.2f); quadTo(21.6f, 12f, 18.4f, 17.8f)
            }
        }.build()
    }

    val StopRead: ImageVector by lazy {
        ImageVector.Builder("NexoStopRead", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = stroke, strokeLineWidth = 1.7f, strokeLineJoin = StrokeJoin.Round) {
                moveTo(7f, 7f); horizontalLineTo(17f); verticalLineTo(17f); horizontalLineTo(7f); close()
            }
        }.build()
    }

    val Regenerate: ImageVector by lazy {
        ImageVector.Builder("NexoRegenerate", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(20f, 11f); arcTo(8f, 8f, 0f, true, false, 18.2f, 16.2f)
            }
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(20f, 5.5f); verticalLineTo(11f); horizontalLineTo(14.5f)
            }
        }.build()
    }

    val Edit: ImageVector by lazy {
        ImageVector.Builder("NexoEditReply", 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = stroke, strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(15.5f, 4.5f); lineTo(19.5f, 8.5f); lineTo(8.5f, 19.5f); lineTo(4f, 20f); lineTo(4.5f, 15.5f); close()
            }
        }.build()
    }

    val MoreDots: ImageVector by lazy {
        ImageVector.Builder("NexoMoreDots", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = stroke) {
                moveTo(6.5f, 12f); arcTo(1.35f, 1.35f, 0f, true, true, 3.8f, 12f); arcTo(1.35f, 1.35f, 0f, true, true, 6.5f, 12f)
                moveTo(13.35f, 12f); arcTo(1.35f, 1.35f, 0f, true, true, 10.65f, 12f); arcTo(1.35f, 1.35f, 0f, true, true, 13.35f, 12f)
                moveTo(20.2f, 12f); arcTo(1.35f, 1.35f, 0f, true, true, 17.5f, 12f); arcTo(1.35f, 1.35f, 0f, true, true, 20.2f, 12f)
            }
        }.build()
    }
}

@Composable
internal fun ChatReplyActionBar(
    message: AgentMessageUi,
    copied: Boolean,
    onCopied: () -> Unit,
    allowSpeech: Boolean,
    showMessageActions: Boolean,
    messageActionsEnabled: Boolean,
    onRegenerate: () -> Unit,
    onFork: (() -> Unit)?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    showReplyMetrics: Boolean,
    trailingSlot: (@Composable () -> Unit)? = null,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var moreMenuExpanded by remember(message.id) { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .offset(x = (-7).dp)
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        AnswerActionButton(
            icon = if (copied) ChatReplyActionIcons.Copied else ChatReplyActionIcons.Copy,
            contentDescription = stringResource(if (copied) R.string.copy_copied else R.string.copy_answer),
            onClick = {
                @Suppress("DEPRECATION")
                clipboardManager.setText(AnnotatedString(message.content))
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                onCopied()
            },
            tint = if (copied) MiuixTheme.colorScheme.primary else null,
        )
        if (allowSpeech) SpeechReadAloudButton(message.id, message.content)
        if (showMessageActions) {
            if (message.characterEditable) {
                AnswerActionButton(
                    icon = ChatReplyActionIcons.Edit,
                    contentDescription = stringResource(R.string.chat_edit_character_reply),
                    onClick = onEdit,
                    enabled = messageActionsEnabled,
                )
            }
            TooltipBox(text = stringResource(R.string.ui_regenerate_2e1905), enabled = messageActionsEnabled) {
                AnswerActionButton(
                    icon = ChatReplyActionIcons.Regenerate,
                    contentDescription = stringResource(R.string.ui_regenerate_reply_84a7d9),
                    onClick = onRegenerate,
                    enabled = messageActionsEnabled,
                )
            }
            Box {
                AnswerActionButton(
                    icon = ChatReplyActionIcons.MoreDots,
                    contentDescription = "更多操作",
                    onClick = { moreMenuExpanded = true },
                    enabled = messageActionsEnabled,
                )
                val menuEntries = buildList<Pair<String, () -> Unit>> {
                    onFork?.let { fork -> add(stringResource(R.string.branch_create) to fork) }
                    add("分享 / 导出文本" to {
                        runCatching {
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, message.content)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "分享回复"))
                        }
                    })
                    add(stringResource(R.string.ui_delete_3755f5) to onDelete)
                }
                NexoWindowListPopup(
                    show = moreMenuExpanded,
                    alignment = PopupPositionProvider.Align.TopStart,
                    onDismissRequest = { moreMenuExpanded = false },
                ) {
                    ListPopupColumn {
                        menuEntries.forEachIndexed { idx, (title, action) ->
                            DropdownImpl(
                                item = DropdownItem(text = title),
                                isSelected = false,
                                index = idx,
                                optionSize = menuEntries.size,
                                onSelectedIndexChange = {
                                    moreMenuExpanded = false
                                    action()
                                },
                            )
                        }
                    }
                }
            }
        }
        if (trailingSlot != null) {
            Spacer(Modifier.weight(1f))
            trailingSlot()
        } else if (showReplyMetrics) {
            Spacer(Modifier.weight(1f))
            AssistantReplyMetricsBadge(message = message)
        }
    }
}
