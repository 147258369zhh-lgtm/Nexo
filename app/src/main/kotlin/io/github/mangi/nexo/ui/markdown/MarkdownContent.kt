@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package io.github.mangi.nexo.ui.markdown

import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Feedback
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Report
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.data.repository.ToolBoundaryPreferencesStore
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkActivity
import io.github.mangi.nexo.ui.components.ChatRichBlockCard
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.classifyRichCodeBlock
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkStore
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.unit.dp

/**
 * 绘制一份已解析的 [MarkdownDocument]。
 *
 * 每个块以源码偏移作为组合 key；未变化的块是同一个实例，组合期直接跳过。传入
 * [reveal] 时文本块接入逐字显现：排版仍然一次完成，帧间推进只让绘制失效。
 */
@Composable
internal fun MarkdownContent(
    document: MarkdownDocument,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    reveal: SmoothTextRevealCoordinator? = null,
    isStreaming: Boolean = false,
    footnoteNavigation: FootnoteNavigation? = null,
) {
    val context = LocalContext.current
    val fallbackUriHandler = LocalUriHandler.current
    val uriHandler = remember(context, fallbackUriHandler) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val trimmed = uri.trim()
                if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                    if (ToolBoundaryPreferencesStore.linkOpenMode(context) == ToolBoundaryPreferencesStore.LinkOpenMode.EXTERNAL) {
                        fallbackUriHandler.openUri(trimmed)
                    } else runCatching {
                        context.startActivity(
                            io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity.createIntent(context, trimmed),
                        )
                    }.onFailure { fallbackUriHandler.openUri(trimmed) }
                } else {
                    fallbackUriHandler.openUri(trimmed)
                }
            }
        }
    }
    val scope = remember(style, reveal, isStreaming) { MarkdownRenderScope(style, reveal, isStreaming) }
    val navigation = footnoteNavigation ?: remember(document) { FootnoteNavigation() }
    CompositionLocalProvider(
        LocalFootnoteNavigation provides navigation,
        LocalUriHandler provides uriHandler,
    ) {
        MarkdownBlockColumn(blocks = document.blocks, scope = scope, compact = false, modifier = modifier)
    }
}

@Immutable
internal class MarkdownRenderScope(
    val style: MarkdownStyle,
    val reveal: SmoothTextRevealCoordinator?,
    val isStreaming: Boolean = false,
) {
    fun muted() = MarkdownRenderScope(style.muted(), reveal, isStreaming)
}

/** 嵌套列表的层级只影响 marker 字形，用 CompositionLocal 传递，块组件不必逐层转发。 */
private val LocalListDepth = compositionLocalOf { 0 }

@Composable
internal fun MarkdownBlockColumn(
    blocks: List<MarkdownBlock>,
    scope: MarkdownRenderScope,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    Column(modifier) {
        blocks.forEachIndexed { index, block ->
            key(block.offset) {
                val previous = blocks.getOrNull(index - 1)
                val gap = if (compact) {
                    markdownCompactGap(previous, scope.style.tone)
                } else {
                    markdownBlockGap(previous, block, scope.style.tone)
                }
                if (gap.value > 0f) Spacer(Modifier.height(with(density) { (gap * (scope.style.paragraphGapScale * if (block is MarkdownHeading) scope.style.headingGapScale else 1f)).toDp() }))
                MarkdownBlockView(block, scope)
            }
        }
    }
}

@Composable
private fun MarkdownBlockView(block: MarkdownBlock, scope: MarkdownRenderScope) {
    when (block) {
        is MarkdownFlow -> MarkdownBlockColumn(block.blocks, scope, compact = true)
        is MarkdownDetails -> MarkdownDetailsBlock(block, scope)
        is MarkdownMergedTable -> MarkdownMergedTableBlock(block, scope.style)
        is MarkdownParagraph -> MarkdownText(block, scope.style.body, scope)
        is MarkdownHeading -> MarkdownText(
            block = block,
            style = scope.style.heading(block.level),
            scope = scope,
            modifier = Modifier.semantics { heading() },
        )
        is MarkdownCode -> MarkdownCodeBlock(block, scope)
        is MarkdownMath -> MarkdownMathBlock(block, scope)
        is MarkdownImage -> MarkdownImageBlock(block)
        is MarkdownFootnote -> MarkdownFootnoteBlock(block, scope)
        is MarkdownQuote -> MarkdownQuoteBlock(block, scope)
        is MarkdownAlert -> MarkdownAlertBlock(block, scope)
        is MarkdownList -> MarkdownListBlock(block, scope)
        is MarkdownTable -> MarkdownTableBlock(block, scope)
        is MarkdownTableCell -> MarkdownText(block, scope.style.table, scope)
        is MarkdownRule -> Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .height(0.5.dp)
                .background(scope.style.dividerColor),
        )
    }
}

@Composable
private fun MarkdownMathBlock(block: MarkdownMath, scope: MarkdownRenderScope) {
    val layout = rememberMathLayout(block.latex, display = true)
    val density = LocalDensity.current
    val rawAppearance = LocalAppearanceSettings.current
    val bubbleAlpha = remember(rawAppearance) { rawAppearance.normalized().chatBubbleOpacity }
    val body = scope.style.body
    val ink = body.color.takeIf { it != Color.Unspecified } ?: MiuixTheme.colorScheme.onSurface
    val shape = remember { smoothShape(12.dp) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scope.style.codeBackground.copy(alpha = (0.72f * bubbleAlpha).coerceIn(0.28f, 0.96f)))
            .border(0.5.dp, scope.style.dividerColor.copy(alpha = 0.42f), shape)
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 30.dp)
                .horizontalScroll(rememberScrollState()),
            contentAlignment = Alignment.Center,
        ) {
            val revealKey = remember(block.offset) { RevealBlockKey(block.offset) }
            val raw = remember(block.rawSource) { block.rawSource.replace('\r', ' ').replace('\n', ' ') }
            if (layout == null || raw.isBlank()) {
                val formattedFallback = remember(block.latex, block.rawSource) {
                    val unicode = LatexToUnicodeFormatter.format(block.latex)
                    AnnotatedString(unicode.ifBlank { block.rawSource })
                }
                RenderMarkdownText(formattedFallback, body, Modifier.padding(4.dp), false, revealKey, scope.reveal)
            } else {
                val pixels = with(density) { body.fontSize.toPx().coerceIn(8f, 96f) }
                val width = ceil(layout.width * pixels).toFloat().coerceAtLeast(1f)
                val height = ceil((layout.height + layout.depth) * pixels).toFloat() + 2f
                val text = remember(raw) { AnnotatedString.Builder().apply { appendInlineContent("block-formula", raw) }.toAnnotatedString() }
                val content = remember(layout, pixels, ink, width, height, density) {
                    mapOf("block-formula" to InlineTextContent(
                        Placeholder(with(density) { width.toSp() }, with(density) { height.toSp() }, PlaceholderVerticalAlign.AboveBaseline),
                    ) { NativeMathCanvas(layout, pixels, ink, Modifier.fillMaxSize()) })
                }
                val compactBody = remember(body) { body.copy(fontSize = 1.sp, lineHeight = 1.sp) }
                RenderMarkdownText(text, compactBody, Modifier, false, revealKey, scope.reveal, content)
            }
        }
        Box(Modifier.align(Alignment.TopEnd)) {
            CopyButton(block.rawSource, scope.style.secondaryColor.copy(alpha = 0.72f))
        }
    }
}

@Composable
private fun MarkdownFootnoteBlock(block: MarkdownFootnote, scope: MarkdownRenderScope) {
    val navigation = LocalFootnoteNavigation.current
    val requester = remember(block.label) { BringIntoViewRequester() }
    val actions = rememberCoroutineScope()
    DisposableEffect(navigation, block.label, requester) {
        navigation.definitions[block.label] = requester
        onDispose { if (navigation.definitions[block.label] === requester) navigation.definitions.remove(block.label) }
    }
    Row(Modifier.fillMaxWidth().bringIntoViewRequester(requester).padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
        Text("[${block.label}]", style = scope.style.body.copy(fontWeight = FontWeight.SemiBold), color = scope.style.markerColor, modifier = Modifier.width(42.dp))
        MarkdownText(block, scope.style.body.copy(fontSize = scope.style.body.fontSize * .92f), scope, Modifier.weight(1f))
        TextButton(text = "↩", onClick = {
            if (navigation.onReturn != null) navigation.onReturn.invoke(block.label)
            else actions.launch { navigation.references[block.label]?.bringIntoView() }
        })
    }
}

@Composable
internal fun MarkdownText(
    block: MarkdownTextBlock,
    style: TextStyle,
    scope: MarkdownRenderScope,
    modifier: Modifier = Modifier,
    softWrap: Boolean = true,
    inTableCell: Boolean = false,
) {
    // 绝大多数段落不含脚注：直接复用原 AnnotatedString，省去每段的 Builder 拷贝、BringIntoViewRequester 与协程作用域。
    val hasFootnotes = remember(block.text) {
        block.text.hasStringAnnotations("NEXO_FOOTNOTE", 0, block.text.length)
    }
    val annotated: AnnotatedString
    val targetModifier: Modifier
    if (hasFootnotes) {
        val navigation = LocalFootnoteNavigation.current
        val requester = remember(block.offset) { BringIntoViewRequester() }
        val actions = rememberCoroutineScope()
        annotated = remember(block.text, navigation, requester, scope.style.markerColor) {
            val result = AnnotatedString.Builder(block.text)
            block.text.getStringAnnotations("NEXO_FOOTNOTE", 0, block.text.length).forEach { reference ->
                result.addLink(LinkAnnotation.Clickable("footnote:${reference.item}", TextLinkStyles(SpanStyle(color = scope.style.markerColor)),
                    linkInteractionListener = {
                        if (navigation.onFollow != null) {
                            navigation.onFollow.invoke(reference.item) {
                                navigation.definitions[reference.item]?.bringIntoView()
                            }
                        } else {
                            navigation.references[reference.item] = requester
                            actions.launch { navigation.definitions[reference.item]?.bringIntoView() }
                        }
                    }), reference.start, reference.end)
            }
            result.toAnnotatedString()
        }
        targetModifier = modifier.bringIntoViewRequester(requester)
    } else {
        annotated = block.text
        targetModifier = modifier
    }
    val formulas = remember(annotated) {
        if (annotated.hasStringAnnotations("NEXO_LATEX", 0, annotated.length)) {
            annotated.getStringAnnotations("NEXO_LATEX", 0, annotated.length)
        } else {
            emptyList()
        }
    }
    if (formulas.isEmpty()) {
        RenderMarkdownText(annotated, style, targetModifier, softWrap, block.revealKey, scope.reveal)
        return
    }
    // Avoid BoxWithConstraints (SubcomposeLayout) here so inline LaTeX inside GFM table cells
    // never crashes Compose during maxIntrinsicWidth() table measurement!
    val density = LocalDensity.current
    val screenW = LocalConfiguration.current.screenWidthDp
    val boundedMaxDp = if (inTableCell) 232.dp else minOf((screenW - 48).coerceAtLeast(220), 400).dp
    val basePixels = with(density) { style.fontSize.toPx().coerceIn(8f, 96f) }
    val maxWidthPx = with(density) { boundedMaxDp.toPx().coerceAtLeast(1f) }
    val ink = style.color.takeIf { it != Color.Unspecified } ?: MiuixTheme.colorScheme.onSurface
    val resolvedStyle = remember(style, ink) { if (style.color == ink) style else style.copy(color = ink) }
    val lineFont = remember(basePixels) { Paint().apply { textSize = basePixels }.fontMetrics }
    val rich = AnnotatedString.Builder(annotated)
    val contents = mutableMapOf<String, InlineTextContent>()
    formulas.forEach { formula ->
        val layout = key(formula.start, formula.item) { rememberMathLayout(formula.item, display = false) }
        val id = "formula-${formula.start}"
        if (layout == null) {
            val fallbackUnicode = remember(formula.item) { LatexToUnicodeFormatter.format(formula.item) }
            if (fallbackUnicode.isNotBlank()) {
                val fbWidth = with(density) { (fallbackUnicode.length * basePixels * 0.62f).coerceIn(basePixels, maxWidthPx) }
                rich.addStringAnnotation(NATIVE_INLINE_CONTENT_TAG, id, formula.start, formula.end)
                contents[id] = InlineTextContent(
                    Placeholder(with(density) { fbWidth.toSp() }, with(density) { (basePixels * 1.32f).toSp() }, PlaceholderVerticalAlign.TextCenter),
                ) {
                    Text(text = fallbackUnicode, style = resolvedStyle, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
            return@forEach
        }
        // Keep the original source and all annotation offsets stable when async layout finishes.
        val left = if (annotated.text.getOrNull(formula.start - 1)?.let { Character.isIdeographic(it.code) } == true) basePixels * .12f else 0f
        val right = if (annotated.text.getOrNull(formula.end)?.let { Character.isIdeographic(it.code) } == true) basePixels * .12f else 0f
        val fitWidth = (maxWidthPx - left - right - 1f).coerceAtLeast(1f)
        val pixels = minOf(basePixels, (fitWidth / layout.width.coerceAtLeast(0.1)).toFloat()).coerceAtLeast(basePixels * 0.8f)
        val drawWidth = ceil(layout.width * pixels + left + right).toFloat().coerceAtLeast(1f)
        val boxWidth = minOf(drawWidth, maxWidthPx)
        val baseline = inlineMathBaseline(layout.height, layout.depth, pixels, lineFont.ascent, lineFont.descent)
        val height = baseline.boxHeightPx
        rich.addStringAnnotation(NATIVE_INLINE_CONTENT_TAG, id, formula.start, formula.end)
        val spanInk = annotated.spanStyles.lastOrNull {
            it.start <= formula.start && it.end >= formula.end && it.item.color != Color.Unspecified
        }?.item?.color ?: ink
        contents[id] = InlineTextContent(
            Placeholder(with(density) { boxWidth.toSp() }, with(density) { height.toSp() }, PlaceholderVerticalAlign.TextCenter),
        ) {
            if (drawWidth > boxWidth) {
                Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    NativeMathCanvas(layout, pixels, spanInk, Modifier.size(with(density) { drawWidth.toDp() }, with(density) { height.toDp() }), left, baseline.drawTopPx)
                }
            } else NativeMathCanvas(layout, pixels, spanInk, Modifier.fillMaxSize(), left, baseline.drawTopPx)
        }
    }
    RenderMarkdownText(rich.toAnnotatedString(), resolvedStyle, targetModifier, softWrap, block.revealKey, scope.reveal, contents)
}

// Compose uses this key for appendInlineContent. Tag an existing range so links/styles and copy
// offsets survive replacing its drawing with the formula placeholder.
private val NATIVE_INLINE_CONTENT_TAG = AnnotatedString.Builder().apply { appendInlineContent("math", "x") }
    .toAnnotatedString().getStringAnnotations(0, 1).single().tag

@Composable
private fun RenderMarkdownText(
    text: AnnotatedString,
    style: TextStyle,
    modifier: Modifier,
    softWrap: Boolean,
    key: RevealBlockKey,
    reveal: SmoothTextRevealCoordinator?,
    inline: Map<String, InlineTextContent> = emptyMap(),
) {
    if (reveal == null || text.isEmpty()) {
        if (inline.isEmpty()) Text(text = text, style = style, modifier = modifier, softWrap = softWrap)
        else BasicText(text, modifier, style = style, softWrap = softWrap, inlineContent = inline)
        return
    }
    val revealState = rememberSmoothTextRevealState(key, reveal)
    val animatedStyle = remember(style) { style.copy(textMotion = TextMotion.Animated) }
    if (inline.isEmpty()) Text(text = text, style = animatedStyle, softWrap = softWrap,
        modifier = modifier.smoothTextReveal(revealState),
        onTextLayout = { revealState.onTextLayout(text.text, it) })
    else BasicText(text, modifier.smoothTextReveal(revealState), style = animatedStyle, softWrap = softWrap,
        inlineContent = inline, onTextLayout = { revealState.onTextLayout(text.text, it) })
}

// ── 代码块 ──────────────────────────────────────────────────────────────

@Composable
private fun MarkdownCodeBlock(block: MarkdownCode, scope: MarkdownRenderScope) {
    val isLiveStreaming = scope.isStreaming || scope.reveal != null
    val richKind = remember(block.language, block.text.text, isLiveStreaming) {
        if (!isLiveStreaming) classifyRichCodeBlock(block.language, block.text.text) else null
    }
    if (richKind != null) {
        ChatRichBlockCard(kind = richKind, code = block.text.text, language = block.language)
        return
    }
    val context = LocalContext.current
    val actions = rememberCoroutineScope()
    var previewOpening by remember { mutableStateOf(false) }
    val style = scope.style
    val rawAppearance = LocalAppearanceSettings.current
    val bubbleAlpha = remember(rawAppearance) { rawAppearance.normalized().chatBubbleOpacity }
    val colors = MiuixTheme.colorScheme
    val palette = remember(style, colors) {
        CodeHighlightPalette(
            keyword = colors.primary,
            string = StatusSuccess,
            number = StatusWarning,
            comment = style.secondaryColor.copy(alpha = .78f),
            function = colors.secondary,
            type = colors.primary.copy(alpha = .82f),
        )
    }
    val sourceText = block.text.text
    val lastStreamingHighlight = remember(block.language, palette) { arrayOfNulls<AnnotatedString>(1) }
    val highlighted = if (!isLiveStreaming) {
        remember(sourceText, block.language, palette) {
            val reused = lastStreamingHighlight[0]?.takeIf { it.text == sourceText }
            if (reused != null) {
                cacheHighlightedCode(sourceText, block.language, palette, reused)
                reused
            } else {
                highlightCodeCached(sourceText, block.language, palette)
            }
        }
    } else if (sourceText.length <= 800) {
        remember(sourceText, block.language, palette) {
            highlightCode(sourceText, block.language, palette).also {
                lastStreamingHighlight[0] = it
                cacheHighlightedCode(sourceText, block.language, palette, it)
            }
        }
    } else {
        rememberAsyncStreamingHighlight(
            sourceText = sourceText,
            language = block.language,
            palette = palette,
            seed = lastStreamingHighlight[0],
            onComputed = {
                lastStreamingHighlight[0] = it
                cacheHighlightedCode(it.text, block.language, palette, it)
            },
        )
    }
    val acceptsArtworkPreview = remember(block.language, block.text.text) {
        NexoWebArtworkStore.accepts(block.language, block.text.text)
    }
    val codeShape = remember(style.codeCornerRadiusDp) { smoothShape(style.codeCornerRadiusDp.dp) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(codeShape)
            .background(style.codeBackground.copy(alpha = (0.86f * bubbleAlpha).coerceIn(0.32f, 0.96f)))
            .border(0.5.dp, style.dividerColor.copy(alpha = 0.42f), codeShape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp * style.codePaddingScale, end = 4.dp * style.codePaddingScale, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = block.language ?: stringResource(R.string.markdown_code_block),
                style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                color = style.secondaryColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (acceptsArtworkPreview) {
                NexoCompactAction(text = if (previewOpening) "正在打开" else "预览", enabled = !previewOpening, onClick = {
                    actions.launch {
                        previewOpening = true
                        try { NexoWebArtworkActivity.openSource(context, block.text.text, block.language) }
                        catch (failure: Exception) { if (failure is kotlinx.coroutines.CancellationException) throw failure; android.widget.Toast.makeText(context, "作品暂不可预览", android.widget.Toast.LENGTH_SHORT).show() }
                        finally { previewOpening = false }
                    }
                })
            }
            CopyButton(text = block.text.text, tint = style.secondaryColor)
        }
        Box(Modifier.fillMaxWidth().height(0.5.dp).background(style.dividerColor.copy(alpha = 0.25f)))
        // 代码不折行，长行横向滚动，保留缩进与对齐。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (style.codeWrap) Modifier else Modifier.horizontalScroll(rememberScrollState()))
                .padding(start = 14.dp * style.codePaddingScale, end = 14.dp * style.codePaddingScale, top = 10.dp * style.codePaddingScale, bottom = 12.dp * style.codePaddingScale),
        ) {
            HighlightedCodeText(block, highlighted, style.code, scope)
        }
    }
}

@Composable
private fun HighlightedCodeText(
    block: MarkdownCode,
    text: AnnotatedString,
    style: TextStyle,
    scope: MarkdownRenderScope,
) {
    val reveal = scope.reveal
    if (reveal == null || text.isEmpty()) {
        Text(text = text, style = style, softWrap = scope.style.codeWrap)
        return
    }
    val revealState = rememberSmoothTextRevealState(block.revealKey, reveal)
    val animatedStyle = remember(style) { style.copy(textMotion = TextMotion.Animated) }
    Text(
        text = text,
        style = animatedStyle,
        softWrap = scope.style.codeWrap,
        modifier = Modifier.smoothTextReveal(revealState),
        onTextLayout = { layout -> revealState.onTextLayout(text.text, layout) },
    )
}

@Composable
private fun rememberAsyncStreamingHighlight(
    sourceText: String,
    language: String?,
    palette: CodeHighlightPalette,
    seed: AnnotatedString?,
    onComputed: (AnnotatedString) -> Unit,
): AnnotatedString {
    val currentSource = rememberUpdatedState(sourceText)
    val currentOnComputed = rememberUpdatedState(onComputed)
    var latestComputed by remember(language, palette) { mutableStateOf(seed) }
    LaunchedEffect(language, palette) {
        snapshotFlow { currentSource.value }
            .conflate()
            .collect { text ->
                val computed = withContext(Dispatchers.Default) {
                    highlightCode(text, language, palette)
                }
                latestComputed = computed
                currentOnComputed.value(computed)
            }
    }
    return remember(sourceText, latestComputed) {
        overlayPrefixHighlight(sourceText, latestComputed)
    }
}

@Composable
private fun CopyButton(text: String, tint: Color) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400)
            copied = false
        }
    }
    IconButton(
        onClick = {
            @Suppress("DEPRECATION")
            clipboard.setText(AnnotatedString(text))
            copied = true
        },
        minWidth = 32.dp,
        minHeight = 32.dp,
    ) {
        Icon(
            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            contentDescription = stringResource(if (copied) R.string.copy_copied else R.string.copy_code),
            modifier = Modifier.size(14.dp),
            tint = if (copied) MiuixTheme.colorScheme.primary else tint,
        )
    }
}

// ── 引用与提示 ──────────────────────────────────────────────────────────

@Composable
private fun MarkdownQuoteBlock(block: MarkdownQuote, scope: MarkdownRenderScope) {
    val barColor = scope.style.dividerColor
    val barWidthDp = scope.style.quoteBarWidthDp.dp
    val bgAlpha = scope.style.quoteBgAlpha
    val quoteBg = MiuixTheme.colorScheme.onSurface.copy(alpha = bgAlpha)
    val quoteShape = remember { smoothShape(10.dp) }
    val mutedScope = remember(scope) { scope.muted() }
    MarkdownBlockColumn(
        blocks = block.blocks,
        scope = mutedScope,
        compact = false,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (bgAlpha > 0.005f) {
                    Modifier
                        .clip(quoteShape)
                        .background(quoteBg)
                } else {
                    Modifier
                },
            )
            .drawBehind {
                val width = barWidthDp.toPx()
                drawLine(
                    color = barColor,
                    start = Offset(width / 2, width / 2),
                    end = Offset(width / 2, (size.height - width / 2).coerceAtLeast(width / 2)),
                    strokeWidth = width,
                    cap = StrokeCap.Round,
                )
            }
            .padding(
                start = 14.dp * scope.style.quotePaddingScale,
                top = if (bgAlpha > 0.005f) (6.dp * scope.style.quotePaddingScale) else 0.dp,
                end = if (bgAlpha > 0.005f) (10.dp * scope.style.quotePaddingScale) else 0.dp,
                bottom = if (bgAlpha > 0.005f) (6.dp * scope.style.quotePaddingScale) else 0.dp,
            ),
    )
}

@Composable
private fun MarkdownAlertBlock(block: MarkdownAlert, scope: MarkdownRenderScope) {
    val accent = block.kind.accentColor()
    val alertShape = remember { smoothShape(12.dp) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(alertShape)
            .background(accent.copy(alpha = 0.08f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = block.kind.icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = accent,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(block.kind.label),
                style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold),
                color = accent,
            )
        }
        if (block.blocks.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            MarkdownBlockColumn(blocks = block.blocks, scope = scope, compact = false)
        }
    }
}

private val MarkdownAlertKind.icon: ImageVector
    get() = when (this) {
        MarkdownAlertKind.Note -> Icons.Rounded.Info
        MarkdownAlertKind.Tip -> Icons.Rounded.Lightbulb
        MarkdownAlertKind.Important -> Icons.Rounded.Feedback
        MarkdownAlertKind.Warning -> Icons.Rounded.Warning
        MarkdownAlertKind.Caution -> Icons.Rounded.Report
    }

private val MarkdownAlertKind.label: Int
    get() = when (this) {
        MarkdownAlertKind.Note -> R.string.markdown_alert_note
        MarkdownAlertKind.Tip -> R.string.markdown_alert_tip
        MarkdownAlertKind.Important -> R.string.markdown_alert_important
        MarkdownAlertKind.Warning -> R.string.markdown_alert_warning
        MarkdownAlertKind.Caution -> R.string.markdown_alert_caution
    }

@Composable
private fun MarkdownAlertKind.accentColor(): Color = when (this) {
    MarkdownAlertKind.Note -> MiuixTheme.colorScheme.primary
    MarkdownAlertKind.Tip -> StatusSuccess
    MarkdownAlertKind.Important -> AlertImportantColor
    MarkdownAlertKind.Warning -> StatusWarning
    MarkdownAlertKind.Caution -> MiuixTheme.colorScheme.error
}

private val AlertImportantColor = Color(0xFF8B5CF6)

// ── 列表 ────────────────────────────────────────────────────────────────

@Composable
private fun MarkdownListBlock(block: MarkdownList, scope: MarkdownRenderScope) {
    val depth = LocalListDepth.current
    val answer = scope.style.tone == MarkdownTone.Answer
    val baseItemGap = when {
        block.loose -> if (answer) 10.dp else 8.dp
        else -> if (answer) 4.dp else 2.dp
    }
    val itemGap = baseItemGap * scope.style.listItemGapScale
    // 序号按本列表最长的数字预留宽度，各项正文左边缘对齐。
    val markerWidth = if (block.ordered) {
        val digits = (block.items.lastOrNull()?.number ?: 1).toString().length
        (digits * 9 + 8).dp
    } else {
        14.dp
    }
    Column(Modifier.fillMaxWidth()) {
        block.items.forEachIndexed { index, item ->
            key(item.offset) {
                if (index > 0) Spacer(Modifier.height(itemGap))
                Row(Modifier.fillMaxWidth()) {
                    ListMarker(item = item, ordered = block.ordered, depth = depth, width = markerWidth * scope.style.listIndentScale, scope = scope)
                    CompositionLocalProvider(LocalListDepth provides depth + 1) {
                        MarkdownBlockColumn(
                            blocks = item.blocks,
                            scope = scope,
                            compact = !block.loose,
                            modifier = Modifier
                                .weight(1f)
                                .alignByBaseline(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.ListMarker(
    item: MarkdownListItem,
    ordered: Boolean,
    depth: Int,
    width: Dp,
    scope: MarkdownRenderScope,
) {
    val style = scope.style
    val reveal = scope.reveal
    // 在 graphicsLayer 内读取显现进度：块开始显现只让 marker 图层更新，不触发重组。
    val visibility = Modifier.graphicsLayer {
        alpha = if (listMarkerVisible(reveal != null, item.markerRevealKey, reveal?.started?.value)) 1f else 0f
    }
    val markerModifier = visibility
        .padding(end = 8.dp)
        .widthIn(min = width)
    val checked = item.checked
    when {
        checked != null -> {
            val lineHeight = with(LocalDensity.current) { style.body.lineHeight.toDp() }
            Box(markerModifier.height(lineHeight), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (checked) MiuixTheme.colorScheme.primary else style.markerColor,
                )
            }
        }
        ordered -> Text(
            text = "${item.number}.",
            style = style.body,
            color = style.markerColor,
            textAlign = TextAlign.End,
            modifier = markerModifier.alignByBaseline(),
        )
        else -> Text(
            text = BULLETS[depth % BULLETS.size],
            style = style.body,
            color = style.markerColor,
            textAlign = TextAlign.Center,
            modifier = markerModifier.alignByBaseline(),
        )
    }
}

/**
 * 流式正文里 marker 与该项第一段文字同时出现；没有文字的空项在显现期间保持隐藏，
 * 避免先冒出孤立的圆点。
 */
internal fun listMarkerVisible(
    revealActive: Boolean,
    markerKey: RevealBlockKey?,
    started: Set<RevealBlockKey>?,
): Boolean = !revealActive || (markerKey != null && started?.contains(markerKey) == true)

private val BULLETS = listOf("•", "◦", "▪")

internal class FootnoteNavigation(
    val onFollow: ((String, suspend () -> Unit) -> Unit)? = null,
    val onReturn: ((String) -> Unit)? = null,
) {
    val definitions = mutableMapOf<String, BringIntoViewRequester>()
    val references = mutableMapOf<String, BringIntoViewRequester>()
}
private val LocalFootnoteNavigation = compositionLocalOf { FootnoteNavigation() }

/** Kernel CodePart shares typography without reparsing code as a Markdown fence. */
@Composable
internal fun NexoCodePartContent(code: String, language: String?, modifier: Modifier = Modifier) {
    val style = rememberMarkdownStyle(MarkdownTone.Answer)
    val block = remember(code, language) { MarkdownCode(0, language, AnnotatedString(code)) }
    androidx.compose.foundation.text.selection.SelectionContainer(modifier) {
        MarkdownCodeBlock(block, MarkdownRenderScope(style, null))
    }
}
