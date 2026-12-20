package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.zhh_lgtm.nexo.ui.chat.ArtifactCanvas
import io.github.zhh_lgtm.nexo.ui.chat.ArtifactSelection
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.mangi.nexo.ui.markdown.MarkdownTone
import io.github.mangi.nexo.ui.markdown.StaticMarkdown
import io.github.mangi.nexo.ui.markdown.NexoCodePartContent

internal enum class DocumentCardKind(val badge: String, val typeLabel: String, val accentHex: Long) {
    PDF("PDF", "PDF 文档", 0xFFD9383A),
    WORD("DOC", "Word / WPS 文档", 0xFF2B6CB0),
    EXCEL("XLS", "Excel / ET 表格", 0xFF2F855A),
    PPT("PPT", "PPT / DPS 演示文稿", 0xFFD97706),
    GENERIC("FILE", "文件", 0xFF64748B),
}

internal fun classifyDocumentKind(mime: String, fileName: String): DocumentCardKind {
    val ext = fileName.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase(Locale.ROOT)
    val m = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
    return when {
        ext == "pdf" || m == "application/pdf" -> DocumentCardKind.PDF
        ext in setOf("doc", "docx", "wps", "odt", "rtf") ||
            m in setOf(
                "application/msword",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.ms-works",
                "application/rtf",
                "application/vnd.oasis.opendocument.text",
            ) -> DocumentCardKind.WORD
        ext in setOf("xls", "xlsx", "et", "ods") ||
            m in setOf(
                "application/vnd.ms-excel",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.oasis.opendocument.spreadsheet",
            ) -> DocumentCardKind.EXCEL
        ext in setOf("ppt", "pptx", "dps", "odp") ||
            m in setOf(
                "application/vnd.ms-powerpoint",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/vnd.oasis.opendocument.presentation",
            ) -> DocumentCardKind.PPT
        else -> DocumentCardKind.GENERIC
    }
}

internal fun isOfficeDocumentKind(kind: DocumentCardKind): Boolean =
    kind == DocumentCardKind.WORD || kind == DocumentCardKind.EXCEL || kind == DocumentCardKind.PPT

private fun documentExtensionBadge(kind: DocumentCardKind, fileName: String): String {
    val ext = fileName.substringBefore('?').substringBefore('#').substringAfterLast('.', "").uppercase(Locale.ROOT)
    return if (ext.length in 2..4 && ext.all(Char::isLetterOrDigit)) ext else kind.badge
}

@Composable
internal fun NexoFileCard(source: NexoAttachmentSource, modifier: Modifier = Modifier, allowPreview: Boolean = true, compact: Boolean = false) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember(source.uri) { mutableStateOf(false) }
    var busy by remember(source.uri) { mutableStateOf(false) }
    val docKind = remember(source.mime, source.label) { classifyDocumentKind(source.mime, source.label) }
    val isOffice = isOfficeDocumentKind(docKind)
    val isPdf = docKind == DocumentCardKind.PDF
    val badgeText = remember(docKind, source.label) { documentExtensionBadge(docKind, source.label) }
    val accent = Color(docKind.accentHex)
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(source.mime)) { destination ->
        if (destination != null) scope.launch {
            busy = true
            try { source.export(context, destination); NexoNotice.show(context, "文件已保存", NexoNotice.SHORT) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { NexoNotice.show(context, "保存失败，原文件未删除", NexoNotice.SHORT) }
            finally { busy = false }
        }
    }
    fun launchExternal(share: Boolean) {
        scope.launch {
            busy = true
            try { source.launch(context, share = share) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                NexoNotice.show(
                    context,
                    if (share) "无法分享文件" else "没有可打开此文件的应用，请选择保存",
                    NexoNotice.LONG,
                )
            }
            finally { busy = false }
        }
    }
    val html = source.mime.substringBefore(';').equals("text/html", true) || source.label.substringAfterLast('.').lowercase() in setOf("htm", "html")
    val shape = RoundedCornerShape(if (html) 18.dp else 14.dp)
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (compact) Modifier.padding(vertical = 2.dp)
                else Modifier
                    .clip(shape)
                    .background(colors.surfaceContainer.copy(alpha = 0.72f))
                    .border(0.5.dp, colors.outline.copy(alpha = 0.32f), shape)
                    .padding(12.dp),
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!compact) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(accent.copy(alpha = 0.14f))
                        .border(0.5.dp, accent.copy(alpha = 0.30f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (docKind == DocumentCardKind.GENERIC) {
                        Icon(NexoIcons.InsertDriveFile, null, Modifier.size(20.dp), tint = colors.primary)
                    } else {
                        NexoSingleLineText(
                            text = badgeText,
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                            color = accent,
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = source.label,
                        style = MiuixTheme.textStyles.body2.copy(fontWeight = if (html) FontWeight.Normal else FontWeight.Medium),
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detail = buildString {
                        append(if (docKind == DocumentCardKind.GENERIC) source.mime else docKind.typeLabel)
                        source.byteCount?.let { append(" · ").append(fileSize(it)) }
                    }
                    NexoSingleLineText(detail, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                isOffice -> {
                    NexoMediaPill("用 WPS / 系统应用打开", onClick = { launchExternal(false) }, icon = NexoIcons.OpenInNew, enabled = !busy, selected = true)
                    NexoMediaPill(if (busy) "处理中" else "保存", icon = NexoIcons.Download, iconOnly = true, enabled = !busy, onClick = { save.launch(safeAttachmentName(source.label)) })
                    NexoMediaPill("分享", icon = NexoIcons.Share, iconOnly = true, enabled = !busy, onClick = { launchExternal(true) })
                }
                isPdf -> {
                    if (allowPreview) NexoMediaPill("预览 PDF", onClick = { preview = true }, icon = NexoIcons.Visibility, selected = true)
                    NexoMediaPill("外部打开", icon = NexoIcons.OpenInNew, enabled = !busy, onClick = { launchExternal(false) })
                    NexoMediaPill(if (busy) "处理中" else "保存", icon = NexoIcons.Download, iconOnly = true, enabled = !busy, onClick = { save.launch(safeAttachmentName(source.label)) })
                    NexoMediaPill("分享", icon = NexoIcons.Share, iconOnly = true, enabled = !busy, onClick = { launchExternal(true) })
                }
                else -> {
                    if (allowPreview) NexoMediaPill("预览", onClick = { preview = true }, icon = NexoIcons.Visibility)
                    NexoMediaPill("打开", icon = NexoIcons.OpenInNew, enabled = !busy, onClick = { launchExternal(false) })
                    NexoMediaPill(if (busy) "处理中" else "保存", icon = NexoIcons.Download, enabled = !busy, onClick = { save.launch(safeAttachmentName(source.label)) })
                }
            }
        }
    }
    if (preview) {
        val id = source.artifactId
        if (id == null) NexoBoundedFilePreview(source, { preview = false })
        else SubjectArtifactPreview(id) { preview = false }
    }
}

private fun fileSize(bytes: Long) = when { bytes >= 1024 * 1024 -> "%.1f MiB".format(bytes / 1048576.0); bytes >= 1024 -> "%.1f KiB".format(bytes / 1024.0); else -> "$bytes B" }

private sealed interface FilePreview {
    data class Text(val text: String, val more: Boolean) : FilePreview
    data class Csv(val rows: List<List<String>>, val limited: Boolean) : FilePreview
    data class Json(val root: JsonElement) : FilePreview
    data class Archive(val entries: List<String>, val limited: Boolean) : FilePreview
    data class Bytes(val text: String) : FilePreview
    data class Failure(val text: String) : FilePreview
}

@Composable
internal fun NexoBoundedFilePreview(source: NexoAttachmentSource, dismiss: () -> Unit, versions: ArtifactSelection? = null) {
    val ext = source.label.substringAfterLast('.', "").lowercase()
    val media = NexoArtifactMedia.kind(source.mime, source.label)
    if (classifyRichCodeBlock(ext, "x") != null || media == NexoArtifactMedia.Kind.HTML || source.mime == "image/svg+xml") {
        IsolatedArtworkPreview(source, dismiss)
        return
    }
    if (media in setOf(NexoArtifactMedia.Kind.IMAGE, NexoArtifactMedia.Kind.AUDIO, NexoArtifactMedia.Kind.VIDEO) ||
        isOfficeDocumentKind(classifyDocumentKind(source.mime, source.label))) {
        ArtifactCanvas(source.label, dismiss, versions) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                NexoAttachmentContent(source, Modifier.fillMaxWidth())
            }
        }
        return
    }
    if (classifyDocumentKind(source.mime, source.label) == DocumentCardKind.PDF) {
        NexoPdfNativePreview(source, dismiss, versions)
        return
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    var page by remember(source.uri) { mutableIntStateOf(0) }
    val preview by produceState<FilePreview?>(null, source.uri, page) {
        value = null
        value = withContext(Dispatchers.IO) {
            try { readPreview(context, source, page) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { FilePreview.Failure(failure.message ?: "文件预览不可用，仍可保存或外部打开") }
        }
    }
    ArtifactCanvas(source.label, dismiss, versions) {
        Column(Modifier.fillMaxSize()) {
            when (val content = preview) {
                null -> Text("正在读取有界预览", Modifier.padding(12.dp))
                is FilePreview.Csv -> {
                    Text("CSV 只读预览 · ${content.rows.size} 行${if (content.limited) "，达到预览限额" else ""}", style = MiuixTheme.textStyles.footnote2)
                    val columns = content.rows.maxOfOrNull { it.size } ?: 1
                    Box(Modifier.fillMaxWidth().weight(1f).horizontalScroll(rememberScrollState())) {
                        LazyColumn(Modifier.width((columns.coerceAtMost(128) * 148).dp)) {
                            items(count = content.rows.size, key = { row -> "csv_row_$row" }) { row -> Row {
                                repeat(columns.coerceAtMost(128)) { column -> SelectionContainer {
                                    Text(content.rows[row].getOrNull(column).orEmpty(), Modifier.width(148.dp).background(if (row % 2 == 0) MiuixTheme.colorScheme.surfaceContainer else MiuixTheme.colorScheme.surface).padding(8.dp),
                                        style = MiuixTheme.textStyles.footnote1, maxLines = 6, overflow = TextOverflow.Ellipsis)
                                } }
                            } }
                        }
                    }
                }
                is FilePreview.Json -> LazyColumn(Modifier.fillMaxSize()) { item(key = "json_root") { JsonBranch("根", content.root, 0) } }
                is FilePreview.Archive -> {
                    Text("ZIP 只读目录；不会解压或执行${if (content.limited) " · 目录已截断" else ""}", style = MiuixTheme.textStyles.footnote2)
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        itemsIndexed(content.entries, key = { index, entry -> "zip_${index}_$entry" }) { _, entry ->
                            SelectionContainer { Text(entry, Modifier.padding(6.dp), style = MiuixTheme.textStyles.footnote1) }
                        }
                    }
                }
                is FilePreview.Text -> {
                    val body = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(8.dp)
                    when {
                        ext in setOf("md", "mdx", "markdown", "tex") -> StaticMarkdown(
                            if (ext == "tex") "$$\n" + content.text + "\n$$" else content.text, MarkdownTone.Answer, body)
                        ext.isBlank() || ext == "txt" -> SelectionContainer {
                            Text(content.text, body, style = MiuixTheme.textStyles.footnote1)
                        }
                        else -> NexoCodePartContent(content.text, if (ext == "patch") "diff" else ext, body)
                    }
                    Row {
                        NexoCompactAction(text = "上一页", enabled = page > 0, onClick = { page-- })
                        Text("第 ${page + 1} 页", Modifier.align(Alignment.CenterVertically), style = MiuixTheme.textStyles.footnote2)
                        NexoCompactAction(text = "下一页", enabled = content.more && page < 127, onClick = { page++ })
                    }
                }
                is FilePreview.Bytes -> SelectionContainer { Text(content.text, Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(8.dp), style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace)) }
                is FilePreview.Failure -> Text(content.text, Modifier.padding(12.dp), style = MiuixTheme.textStyles.footnote1)
            }
        }
    }
}

@Composable
private fun JsonBranch(label: String, element: JsonElement, depth: Int) {
    var expanded by remember(element, label) { mutableStateOf(depth == 0) }
    var visibleChildren by remember(element, label) { mutableIntStateOf(50) }
    val children = when (element) { is JsonObject -> element.entries.map { it.key to it.value }; is JsonArray -> element.mapIndexed { index, value -> "[$index]" to value }; else -> emptyList() }
    Column(Modifier.padding(start = if (depth > 0) 12.dp else 0.dp)) {
        if (children.isNotEmpty() && depth < 24) {
            Text("${if (expanded) "▾" else "▸"} $label · ${children.size} 项", Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 6.dp), style = MiuixTheme.textStyles.footnote1)
            if (expanded) {
                children.take(visibleChildren).forEach { (childLabel, value) -> key(childLabel) { JsonBranch(childLabel, value, depth + 1) } }
                if (visibleChildren < children.size) NexoCompactAction(text = "再显示 50 项", onClick = { visibleChildren = (visibleChildren + 50).coerceAtMost(1000) }, enabled = visibleChildren < 1000)
            }
        } else SelectionContainer { Text("$label: ${element.toString().take(4000)}", Modifier.padding(vertical = 4.dp), style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace)) }
    }
}

private suspend fun readPreview(context: Context, source: NexoAttachmentSource, page: Int): FilePreview {
    if (classifyDocumentKind(source.mime, source.label) == DocumentCardKind.PDF) {
        return FilePreview.Failure("请使用内置 PDF 预览或外部应用打开")
    }
    if (source.mime == "application/zip") return zipDirectory(context, source)
    if (source.mime == "text/csv" || source.mime == "text/tab-separated-values") {
        val bytes = source.input(context).use { it.readNBytes(2 * 1024 * 1024 + 1) }
        val truncated = bytes.size > 2 * 1024 * 1024
        val rows = parseCsv(bytes.take(2 * 1024 * 1024).toByteArray().toString(Charsets.UTF_8).removePrefix("\uFEFF"), if (source.mime == "text/tab-separated-values") '\t' else ',')
        return FilePreview.Csv(rows, truncated || rows.size >= 10_000)
    }
    if (source.mime == "application/json" || source.mime.endsWith("+json")) {
        val bytes = source.input(context).use { it.readNBytes(512 * 1024 + 1) }
        if (bytes.size <= 512 * 1024) {
            val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            // Limit nesting before recursive JSON parsing so hostile input cannot exhaust the stack.
            require(jsonDepthWithinBudget(text)) { "JSON 嵌套超过 64 层，可保存原文件或用文本查看" }
            return FilePreview.Json(Json.parseToJsonElement(text))
        }
    }
    val textType = source.mime.startsWith("text/") || source.mime in setOf("application/json", "application/xml", "application/javascript") || source.mime.endsWith("+json")
    source.input(context).use { input ->
        val offset = page * TEXT_PAGE
        var remaining = offset.toLong()
        while (remaining > 0) {
            currentCoroutineContext().ensureActive()
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped else if (input.read() >= 0) remaining-- else break
        }
        val bytes = input.readNBytes(TEXT_PAGE + 1)
        val limit = TEXT_PAGE
        val body = bytes.take(limit).toByteArray()
        val looksText = body.none { it == 0.toByte() } && body.count { (it.toInt() and 255) < 9 } <= body.size / 50
        if (textType || looksText) return FilePreview.Text(body.toString(Charsets.UTF_8), bytes.size > limit)
        return FilePreview.Bytes("前 ${body.size.coerceAtMost(4096)} 字节 · ${source.mime}\n" + body.take(4096).chunked(16).mapIndexed { index, row ->
            "%08x  ".format(index * 16) + row.joinToString(" ") { "%02x".format(it.toInt() and 255) } + "  " + row.map { if ((it.toInt() and 255) in 32..126) it.toInt().toChar() else '.' }.joinToString("")
        }.joinToString("\n"))
    }
}

private suspend fun zipDirectory(context: Context, source: NexoAttachmentSource): FilePreview.Archive {
    // ZipFile reads central-directory metadata without inflating any entry, avoiding ZIP bombs.
    val temporary = File.createTempFile("Nexo-directory-", ".zip", context.cacheDir)
    val maxZipMb = maxOf(64, io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.current().fileAttachmentMaxMb)
    val maxZipBytes = maxZipMb.toLong() * 1024L * 1024L
    try {
        source.input(context).use { input -> temporary.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024); var count = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer); if (n < 0) break
                count += n; require(count <= maxZipBytes) { "ZIP 目录预览上限为 $maxZipMb MiB；可外部打开或保存" }
                output.write(buffer, 0, n)
            }
        } }
        return ZipFile(temporary).use { archive ->
            val entries = archive.entries(); val result = ArrayList<String>(); var total = 0L; var limited = false
            while (entries.hasMoreElements()) {
                currentCoroutineContext().ensureActive()
                if (result.size >= 1000) { limited = true; break }
                val entry = entries.nextElement(); total += entry.size.coerceAtLeast(0)
                if (total > 256L * 1024 * 1024) { limited = true; break }
                val name = entry.name.take(512).replace(Regex("[\\p{Cntrl}]"), "_")
                result += "$name${if (entry.isDirectory) "/" else " · ${fileSize(entry.size.coerceAtLeast(0))}"}"
            }
            FilePreview.Archive(result, limited)
        }
    } finally { temporary.delete() }
}

/** RFC 4180 quoting, embedded newlines and CRLF, with allocation and row/column limits. */
private fun parseCsv(text: String, separator: Char): List<List<String>> {
    val rows = ArrayList<List<String>>(); val row = ArrayList<String>(); val field = StringBuilder(); var quoted = false; var i = 0
    fun cell() { if (row.size < 128) row += field.toString(); field.setLength(0) }
    fun endRow() { cell(); rows += row.toList(); row.clear() }
    while (i < text.length && rows.size < 10_000) {
        val c = text[i]
        if (c == '"') {
            if (quoted && text.getOrNull(i + 1) == '"') { if (field.length < 4096) field.append('"'); i++ }
            else if (quoted || field.isEmpty()) quoted = !quoted else if (field.length < 4096) field.append(c)
        } else if (!quoted && c == separator) cell()
        else if (!quoted && (c == '\n' || c == '\r')) { if (c == '\r' && text.getOrNull(i + 1) == '\n') i++; endRow() }
        else if (field.length < 4096) field.append(c)
        i++
    }
    if ((row.isNotEmpty() || field.isNotEmpty()) && rows.size < 10_000) endRow()
    return rows
}

private fun jsonDepthWithinBudget(text: String): Boolean {
    var depth = 0; var quoted = false; var escaped = false
    for (c in text) {
        if (quoted) { if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false }
        else when (c) { '"' -> quoted = true; '{', '[' -> { depth++; if (depth > 64) return false }; '}', ']' -> depth-- }
    }
    return true
}
private const val TEXT_PAGE = 16 * 1024
private const val MAX_PDF_PREVIEW_BYTES = 64L * 1024 * 1024

private data class PdfSession(val file: File, val pfd: ParcelFileDescriptor, val renderer: PdfRenderer, val pageCount: Int) {
    fun close() {
        runCatching { renderer.close() }
        runCatching { pfd.close() }
        runCatching { file.delete() }
    }
}

@Composable
private fun NexoPdfNativePreview(source: NexoAttachmentSource, onDismiss: () -> Unit, versions: ArtifactSelection?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    var page by remember(source.uri) { mutableIntStateOf(0) }
    var zoom by remember(source.uri) { mutableFloatStateOf(1f) }
    var session by remember(source.uri) { mutableStateOf<PdfSession?>(null) }
    var error by remember(source.uri) { mutableStateOf<String?>(null) }
    var loading by remember(source.uri) { mutableStateOf(true) }

    DisposableEffect(source.uri) {
        val job = scope.launch {
            loading = true
            error = null
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val temp = File.createTempFile("nexo-pdf-", ".pdf", context.cacheDir)
                    try {
                        source.input(context).use { input ->
                            temp.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    total += n
                                    require(total <= MAX_PDF_PREVIEW_BYTES) { "PDF 文件超过 64 MiB，请使用外部应用打开" }
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        val pfd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
                        val renderer = PdfRenderer(pfd)
                        val count = renderer.pageCount
                        require(count > 0) { "PDF 没有可显示的页面" }
                        PdfSession(temp, pfd, renderer, count)
                    } catch (e: Throwable) {
                        temp.delete()
                        throw e
                    }
                }
            }
            result.onSuccess { session = it }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                error = when (failure) {
                    is SecurityException -> "该 PDF 受密码保护，请用 WPS 或系统 PDF 应用打开"
                    else -> failure.message ?: "无法预览此 PDF，请用外部应用打开"
                }
            }
            loading = false
        }
        onDispose {
            job.cancel()
            val current = session
            session = null
            if (current != null) current.close()
        }
    }

    val pageBitmap by produceState<Bitmap?>(null, session, page, zoom) {
        val active = session ?: return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                synchronized(active) {
                    active.renderer.openPage(page.coerceIn(0, active.pageCount - 1)).use { pdfPage ->
                        val baseWidth = 1080f
                        val scale = (baseWidth / pdfPage.width.coerceAtLeast(1)) * zoom.coerceIn(1f, 2.5f)
                        val w = (pdfPage.width * scale).toInt().coerceIn(120, 2600)
                        val h = (pdfPage.height * scale).toInt().coerceIn(120, 3600)
                        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                            Canvas(bmp).drawColor(AndroidColor.WHITE)
                            pdfPage.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }
            }.getOrNull()
        }
    }

    ArtifactCanvas(source.label, onDismiss, versions) {
        Column(Modifier.fillMaxSize().background(colors.surfaceContainer)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
                    .nexoGlassSurface(cornerRadius = 20.dp, elevated = true)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                session?.let {
                    Text(
                        text = "${page + 1} / ${it.pageCount}",
                        style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                IconButton(onClick = {
                    scope.launch {
                        runCatching { source.launch(context) }.onFailure {
                            NexoNotice.show(context, "没有可打开 PDF 的外部应用", NexoNotice.SHORT)
                        }
                    }
                }, minWidth = 36.dp, minHeight = 36.dp) {
                    Icon(NexoIcons.OpenInNew, "外部打开", Modifier.size(18.dp), tint = colors.onSurface)
                }
            }
            Box(
                Modifier.fillMaxWidth().weight(1f).padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> Box(Modifier.size(220.dp, 300.dp).clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.08f)))
                    error != null -> Column(
                        Modifier.nexoGlassSurface(cornerRadius = 18.dp, elevated = true).padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(error.orEmpty(), style = MiuixTheme.textStyles.body2)
                        NexoMediaPill("外部打开", {
                            scope.launch {
                                runCatching { source.launch(context) }.onFailure {
                                    NexoNotice.show(context, "没有可打开 PDF 的外部应用", NexoNotice.SHORT)
                                }
                            }
                        }, icon = NexoIcons.OpenInNew, selected = true)
                    }
                    pageBitmap != null -> {
                        val bmp = pageBitmap!!
                        Box(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .horizontalScroll(rememberScrollState())
                                .pointerInput(zoom) {
                                    detectTapGestures(onDoubleTap = { zoom = if (zoom > 1.1f) 1f else 1.8f })
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "PDF 第 ${page + 1} 页",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp)),
                                contentScale = ContentScale.FillWidth,
                            )
                        }
                    }
                }
            }
            session?.let { active ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
                        .nexoGlassSurface(cornerRadius = 20.dp, elevated = true)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        NexoMediaPill("上一页", { page = (page - 1).coerceAtLeast(0) }, icon = NexoIcons.ChevronLeft, iconOnly = true, enabled = page > 0)
                        Text(
                            text = "第 ${page + 1} / ${active.pageCount} 页",
                            style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurface,
                        )
                        NexoMediaPill("下一页", { page = (page + 1).coerceAtMost(active.pageCount - 1) }, icon = NexoIcons.ChevronRight, iconOnly = true, enabled = page < active.pageCount - 1)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        NexoMediaPill("缩小", { zoom = (zoom - 0.3f).coerceAtLeast(1f) }, icon = NexoIcons.ZoomOut, iconOnly = true, enabled = zoom > 1.01f)
                        Text("${(zoom * 100).toInt()}%", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                        NexoMediaPill("放大", { zoom = (zoom + 0.3f).coerceAtMost(2.5f) }, icon = NexoIcons.ZoomIn, iconOnly = true, enabled = zoom < 2.49f)
                    }
                }
            }
        }
    }
}
