package io.github.mangi.nexo.ui.screens.memory

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryNotebookDocument
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.scaledNexoCorner
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.markdown.MarkdownAlert
import io.github.mangi.nexo.ui.markdown.MarkdownBlock
import io.github.mangi.nexo.ui.markdown.MarkdownContent
import io.github.mangi.nexo.ui.markdown.MarkdownDocument
import io.github.mangi.nexo.ui.markdown.MarkdownFlow
import io.github.mangi.nexo.ui.markdown.MarkdownImage
import io.github.mangi.nexo.ui.markdown.MarkdownList
import io.github.mangi.nexo.ui.markdown.MarkdownParagraph
import io.github.mangi.nexo.ui.markdown.MarkdownQuote
import io.github.mangi.nexo.ui.markdown.MarkdownRule
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.rememberMarkdownStyle
import io.github.mangi.nexo.ui.markdown.staticMarkdownDocumentCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun MemoryNotebookPage(
    @Suppress("UNUSED_PARAMETER") title: String,
    notes: List<MemoryEntry>,
    draft: String?,
    editing: Boolean,
    enabled: Boolean,
    documentState: LazyListState,
    onPreview: () -> Unit,
    onEdit: () -> Unit,
    onDraftChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    scrollModifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val glass = tokens.skin.isGlass
    val lastUpdated = remember(notes) { notes.maxOfOrNull { it.updatedAt }?.takeIf { it > 0 }?.let(::memoryDate) }
    val sizeText = remember(notes) { "${notes.sumOf { it.topic.length.toLong() + it.content.length }} 字" }
    val dividerColor = colors.dividerLine.copy(alpha = 0.50f)
    val cardRadius = (if (glass) 22.dp else 12.dp).scaledNexoCorner(tokens.cornerRadiusScale)
    val cardShape = smoothShape(cardRadius)

    Box(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 6.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxSize()
                .then(
                    if (glass) {
                        Modifier.nexoGlassSurface(cornerRadius = 22.dp, shadowElevation = 1.5.dp)
                    } else {
                        Modifier.clip(cardShape).background(colors.surfaceContainer, cardShape)
                    },
                ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 14.dp, top = 11.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (draft != null) {
                        NexoSingleLineText(
                            text = "Markdown 正文",
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                        )
                    }
                    NexoSingleLineText(
                        text = listOfNotNull("${notes.size} 条记忆", sizeText, lastUpdated).joinToString("  ·  "),
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                if (draft != null) {
                    MemoryNotebookModeSwitch(editing, enabled, onPreview, onEdit)
                }
            }
            if (draft != null && editing) {
                val editorScroll = rememberScrollState()
                Box(Modifier.fillMaxSize().then(scrollModifier).verticalScroll(editorScroll)) {
                    BasicTextField(
                        value = draft,
                        onValueChange = onDraftChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .semantics { contentDescription = "Markdown 正文" },
                        enabled = enabled,
                        textStyle = MiuixTheme.textStyles.body1.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                    )
                }
            } else {
                val draftPreview = if (draft == null) null else key(draft) {
                    produceState<List<Pair<String, String>>?>(initialValue = null) {
                        value = withContext(Dispatchers.Default) {
                            MemoryNotebookDocument.importSections(draft) ?: listOf("" to draft)
                        }
                    }.value
                }
                LazyColumn(
                    state = documentState,
                    modifier = Modifier.fillMaxSize().then(scrollModifier),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    when {
                        draft == null -> itemsIndexed(notes, key = { _, note -> note.id }) { _, note ->
                            MemoryNotebookSection(
                                topic = note.topic,
                                body = note.content,
                            )
                        }
                        draftPreview != null -> itemsIndexed(
                            items = draftPreview,
                            key = { index, (topic, body) -> "draft:$index:${topic.hashCode()}:${body.hashCode()}" },
                        ) { _, (topic, body) ->
                            MemoryNotebookSection(
                                topic = topic,
                                body = body,
                            )
                        }
                        else -> item { Text("正在预览…", style = MiuixTheme.textStyles.body1) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryNotebookModeSwitch(editing: Boolean, enabled: Boolean, onPreview: () -> Unit, onEdit: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val track = RoundedCornerShape(12.dp)
    val pill = RoundedCornerShape(9.dp)
    Row(Modifier.clip(track).background(colors.surfaceContainerHigh).padding(2.5.dp).selectableGroup()) {
        listOf(false to "预览", true to "编辑").forEach { (edit, label) ->
            val selected = editing == edit
            val indicator = if (selected) Modifier.nexoControlSurface(cornerRadius = 9.dp, elevated = false)
            else Modifier
            Box(
                modifier = Modifier
                    .clip(pill)
                    .then(indicator)
                    .heightIn(min = 30.dp)
                    .selectable(
                        selected = selected,
                        enabled = enabled,
                        role = Role.Tab,
                        onClick = { if (!selected) { if (edit) onEdit() else onPreview() } },
                    )
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                NexoSingleLineText(
                    text = label,
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) colors.onSurface else colors.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun MemoryNotebookSection(
    topic: String,
    body: String,
) {
    SelectionContainer(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (topic.isNotBlank()) {
                Text(
                    text = topic,
                    modifier = Modifier.semantics { heading() },
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
            MemoryNotebookMarkdown(body)
        }
    }
}

/** Render stored notes without automatically fetching embedded attachments from private notes. */
@Composable
private fun MemoryNotebookMarkdown(body: String) {
    val style = rememberMarkdownStyle(MarkdownTone.Answer)
    val document = key(body, style.inline) {
        produceState<MarkdownDocument?>(initialValue = null) {
            value = withContext(Dispatchers.Default) {
                val original = staticMarkdownDocumentCache.get(body, style.inline)
                    ?: staticMarkdownDocumentCache.parse(body, style.inline)
                val cleanBlocks = original.blocks
                    .filterNot { it is MarkdownRule }
                    .map(MarkdownBlock::forMemoryPreview)
                MarkdownDocument(cleanBlocks, original.revealKeys, original.inlineStyle)
            }
        }.value
    }
    if (document == null) Text(body, style = style.body)
    else MarkdownContent(document, style, Modifier.fillMaxWidth())
}

private fun MarkdownBlock.forMemoryPreview(): MarkdownBlock = when (this) {
    is MarkdownImage -> MarkdownParagraph(offset, AnnotatedString(alt.ifBlank { "[图片]" }))
    is MarkdownAlert -> copy(blocks = blocks.map(MarkdownBlock::forMemoryPreview))
    is MarkdownFlow -> copy(blocks = blocks.map(MarkdownBlock::forMemoryPreview))
    is MarkdownList -> copy(items = items.map { item -> item.copy(blocks = item.blocks.map(MarkdownBlock::forMemoryPreview)) })
    is MarkdownQuote -> copy(blocks = blocks.map(MarkdownBlock::forMemoryPreview))
    else -> this
}
