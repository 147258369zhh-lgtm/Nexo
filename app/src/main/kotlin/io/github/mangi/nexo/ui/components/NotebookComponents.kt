@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.mangi.nexo.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TextFormat
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.workflow.NotebookAiSource
import io.github.mangi.nexo.agent.workflow.NotebookRepository
import io.github.mangi.nexo.agent.workflow.NotebookSummary
import io.github.mangi.nexo.agent.workflow.NotepadEntry
import io.github.mangi.nexo.agent.workflow.displayTitle
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.StaticMarkdown
import io.github.mangi.nexo.ui.voice.ComposerVoiceOrb
import java.text.DateFormat
import java.util.Date
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val NotebookHeaderHeight = 60.dp
internal val NotebookHeaderIconSize = 38.dp
internal val NotebookFilterChipHeight = 35.dp
internal val NotebookActionPillHeight = 38.dp
internal val NotebookPrimaryButtonHeight = 46.dp
internal val NotebookFloatingFabSize = 48.dp
internal val NotebookCenterVoiceOrbSize = 68.dp

/**
 * 独立记事本统一微雕纸张表面：
 * 经典与清透液晶双皮肤均走 `nexoGlassSurface` 微斜切光学渲染，兼具温润纸感与透度自定义响应。
 */
@Composable
internal fun Modifier.notebookPaper(selected: Boolean = false, radius: Int = 20): Modifier =
    nexoGlassSurface(
        cornerRadius = radius.dp,
        selected = selected,
        elevated = selected,
        shadowElevation = if (selected) 3.dp else 1.5.dp,
    )

/** 顶栏圆润光学图标按钮（38dp，带 Q 弹果冻按压）。 */
@Composable
internal fun NotebookIcon(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    accent: Color = MiuixTheme.colorScheme.primary,
    highlighted: Boolean = false,
) {
    NexoGlassIconButton(
        onClick = onClick,
        enabled = enabled,
        size = NotebookHeaderIconSize,
        accent = accent,
        selected = highlighted,
        elevated = true,
        shadowElevation = 1.dp,
        modifier = Modifier.semantics { contentDescription = label },
    ) {
        NexoSculptedIcon(
            icon = icon,
            contentDescription = label,
            size = 19.dp,
            tint = (if (highlighted) accent else MiuixTheme.colorScheme.onSurface)
                .copy(alpha = if (enabled) 1f else 0.38f),
        )
    }
}

/** 轻量胶囊次级按钮（批处理、附件动作、提取动作）。 */
@Composable
internal fun NotebookTextAction(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    destructive: Boolean = false,
    accentOverride: Color? = null,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val accent = accentOverride ?: if (destructive) StatusError else colors.primary
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = modifier
            .heightIn(min = NotebookFilterChipHeight)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.92f, label = "nb-act-$label")
            .nexoControlSurface(
                cornerRadius = 17.5.dp,
                accent = accent,
                elevated = false,
                selected = false,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        icon?.let {
            NexoSculptedIcon(icon = it, contentDescription = null, size = 15.dp, tint = accent)
        }
        Text(
            text = label,
            color = accent,
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 弹窗选项行：带图标彩砖与 Q 弹微沉反馈。 */
@Composable
internal fun NotebookOption(
    label: String,
    icon: ImageVector? = null,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val accent = if (destructive) StatusError else colors.primary
    val tint = if (destructive) StatusError else colors.onSurface
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.96f, label = "nb-opt-$label")
            .nexoControlSurface(
                cornerRadius = 15.dp,
                accent = accent,
                elevated = false,
                selected = false,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        icon?.let {
            NexoIconTile(
                icon = it,
                accentColor = accent,
                size = 30.dp,
                glyphSize = 16.dp,
            )
        }
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Medium, fontSize = 15.sp),
            color = tint,
        )
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = colors.onSurfaceVariantSummary.copy(alpha = 0.55f),
        )
    }
}

/** 标准玻璃/微雕胶囊按钮（与主行动按钮严格等高）。 */
@Composable
internal fun NotebookPill(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    height: androidx.compose.ui.unit.Dp = NotebookActionPillHeight,
) {
    val colors = MiuixTheme.colorScheme
    val accent = if (primary) colors.primary else colors.onSurfaceVariantSummary
    val contentTint = (if (primary) colors.primary else colors.onSurface).copy(alpha = if (enabled) 1f else 0.42f)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner = height / 2
    Row(
        modifier = modifier
            .heightIn(min = height)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.92f, label = "nb-pill-$label")
            .nexoControlSurface(
                cornerRadius = corner,
                accent = accent,
                elevated = true,
                selected = primary,
                pressed = pressed && enabled,
                shadowElevation = if (primary) 1.5.dp else 0.5.dp,
            )
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 15.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        NexoSculptedIcon(icon = icon, contentDescription = null, size = 16.dp, tint = contentTint)
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold),
            color = contentTint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 实心流光主行动胶囊按钮（严格与传入 height 对齐）。 */
@Composable
internal fun NotebookPrimaryAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    height: androidx.compose.ui.unit.Dp = NotebookPrimaryButtonHeight,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val interaction = remember { MutableInteractionSource() }
    val scaledCorner = (height / 2).scaledNexoCorner(tokens.cornerRadiusScale)
    val shape = remember(scaledCorner) { smoothShape(scaledCorner) }
    val fillBrush = if (enabled) {
        Brush.verticalGradient(listOf(colors.primary.copy(alpha = 0.96f), colors.primary))
    } else {
        Brush.verticalGradient(listOf(colors.primary.copy(alpha = 0.38f), colors.primary.copy(alpha = 0.34f)))
    }
    Row(
        modifier = modifier
            .heightIn(min = height)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.91f, label = "nb-primary-$label")
            .then(
                if (enabled && tokens.surfaceShadowEnabled) {
                    Modifier.shadow(
                        elevation = 4.dp,
                        shape = shape,
                        ambientColor = colors.primary.copy(alpha = 0.22f),
                        spotColor = colors.primary.copy(alpha = 0.28f),
                    )
                } else {
                    Modifier
                },
            )
            .clip(shape)
            .background(fillBrush)
            .border(
                width = 0.75.dp,
                color = Color.White.copy(alpha = if (enabled) 0.38f else 0.14f),
                shape = shape,
            )
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = colors.onPrimary.copy(alpha = if (enabled) 1f else 0.72f))
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onPrimary.copy(alpha = if (enabled) 1f else 0.72f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 底部右侧手动新建笔记副按钮（48dp x 48dp）。 */
@Composable
internal fun NotebookComposeButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = modifier
            .size(NotebookFloatingFabSize)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.86f, label = "nb-compose-fab")
            .nexoControlSurface(
                cornerRadius = NotebookFloatingFabSize / 2,
                accent = colors.primary,
                elevated = true,
                selected = false,
                pressed = pressed,
                shadowElevation = 4.dp,
            )
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "手动新建笔记" },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Rounded.EditNote, "手动新建笔记", Modifier.size(23.dp), tint = colors.primary)
    }
}

/** 底部正中透明流体语音速记浮球（去除厚重实底与外框，仅保留轻盈星尘微晕与高亮麦克风核心）。 */
@Composable
internal fun NotebookRecordButton(active: Boolean, level: () -> Float, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = if (active) "返回录音" else "录音记笔记"
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val accent = if (active) Color(0xFF10B981) else colors.primary
    val iconTint = when {
        active -> if (dark) Color(0xFF6EE7B7) else Color(0xFF059669)
        dark -> Color(0xFFE0F2FE)
        else -> colors.primary
    }
    Box(
        modifier = modifier
            .size(NotebookCenterVoiceOrbSize + 6.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.88f, label = "nb-record-fab")
            .drawBehind {
                val r = size.minDimension * 0.46f
                // 极轻柔的径向雾光，无硬边无底色块
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accent.copy(alpha = if (active) 0.24f else if (dark) 0.16f else 0.11f),
                            accent.copy(alpha = if (active) 0.08f else 0.03f),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = size.minDimension * 0.50f,
                    ),
                    radius = size.minDimension * 0.50f,
                    center = center,
                )
                // 极细通透光环，勾勒悬浮球体轮廓却完全透明无底色
                drawCircle(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color.White.copy(alpha = if (dark) 0.42f else 0.68f),
                            accent.copy(alpha = if (active) 0.58f else if (pressed) 0.46f else 0.30f),
                            Color.White.copy(alpha = if (dark) 0.14f else 0.26f),
                        ),
                    ),
                    radius = r,
                    center = center,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = if (active) 1.5.dp.toPx() else 1.1.dp.toPx()),
                )
            }
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                role = Role.Button,
                onClickLabel = label,
                onClick = onClick,
            )
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        ComposerVoiceOrb(
            active = active,
            level = level,
            emphasis = { if (pressed) 0.72f else if (active) 0.90f else 0.38f },
            modifier = Modifier.size(NotebookCenterVoiceOrbSize),
        )
        Icon(
            imageVector = ConversationActionIcons.StudioMic,
            contentDescription = null,
            modifier = Modifier.size(26.dp),
            tint = iconTint,
        )
    }
}

/**
 * 底部居中悬浮语音主控底座：
 * 顶栏右上角已提供 AI 提取按钮，底部将 68dp 放大版语音速记光球严格居中置于屏幕中轴线，右侧辅以 48dp 手动新建按钮。
 */
@Composable
internal fun NotebookFloatingActionDock(
    recordingActive: Boolean,
    level: () -> Float,
    onRecord: () -> Unit,
    onCompose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .width(232.dp),
        contentAlignment = Alignment.Center,
    ) {
        NotebookRecordButton(
            active = recordingActive,
            level = level,
            onClick = onRecord,
            modifier = Modifier.align(Alignment.Center),
        )

        NotebookComposeButton(
            onClick = onCompose,
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}

/** 文件夹筛选胶囊（带彩色指示圆点与 Q 弹按压）。 */
@Composable
internal fun NotebookFilter(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val textColor by animateColorAsState(
        targetValue = if (selected) colors.primary else colors.onSurfaceVariantSummary,
        animationSpec = tween(160),
        label = "nb-filter-color",
    )
    Row(
        modifier = Modifier
            .heightIn(min = NotebookFilterChipHeight)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.91f, label = "nb-filter-$label")
            .nexoControlSurface(
                cornerRadius = 17.5.dp,
                accent = colors.primary,
                elevated = selected,
                selected = selected,
                pressed = pressed,
                shadowElevation = if (selected) 1.dp else 0.dp,
            )
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (selected) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(colors.primary),
            )
        }
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 内凹聚焦高光搜索舱。 */
@Composable
internal fun NotebookSearch(query: String, onChange: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val focusInteraction = remember { MutableInteractionSource() }
    val focused by focusInteraction.collectIsFocusedAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .nexoFieldSurface(cornerRadius = 22.dp, focused = focused)
            .heightIn(min = 44.dp)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (focused) colors.primary else colors.onSurfaceVariantSummary,
        )
        BasicTextField(
            value = query,
            onValueChange = onChange,
            singleLine = true,
            interactionSource = focusInteraction,
            modifier = Modifier
                .weight(1f)
                .semantics { contentDescription = "搜索笔记" },
            textStyle = MiuixTheme.textStyles.body2.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            decorationBox = { inner ->
                Box {
                    if (query.isBlank()) {
                        Text(
                            text = "搜索笔记、语音转写、待办或灵感…",
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            },
        )
        AnimatedVisibility(
            visible = query.isNotEmpty(),
            enter = fadeIn(tween(120)) + scaleIn(NexoMotion.jellyBounceSpring(), initialScale = 0.6f),
            exit = fadeOut(tween(90)) + scaleOut(tween(90), targetScale = 0.6f),
        ) {
            val clearInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .nexoPressScale(clearInteraction, enabled = true, pressedScale = 0.85f, label = "nb-search-clear")
                    .clip(CircleShape)
                    .background(colors.onSurface.copy(alpha = 0.09f))
                    .clickable(
                        interactionSource = clearInteraction,
                        indication = nexoRippleIndication(),
                        role = Role.Button,
                        onClickLabel = "清空搜索",
                    ) { onChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, "清空搜索", Modifier.size(14.dp), tint = colors.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
internal fun NotebookEmptyState(query: String, folder: String, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier
            .padding(horizontal = 28.dp, vertical = 24.dp)
            .notebookPaper(radius = 24)
            .padding(horizontal = 26.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        NexoIconTile(
            icon = if (folder == "trash") Icons.Rounded.DeleteOutline else Icons.Rounded.EditNote,
            tone = if (folder == "trash") NexoIconTone.RISK else NexoIconTone.MODEL,
            accentColor = if (folder == "trash") StatusError else colors.primary,
            size = 56.dp,
            glyphSize = 28.dp,
        )
        Text(
            text = when {
                query.isNotBlank() -> "没有找到匹配的记录"
                folder == "trash" -> "最近删除为空"
                else -> "独立灵感与信息中枢"
            },
            style = MiuixTheme.textStyles.title4.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurface,
        )
        if (query.isBlank() && folder != "trash") {
            Text(
                text = "随时存入文字、语音、图片与待办；\n点按下方「AI 提取」即可沉淀为长期记忆、定时任务或提醒。",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
                textAlign = TextAlign.Center,
                lineHeight = 19.sp,
            )
        }
    }
}

private val LegacyRecordingTitle = Regex("^\\d{1,2} 月 \\d{1,2} 日 .*的语音记录$")

/** 全新重绘的灵感纸张卡片：置顶微章 + 语音播放胶囊 + 画框缩略图 + Q 弹触感。 */
@Composable
internal fun NotebookCard(
    note: NotebookSummary,
    uniformHeight: Boolean,
    selected: Boolean,
    repository: NotebookRepository,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    allowPlayback: Boolean,
    playing: String?,
    onPlay: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val preview = note.preview
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != "〔附件〕" }
        .joinToString("\n")
    val first = preview.lineSequence().firstOrNull().orEmpty()
    val explicitTitle = note.title
        .takeUnless { note.recording != null && (it == "语音笔记" || LegacyRecordingTitle.matches(it)) }
        .orEmpty()
    val title = explicitTitle.ifBlank { first.take(72) }
        .ifBlank { if (note.recording != null) "语音速记" else "图文记录" }
    val excerpt = if (explicitTitle.isBlank() && first.isNotBlank()) {
        preview.removePrefix(title).trimStart()
    } else {
        preview
    }
    val muted = colors.onSurfaceVariantSummary

    val cardSize = if (uniformHeight) {
        Modifier.height(92.dp + with(LocalDensity.current) { 120.sp.toDp() })
    } else Modifier
    Column(
        Modifier
            .fillMaxWidth()
            .then(cardSize)
            .nexoTactileBounce(pressedScale = 0.968f, label = "nb-card-${note.id}")
            .notebookPaper(selected = selected, radius = 20)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(if (uniformHeight) 6.dp else 9.dp),
    ) {
        if (note.pinned || selected) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (note.pinned) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFFF59E0B).copy(alpha = 0.14f))
                            .padding(horizontal = 7.dp, vertical = 2.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PushPin,
                            contentDescription = "已置顶",
                            modifier = Modifier.size(11.dp),
                            tint = Color(0xFFF59E0B),
                        )
                        Text(
                            text = "置顶",
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                            color = Color(0xFFD97706),
                        )
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = "已选择",
                        modifier = Modifier.size(18.dp),
                        tint = colors.primary,
                    )
                }
            }
        }

        Text(
            text = title,
            style = MiuixTheme.textStyles.body1.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.5.sp,
                lineHeight = 21.sp,
            ),
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        if (uniformHeight || excerpt.isNotBlank() || note.thumbnail != null) {
            Column(
                modifier = if (uniformHeight) Modifier.weight(1f) else Modifier,
                verticalArrangement = Arrangement.spacedBy(if (uniformHeight) 4.dp else 9.dp),
            ) {
                if (excerpt.isNotBlank()) {
                    Text(
                        text = excerpt,
                        modifier = if (uniformHeight && note.thumbnail != null) Modifier.weight(1f, fill = false) else Modifier,
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp, lineHeight = 18.5.sp),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        color = muted,
                    )
                }
                note.thumbnail?.let { thumb ->
                    NotebookThumbnail(
                        repository = repository,
                        name = thumb,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (uniformHeight) Modifier.weight(1.5f) else Modifier.height(96.dp))
                            .clip(smoothShape(13.dp))
                            .border(0.5.dp, Color.White.copy(alpha = 0.28f), smoothShape(13.dp)),
                    )
                }
            }
        }

        note.recording?.let { audio ->
            val isPlaying = playing == audio
            val playLabel = if (isPlaying) "停止语音笔记" else "播放语音笔记"
            if (allowPlayback) {
                val playInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .nexoPressScale(playInteraction, enabled = true, pressedScale = 0.94f, label = "nb-card-play")
                        .nexoControlSurface(
                            cornerRadius = 12.dp,
                            accent = if (isPlaying) Color(0xFF10B981) else colors.primary,
                            selected = isPlaying,
                            elevated = false,
                            shadowElevation = 0.dp,
                        )
                        .clickable(
                            interactionSource = playInteraction,
                            indication = nexoRippleIndication(),
                            role = Role.Button,
                            onClickLabel = playLabel,
                        ) { onPlay(audio) }
                        .semantics { contentDescription = playLabel }
                        .padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (isPlaying) Color(0xFF10B981) else colors.primary,
                    )
                    Text(
                        text = if (isPlaying) "正在播放语音…" else "播放语音速记",
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                        color = if (isPlaying) Color(0xFF10B981) else colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = notebookCardDate(note.updatedAt),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                color = muted.copy(alpha = 0.85f),
            )
            if (note.recording != null && !allowPlayback) {
                Icon(Icons.Rounded.Mic, null, Modifier.size(13.dp), tint = muted)
            }
            val extraCount = note.attachmentCount - (if (note.recording != null) 1 else 0)
            if (extraCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(Icons.Rounded.AttachFile, "有附件", Modifier.size(13.dp), tint = muted)
                    Text(
                        text = extraCount.toString(),
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                        color = muted,
                    )
                }
            }
        }
    }
}

private fun notebookCardDate(time: Long): String {
    val day = java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    val today = java.time.LocalDate.now()
    return when (day) {
        today -> DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(time))
        today.minusDays(1) -> "昨天"
        else -> DateFormat.getDateInstance(DateFormat.SHORT).format(Date(time))
    }
}

/** 沉浸式杂志感笔记编辑器 + 一键「AI 提取记忆 / 任务 / 提醒」入口。 */
@Composable
internal fun NotebookEditor(
    entry: NotepadEntry,
    model: NotebookEditorState,
    preview: Boolean,
    folder: String,
    onOpenAttachment: (String) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    playing: String?,
    audioBusy: Boolean,
    onTranscribe: (String) -> Unit,
    modifier: Modifier,
    onOpenNote: (String) -> Unit = {},
    onExtractCurrentNote: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    val scroll = key(entry.id) { rememberScrollState() }
    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(scroll)
            .padding(horizontal = 22.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .nexoControlSurface(cornerRadius = 11.dp, elevated = false, shadowElevation = 0.dp)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Rounded.FolderOpen, null, Modifier.size(13.dp), tint = colors.primary)
                Text(
                    text = folder,
                    style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                    color = colors.onSurface,
                )
            }
            Text(
                text = notebookDate(entry.updatedAt),
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (onExtractCurrentNote != null && (entry.text.isNotBlank() || entry.transcripts.isNotEmpty())) {
                NotebookTextAction(
                    label = "AI 提取",
                    icon = Icons.Rounded.AutoAwesome,
                    onClick = onExtractCurrentNote,
                )
            }
        }

        BasicTextField(
            value = entry.title,
            onValueChange = model::changeTitle,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "笔记标题" },
            enabled = !model.closing,
            textStyle = MiuixTheme.textStyles.title2.copy(
                color = colors.onSurface,
                fontSize = 24.sp,
                lineHeight = 31.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            cursorBrush = SolidColor(colors.primary),
            decorationBox = { inner ->
                Box {
                    if (entry.title.isBlank()) {
                        Text(
                            text = "无标题记录",
                            style = MiuixTheme.textStyles.title2.copy(fontSize = 24.sp, fontWeight = FontWeight.Medium),
                            color = colors.onSurfaceVariantSummary.copy(alpha = 0.52f),
                        )
                    }
                    inner()
                }
            },
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.6.dp)
                .background(colors.dividerLine.copy(alpha = 0.45f)),
        )

        if (preview) {
            val content = entry.text
                .replace(Regex("!?\\[[^]]*]\\(notepad:[^)]+\\)"), "")
                .replace(Regex("(?m)^- \\[[^]\\n]+]\\(notepad-note:[^)]+\\)\\n?"), "")
            if (entry.source == "notebook-ai") {
                Text(content, style = MiuixTheme.textStyles.body1.copy(lineHeight = 26.sp))
            } else {
                StaticMarkdown(content, MarkdownTone.Answer)
            }
            val tasks = Regex("(?m)^- \\[([ xX])] (.*)$").findAll(entry.text).toList()
            if (tasks.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .notebookPaper(radius = 16)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tasks.forEach { task ->
                        val checked = task.groupValues[1] != " "
                        val taskInteraction = remember { MutableInteractionSource() }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .nexoPressScale(taskInteraction, enabled = true, pressedScale = 0.97f, label = "nb-todo")
                                .clip(smoothShape(10.dp))
                                .clickable(interactionSource = taskInteraction, indication = nexoRippleIndication()) {
                                    val at = task.range.first + 3
                                    model.change(
                                        entry.copy(
                                            text = entry.text.replaceRange(at, at + 1, if (checked) " " else "x"),
                                        ),
                                    )
                                }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                                contentDescription = null,
                                tint = if (checked) Color(0xFF10B981) else colors.primary,
                            )
                            Text(
                                text = task.groupValues[2],
                                modifier = Modifier.padding(start = 10.dp),
                                style = MiuixTheme.textStyles.body2.copy(
                                    textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
                                ),
                                color = if (checked) colors.onSurfaceVariantSummary else colors.onSurface,
                            )
                        }
                    }
                }
            }
        } else {
            BasicTextField(
                value = model.body,
                onValueChange = model::changeBody,
                enabled = !model.closing,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = if (entry.attachments.isEmpty()) 260.dp else 80.dp)
                    .semantics { contentDescription = "笔记正文" },
                visualTransformation = NotebookTextStyle,
                textStyle = MiuixTheme.textStyles.body1.copy(
                    color = colors.onSurface,
                    fontSize = 16.sp,
                    lineHeight = 27.sp,
                ),
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { inner ->
                    Box {
                        if (entry.text.isEmpty()) {
                            Text(
                                text = "记录想法、个人偏好、项目要点或日程安排…\n写完可随时点击右上「AI 提取」存入记忆、创建定时任务或提醒",
                                style = MiuixTheme.textStyles.body2.copy(lineHeight = 22.sp),
                                color = colors.onSurfaceVariantSummary.copy(alpha = 0.65f),
                            )
                        }
                        inner()
                    }
                },
            )
        }

        val organized by remember(entry.id, entry.revision) {
            model.repository.autoResult(entry.id, entry.revision)
        }.collectAsStateWithLifecycle(initialValue = null)
        organized?.let { NotebookAutoResultCard(it) }

        notebookSourceLinks(entry.text).forEach { source ->
            NotebookTextAction("来源记录 · ${source.title}", icon = Icons.AutoMirrored.Rounded.OpenInNew) {
                onOpenNote(source.id)
            }
        }

        entry.attachments.forEachIndexed { index, name ->
            val isAudio = name.endsWith(".wav")
            val isImage = name.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif")
            Column(
                Modifier
                    .fillMaxWidth()
                    .notebookPaper(radius = 18)
                    .padding(13.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (isImage) {
                    NotebookThumbnail(
                        repository = model.repository,
                        name = name,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(210.dp)
                            .clip(smoothShape(13.dp))
                            .clickable { onOpenAttachment(name) },
                        maxEdge = 768,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    NexoIconTile(
                        icon = if (isAudio) Icons.Rounded.GraphicEq else if (isImage) Icons.Rounded.Image else Icons.Rounded.AttachFile,
                        tone = if (isAudio) NexoIconTone.SYSTEM else NexoIconTone.MODEL,
                        size = 32.dp,
                        glyphSize = 17.dp,
                    )
                    Text(
                        text = if (isAudio) "高保真原始录音" else if (isImage) "图片附件 ${index + 1}" else "${name.substringAfterLast('.').uppercase()} 附件",
                        style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.weight(1f),
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NotebookTextAction(
                        label = if (playing == name) "停止播放" else if (isAudio) "播放录音" else "打开附件",
                        icon = if (playing == name) Icons.Rounded.Stop else if (isAudio) Icons.Rounded.PlayArrow else Icons.AutoMirrored.Rounded.OpenInNew,
                    ) { onOpenAttachment(name) }
                    if (isAudio) {
                        NotebookTextAction(
                            label = if (audioBusy) "正在转写…" else "AI 转文字",
                            icon = Icons.Rounded.AutoAwesome,
                        ) { if (!audioBusy) onTranscribe(name) }
                    }
                    NotebookTextAction(
                        label = "移除",
                        icon = Icons.Rounded.DeleteOutline,
                        destructive = true,
                    ) { onRemoveAttachment(name) }
                }
                entry.transcripts[name]?.let { transcript ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .nexoFieldSurface(cornerRadius = 12.dp)
                            .padding(10.dp),
                    ) {
                        Text(transcript, style = MiuixTheme.textStyles.body2, color = colors.onSurface)
                    }
                }
            }
        }
        Spacer(Modifier.height(36.dp))
    }
}

/** 底部编辑悬浮五合一光学工具坞。 */
@Composable
internal fun NotebookEditorToolbar(
    onFormat: () -> Unit,
    onTodo: () -> Unit,
    onImage: () -> Unit,
    onCamera: () -> Unit,
    onAttachment: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .nexoGlassSurface(cornerRadius = 24.dp, elevated = true, shadowElevation = 4.dp)
                .padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(
                Triple("格式", Icons.Rounded.TextFormat, onFormat),
                Triple("待办", Icons.Rounded.Checklist, onTodo),
                Triple("图片", Icons.Rounded.Image, onImage),
                Triple("拍照", Icons.Rounded.PhotoCamera, onCamera),
                Triple("附件", Icons.Rounded.AttachFile, onAttachment),
            ).forEach { (label, icon, callback) ->
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .nexoPressScale(interaction, enabled = true, pressedScale = 0.89f, label = "nb-tb-$label")
                        .nexoEmbeddedIconSurface(cornerRadius = 16.dp, pressed = pressed).clip(smoothShape(16.dp))
                        .clickable(interactionSource = interaction, indication = nexoRippleIndication(), role = Role.Button, onClick = callback)
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurface)
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}
