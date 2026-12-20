package io.github.mangi.nexo.ui.screens.memory

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.kb.KbDocumentEntity
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.markdown.MarkdownContent
import io.github.mangi.nexo.ui.markdown.MarkdownDocument
import io.github.mangi.nexo.ui.markdown.FootnoteNavigation
import io.github.mangi.nexo.ui.markdown.MarkdownAlert
import io.github.mangi.nexo.ui.markdown.MarkdownBlock
import io.github.mangi.nexo.ui.markdown.MarkdownDetails
import io.github.mangi.nexo.ui.markdown.MarkdownFlow
import io.github.mangi.nexo.ui.markdown.MarkdownFootnote
import io.github.mangi.nexo.ui.markdown.MarkdownList
import io.github.mangi.nexo.ui.markdown.MarkdownQuote
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.rememberMarkdownStyle
import io.github.mangi.nexo.ui.markdown.staticMarkdownDocumentCache
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val KbDocumentEntity.hasKnowledgeOriginal: Boolean
    get() = sourceType == "local_file" && sourceUri.startsWith("content://")

/** Query the original SAF provider since old records can store the converted Markdown MIME type. */
internal suspend fun openKnowledgeOriginal(context: Context, doc: KbDocumentEntity): Boolean {
    if (!doc.hasKnowledgeOriginal) return false
    val uri = Uri.parse(doc.sourceUri)
    val intent = withContext(Dispatchers.IO) {
        try {
            val resolver = context.contentResolver
            resolver.openAssetFileDescriptor(uri, "r")?.use { } ?: return@withContext null
            val type = resolver.getType(uri)?.takeUnless { it == "application/octet-stream" } ?: run {
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
                val ext = name.orEmpty().substringAfterLast('.', "").lowercase()
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: doc.mimeType.takeUnless { it.isBlank() || it == "text/markdown" }
                    ?: return@withContext null
            }
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: IOException) { null }
        catch (_: SecurityException) { null }
        catch (_: IllegalArgumentException) { null }
    } ?: return false
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) { false }
    catch (_: SecurityException) { false }
}

@Composable
internal fun KnowledgeDocumentReader(documentId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val result by produceState<Result<KbDocumentEntity?>?>(null, documentId) {
        value = try {
            Result.success(KnowledgeBaseRepository.getDocument(context, documentId))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    val doc = result?.getOrNull()
    val style = rememberMarkdownStyle(MarkdownTone.Answer)
    val pages = key(doc?.updatedAt, documentId, style.inline) {
        produceState<KnowledgeReaderPages?>(null) {
            if (doc != null) value = withContext(Dispatchers.Default) {
                val source = doc.markdownContent
                val parsed = staticMarkdownDocumentCache.get(source, style.inline)
                    ?: staticMarkdownDocumentCache.parse(source, style.inline)
                KnowledgeReaderPages.from(parsed)
            }
        }.value
    }
    val listState = rememberLazyListState()
    val navigation = remember(pages, listState, documentId) {
        val origins = mutableMapOf<String, Pair<Int, Int>>()
        FootnoteNavigation(
            onFollow = { label, reveal ->
                pages?.definitionPages?.get(label)?.let { page ->
                    origins[label] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                    scope.launch {
                        // Item zero contains document metadata. Compose the page before revealing its anchor.
                        listState.scrollToItem(page + 1)
                        withFrameNanos { }
                        reveal()
                    }
                }
            },
            onReturn = { label ->
                origins[label]?.let { (item, offset) -> scope.launch { listState.scrollToItem(item, offset) } }
            },
        )
    }
    var deletePrompt by remember(documentId) { mutableStateOf(false) }
    var feedback by remember(documentId) { mutableStateOf<String?>(null) }
    EntryBackHandler { onBack() }
    MiuixScaffoldPage(
        listState = listState,
        title = doc?.title ?: "知识库文档",
        compactTitle = true,
        onBack = onBack,
        actions = {
            if (doc?.hasKnowledgeOriginal == true) {
                NexoIconButton(onClick = {
                    scope.launch {
                        if (!openKnowledgeOriginal(context, doc)) feedback = "无法打开原文件，当前显示已入库的正文"
                    }
                }) { Icon(NexoIcons.OpenInNew, contentDescription = "打开原文件") }
            }
            if (doc != null) NexoIconButton(onClick = { deletePrompt = true }) {
                Icon(NexoIcons.DeleteOutline, contentDescription = "删除知识库文档")
            }
        },
        overlay = {
            if (doc != null && deletePrompt) NexoWindowDialog(
                show = true,
                title = "从知识库删除「${doc.title}」？",
                onDismissRequest = { deletePrompt = false },
            ) {
                MiuixDialogActions(
                    confirmText = "删除",
                    cancelText = "取消",
                    onCancel = { deletePrompt = false },
                    onConfirm = {
                        deletePrompt = false
                        scope.launch {
                            try {
                                KnowledgeBaseRepository.deleteDocument(context, doc.id)
                                onBack()
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { feedback = "删除失败，请重试" }
                        }
                    },
                )
            }
        },
    ) {
        item {
            val info = when {
                feedback != null -> feedback.orEmpty()
                result == null -> "正在读取…"
                result?.isFailure == true -> "无法读取文档"
                doc == null -> "该文档已移除"
                else -> "${conversionLabel(doc.conversionMode)} · ${doc.charCount} 字 · ${doc.chunkCount} 个检索块"
            }
            Text(info, Modifier.padding(horizontal = 18.dp, vertical = 8.dp), style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        itemsIndexed(pages?.documents.orEmpty()) { index, part ->
            MarkdownContent(part, style, Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = if (index == 0) 0.dp else 8.dp),
                footnoteNavigation = navigation)
        }
    }
}

internal class KnowledgeReaderPages(
    val documents: List<MarkdownDocument>,
    val definitionPages: Map<String, Int>,
) {
    companion object {
        fun from(document: MarkdownDocument): KnowledgeReaderPages {
            val pages = document.blocks.chunked(24).map { MarkdownDocument(it, emptySet(), document.inlineStyle) }
            val definitions = mutableMapOf<String, Int>()
            fun index(block: MarkdownBlock, page: Int) {
                when (block) {
                    is MarkdownFootnote -> definitions.putIfAbsent(block.label, page)
                    is MarkdownList -> block.items.forEach { item -> item.blocks.forEach { index(it, page) } }
                    is MarkdownQuote -> block.blocks.forEach { index(it, page) }
                    is MarkdownAlert -> block.blocks.forEach { index(it, page) }
                    is MarkdownFlow -> block.blocks.forEach { index(it, page) }
                    is MarkdownDetails -> block.blocks.forEach { index(it, page) }
                    else -> Unit
                }
            }
            pages.forEachIndexed { page, part -> part.blocks.forEach { index(it, page) } }
            return KnowledgeReaderPages(pages, definitions)
        }
    }
}
