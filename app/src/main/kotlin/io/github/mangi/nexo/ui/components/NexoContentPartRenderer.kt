package io.github.mangi.nexo.ui.components

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Share
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalPart
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactId
import io.github.zhh_lgtm.nexo.kernel.api.AudioPart
import io.github.zhh_lgtm.nexo.kernel.api.CodePart
import io.github.zhh_lgtm.nexo.kernel.api.ContentPart
import io.github.zhh_lgtm.nexo.kernel.api.FilePart
import io.github.zhh_lgtm.nexo.kernel.api.ImagePart
import io.github.zhh_lgtm.nexo.kernel.api.MarkdownPart
import io.github.zhh_lgtm.nexo.kernel.api.MathPart
import io.github.zhh_lgtm.nexo.kernel.api.PlanCardPart
import io.github.zhh_lgtm.nexo.kernel.api.TextPart
import io.github.zhh_lgtm.nexo.kernel.api.ToolTracePart
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import io.github.zhh_lgtm.nexo.kernel.api.VideoPart
import androidx.media3.ui.compose.PlayerSurface
import io.github.mangi.nexo.ui.markdown.MarkdownImage
import io.github.mangi.nexo.ui.markdown.MarkdownImageBlock
import io.github.mangi.nexo.ui.markdown.StaticMarkdown
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.messageBodyTextStyle
import io.github.mangi.nexo.ui.markdown.NexoCodePartContent
import io.github.mangi.nexo.data.repository.NexoArtifactAccess
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkActivity
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

/** Resolves a kernel artifact to a URI readable by the current Host. */
internal fun interface NexoArtifactUriResolver {
    fun resolve(artifactId: ArtifactId): String?
}

/**
 * One adapter for every kernel ContentPart. Chat, meetings and remote Hosts can share this
 * renderer while retaining their own surrounding layout and action policy.
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun NexoContentPartRenderer(
    part: ContentPart,
    resolveArtifact: NexoArtifactUriResolver,
    onOpenFile: (ArtifactId) -> Unit = {},
    onOpenToolTrace: ((String) -> Unit)? = null,
    onOpenPlan: ((String) -> Unit)? = null,
    onUserInput: (requestId: String, answer: String) -> Unit = { _, _ -> },
    onApproval: (approvalId: String, approved: Boolean) -> Unit = { _, _ -> },
    onOpenImage: ((String, String) -> Unit)? = null,
    actionsEnabled: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val artifactId = when (part) { is ImagePart -> part.artifactId; is AudioPart -> part.artifactId; is VideoPart -> part.artifactId; is FilePart -> part.artifactId; else -> null }
    val providedUri = artifactId?.let(resolveArtifact::resolve)
    val resolution = if (artifactId != null) {
        val resolved by produceState(true to providedUri, artifactId, providedUri) {
            value = false to (providedUri ?: withContext(Dispatchers.IO) { NexoArtifactAccess(context).readableUri(artifactId.value) })
        }
        resolved
    } else false to null
    val renderUri = providedUri ?: resolution.second
    when (part) {
        is TextPart -> NexoPartText(part.text, markdown = false, modifier = modifier)
        is MarkdownPart -> NexoPartText(part.markdown, markdown = true, modifier = modifier)
        is MathPart -> NexoPartText("$$\n${part.latex}\n$$", markdown = true, modifier = modifier)
        is CodePart -> {
            val language = part.language?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_+.-]{1,32}")) }.orEmpty()
            NexoCodePartContent(part.code, language.takeIf(String::isNotBlank), modifier)
        }
        is ImagePart -> {
            val uri = renderUri
            if (uri != null) NexoAttachmentContent(rememberArtifactSource(uri, part.artifactId.value, part.mimeType, "图片 ${part.artifactId.value}"), modifier,
                onOpenImage = onOpenImage?.let { handler -> { handler(uri, "图片 ${part.artifactId.value}") } })
            else NexoArtifactUnavailable("图片", modifier, resolution.first)
        }
        is AudioPart -> {
            val uri = renderUri
            if (uri != null) NexoAudioBlock(uri, part.artifactId.value, part.mimeType, part.durationMs, modifier)
            else NexoArtifactUnavailable("音频", modifier, resolution.first)
        }
        is VideoPart -> {
            val uri = renderUri
            if (uri != null) NexoVideoBlock(uri, part.artifactId.value, part.mimeType, part.durationMs, part.width, part.height, modifier)
            else NexoArtifactUnavailable("视频", modifier, resolution.first)
        }
        is FilePart -> NexoFilePartBlock(part, NexoArtifactUriResolver { id -> if (id == artifactId) renderUri else resolveArtifact.resolve(id) }, onOpenFile, onOpenImage, modifier)
        is ToolTracePart -> {
            var expanded by remember(part.partId) { mutableStateOf(false) }
            Column(modifier) {
                NexoActionCard("运行轨迹", "", if (expanded) "收起" else "查看", {
                    if (onOpenToolTrace != null) onOpenToolTrace(part.itemId.value) else expanded = !expanded
                }, Modifier)
                if (expanded) NexoExecutionReferenceDetail(part.itemId.value, Modifier.padding(top = 8.dp))
            }
        }
        is PlanCardPart -> NexoPlanCardInline(part, onOpenPlan, modifier)
        is UserInputPart -> NexoUserInputBlock(part, onUserInput, modifier, actionsEnabled)
        is ApprovalPart -> NexoApprovalBlock(part, onApproval, modifier, actionsEnabled)
    }
}

private data class ArtifactMediaInfo(val kind: NexoArtifactMedia.Kind, val mime: String)

/** Old histories can contain media as FilePart. Resolve metadata without rewriting that history. */
@Composable
private fun NexoFilePartBlock(part: FilePart, resolver: NexoArtifactUriResolver, onOpenFile: (ArtifactId) -> Unit,
    onOpenImage: ((String, String) -> Unit)?, modifier: Modifier) {
    val context = LocalContext.current
    val info by produceState<ArtifactMediaInfo?>(null, part.artifactId, part.displayName) {
        value = withContext(Dispatchers.IO) {
            val access = NexoArtifactAccess(context)
            val record = access.record(part.artifactId.value)
            val header = runCatching {
                val uri = access.readableUri(part.artifactId.value)?.let(Uri::parse) ?: return@runCatching ByteArray(0)
                val input = if (uri.scheme == "file") java.io.File(requireNotNull(uri.path)).inputStream() else context.contentResolver.openInputStream(uri)
                input?.use { it.readNBytes(4096) } ?: ByteArray(0)
            }.getOrDefault(ByteArray(0))
            val mime = NexoArtifactMedia.detectedMimeType(record?.mediaType, record?.label ?: part.displayName, record?.path, header)
            ArtifactMediaInfo(NexoArtifactMedia.kind(mime, part.displayName), mime)
        }
    }
    val type = info
    val uri = resolver.resolve(part.artifactId)
    when {
        type?.kind == NexoArtifactMedia.Kind.HTML -> Column(modifier) {
            NexoWebArtifactBlock(part.artifactId.value, part.displayName, Modifier)
            if (uri != null) NexoFileCard(rememberArtifactSource(uri, part.artifactId.value, type.mime, part.displayName))
        }
        type != null && uri != null -> NexoAttachmentContent(rememberArtifactSource(uri, part.artifactId.value, type.mime, part.displayName), modifier,
            onOpenImage = onOpenImage?.let { handler -> { handler(uri, part.displayName) } })
        type == null -> NexoArtifactUnavailable("文件", modifier, loading = true)
        else -> NexoActionCard(part.displayName, "文件暂不可读取", "打开", { onOpenFile(part.artifactId) }, modifier)
    }
}

@Composable
private fun NexoWebArtifactBlock(artifactId: String, label: String, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var opening by remember(artifactId) { mutableStateOf(false) }
    var refresh by remember(artifactId) { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val thumbnail by produceState<String?>(null, artifactId, refresh) {
        value = withContext(Dispatchers.IO) { NexoWebArtworkStore.thumbnail(context, artifactId)?.let { "${it.toURI()}?v=${it.lastModified()}" } }
    }
    val open = {
        if (!opening) scope.launch {
            opening = true
            try { NexoWebArtworkActivity.openArtifact(context, artifactId) }
            catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure; Toast.makeText(context, "作品暂不可预览：${failure.message.orEmpty()}", Toast.LENGTH_SHORT).show() }
            finally { opening = false }
        }
        Unit
    }
    NexoSurface(modifier, cornerRadius = 18.dp) {
        thumbnail?.let { MarkdownImageBlock(MarkdownImage(0, it, label), Modifier.fillMaxWidth(), open) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Normal))
                Text("交互作品", style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            NexoCompactAction(text = if (opening) "正在打开" else "预览", enabled = !opening, onClick = open)
        }
    }
}

@Composable
private fun NexoVideoBlock(
    uri: String, artifactId: String, mimeType: String, durationMs: Long?, width: Int?, height: Int?, modifier: Modifier,
) {
    NexoAttachmentContent(rememberArtifactSource(uri, artifactId, mimeType, "视频"), modifier, durationMs, width, height)
}

@Composable
private fun NexoPartText(text: String, markdown: Boolean, modifier: Modifier) {
    val richKind = remember(markdown, text) { if (markdown) classifyRichCodeBlock(null, text) else null }
    if (richKind != null) {
        ChatRichBlockCard(kind = richKind, code = text, language = null, modifier = modifier)
    } else if (markdown) {
        SelectionContainer { StaticMarkdown(content = text, tone = MarkdownTone.Answer, modifier = modifier.fillMaxWidth()) }
    } else {
        SelectionContainer { Text(
            text = text,
            style = messageBodyTextStyle(),
            color = MiuixTheme.colorScheme.onSurface,
            modifier = modifier.fillMaxWidth(),
        ) }
    }
}

@Composable
private fun NexoPlanCardInline(
    part: PlanCardPart,
    onOpenPlan: ((String) -> Unit)?,
    modifier: Modifier,
) {
    var expanded by remember(part.partId) { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val tokens = io.github.mangi.nexo.ui.app.LocalNexoThemeTokens.current
    val accent = io.github.zhh_lgtm.nexo.application.api.WorkflowMode.PLAN.accent
    val shape = remember { smoothShape(16.dp) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(tokens.surface.card, shape)
            .border(tokens.border.hairlineWidth, tokens.border.hairlineColor, shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (onOpenPlan != null) onOpenPlan(part.planId.value) else expanded = !expanded
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(smoothShape(10.dp))
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = io.github.zhh_lgtm.nexo.application.api.WorkflowMode.PLAN.semanticIcon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = accent,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("执行计划", style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                Text(
                    text = if (part.executionItemId != null) "点击${if (expanded) "收起" else "展开"}步骤与执行详情" else "计划快照 · ${part.planId.value.takeLast(8)}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.12f))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(if (expanded) "收起" else "展开", style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold), color = accent)
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = accent,
                )
            }
        }
        AnimatedVisibility(visible = expanded) {
            Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                val executionItemId = part.executionItemId
                if (executionItemId != null) NexoExecutionReferenceDetail(executionItemId.value)
                else Text("此历史计划未关联版本记录", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
            }
        }
    }
}

/** Renders a message's content parts, grouping consecutive ImageParts into an adaptive grid. */
@Composable
internal fun NexoContentPartList(
    parts: List<ContentPart>,
    resolveArtifact: NexoArtifactUriResolver,
    onOpenFile: (ArtifactId) -> Unit = {},
    onOpenImage: ((uri: String, label: String, artifactId: String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val grouped = remember(parts) {
        buildList<List<ContentPart>> {
            var currentImages = mutableListOf<ImagePart>()
            fun flushImages() {
                if (currentImages.isNotEmpty()) {
                    add(currentImages.toList())
                    currentImages = mutableListOf()
                }
            }
            parts.forEach { part ->
                if (part is ImagePart) currentImages.add(part)
                else {
                    flushImages()
                    add(listOf(part))
                }
            }
            flushImages()
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        grouped.forEach { group ->
            if (group.size >= 2 && group.all { it is ImagePart }) {
                val images = group.filterIsInstance<ImagePart>()
                val resolved by produceState<List<Triple<String, String, String>>>(emptyList(), images) {
                    value = withContext(Dispatchers.IO) {
                        val access = NexoArtifactAccess(context)
                        images.mapNotNull { img ->
                            val uri = resolveArtifact.resolve(img.artifactId) ?: access.readableUri(img.artifactId.value)
                            uri?.let { Triple(it, "图片 ${img.artifactId.value}", img.artifactId.value) }
                        }
                    }
                }
                if (resolved.isNotEmpty()) {
                    NexoImageGrid(
                        uris = resolved.map { it.first },
                        labels = resolved.map { it.second },
                        onOpenImage = { idx ->
                            resolved.getOrNull(idx)?.let { (uri, label, artId) ->
                                onOpenImage?.invoke(uri, label, artId)
                            }
                        },
                    )
                }
            } else {
                group.forEach { part ->
                    NexoContentPartRenderer(
                        part = part,
                        resolveArtifact = resolveArtifact,
                        onOpenFile = onOpenFile,
                        onOpenImage = onOpenImage?.let { handler ->
                            { uri, label ->
                                val artId = when (part) {
                                    is ImagePart -> part.artifactId.value
                                    is FilePart -> part.artifactId.value
                                    else -> ""
                                }
                                handler(uri, label, artId)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun NexoAudioBlock(uri: String, artifactId: String, mimeType: String, durationMs: Long?, modifier: Modifier) {
    NexoAttachmentContent(rememberArtifactSource(uri, artifactId, mimeType, "音频"), modifier, durationMs)
}

private fun mediaFileName(kind: String, mimeType: String, artifactId: String): String {
    val extension = when (mimeType.lowercase()) {
        "video/mp4" -> "mp4"
        "video/webm" -> "webm"
        "audio/wav", "audio/x-wav" -> "wav"
        "audio/mpeg" -> "mp3"
        "audio/ogg" -> "ogg"
        "audio/mp4" -> "m4a"
        "video/x-matroska" -> "mkv"
        "video/quicktime" -> "mov"
        else -> mimeType.substringAfter('/', "bin").substringBefore('+').take(10)
    }
    val stem = artifactId.filter(Char::isLetterOrDigit).takeLast(12).ifBlank { "media" }
    return "$kind-$stem.$extension"
}

@Composable
private fun NexoUserInputBlock(
    part: UserInputPart,
    onUserInput: (String, String) -> Unit,
    modifier: Modifier,
    enabled: Boolean,
) {
    if (!enabled) {
        NexoSurface(modifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "历史提问",
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    color = MiuixTheme.colorScheme.primary,
                )
                NexoStatusPill(text = "已处理", tone = NexoStatusTone.Neutral)
            }
            Text(
                text = part.question.ifBlank { part.questions.firstOrNull()?.title.orEmpty() },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
            )
            if (part.options.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    part.options.forEach { option ->
                        TextButton(text = option, enabled = false, onClick = {})
                    }
                }
            }
        }
        return
    }
    if (part.questions.isNotEmpty()) {
        NexoSurface(modifier) {
            StructuredUserInputCard(part, onSubmit = { onUserInput(part.requestId, it) }, enabled = enabled)
        }
        return
    }
    var answer by remember(part.partId) { mutableStateOf("") }
    NexoSurface(modifier) {
        Text(part.question, style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold))
        if (part.options.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                part.options.forEach { option ->
                    TextButton(text = option, enabled = enabled, onClick = { onUserInput(part.requestId, option) })
                }
            }
        }
        if (part.allowFreeText) {
            NexoTextField(
                value = answer,
                onValueChange = { answer = it.take(4_000) },
                enabled = enabled,
                label = "输入你的回答…",
                useLabelAsPlaceholder = true,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            NexoUniformDialogButton(
                action = NexoDialogActionSpec(
                    text = "提交",
                    enabled = enabled && answer.isNotBlank(),
                    primary = true,
                    onClick = { onUserInput(part.requestId, answer.trim()) },
                ),
                modifier = Modifier.fillMaxWidth(),
                height = 42.dp,
            )
        }
    }
}

@Composable
private fun NexoApprovalBlock(
    part: ApprovalPart,
    onApproval: (String, Boolean) -> Unit,
    modifier: Modifier,
    enabled: Boolean,
) {
    NexoSurface(modifier, danger = true) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("需要确认", style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold))
            NexoStatusPill(text = if (enabled) "待审批" else "已处理", tone = if (enabled) NexoStatusTone.Warning else NexoStatusTone.Neutral)
        }
        Text(
            "请核对影响范围和副作用后再做决定。",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        if (enabled) {
            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(text = "拒绝", enabled = enabled, onClick = { onApproval(part.approvalId, false) }),
                    NexoDialogActionSpec(text = "批准", enabled = enabled, primary = true, onClick = { onApproval(part.approvalId, true) }),
                ),
                buttonHeight = 40.dp,
            )
        }
    }
}

@Composable
private fun NexoActionCard(
    title: String,
    detail: String,
    action: String,
    onClick: () -> Unit,
    modifier: Modifier,
    compactAction: Boolean = false,
) {
    NexoSurface(modifier) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MiuixTheme.textStyles.body1)
                if (detail.isNotBlank()) Text(detail, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            if (compactAction) NexoCompactAction(text = action, onClick = onClick)
            else TextButton(text = action, onClick = onClick)
        }
    }
}

@Composable
private fun NexoArtifactUnavailable(kind: String, modifier: Modifier, loading: Boolean = false) {
    NexoSurface(modifier) {
        Text(if (loading) "正在加载${kind}" else "${kind}产物尚不可读取", style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}

@Composable
private fun NexoSurface(
    modifier: Modifier,
    danger: Boolean = false,
    cornerRadius: androidx.compose.ui.unit.Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val outline = if (danger) MiuixTheme.colorScheme.error.copy(alpha = 0.55f)
    else MiuixTheme.colorScheme.outline.copy(alpha = 0.32f)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f), RoundedCornerShape(cornerRadius))
            .border(0.5.dp, outline, RoundedCornerShape(cornerRadius))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}
