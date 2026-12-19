package io.github.mangi.nexo.agent.memory.kb

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.mangi.nexo.agent.terminal.LinuxCapabilityCatalog
import io.github.mangi.nexo.agent.terminal.LinuxPackageProfile
import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import io.github.mangi.nexo.agent.workflow.NotepadDocumentText
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

sealed interface KnowledgeConversionOutcome {
    data class Ready(
        val title: String,
        val markdown: String,
        val conversionMode: String,
        val mimeType: String,
        val truncatedNote: String? = null,
    ) : KnowledgeConversionOutcome

    /** Format requires a local Linux capability pack (PDF / OFFICE_MODERN / OCR) that is not installed yet. */
    data class NeedsLocalPack(
        val fileName: String,
        val packId: String,
        val packDisplayName: String,
        val reason: String,
        val canFallbackCloud: Boolean = true,
    ) : KnowledgeConversionOutcome

    /** File exceeds safe local limits (>16MB or >120 PDF pages); never silently sent to cloud without explicit consent. */
    data class NeedsCloudConsent(
        val fileName: String,
        val fileSizeBytes: Long,
        val reason: String,
        val suggestedPackId: String? = null,
        val suggestedPackName: String? = null,
        val canLocalTruncate: Boolean = true,
    ) : KnowledgeConversionOutcome

    data class Failed(val message: String) : KnowledgeConversionOutcome
}

/**
 * 100% local-first document-to-Markdown converter for Nexo's Local Knowledge Base.
 *
 * Conversion order:
 * 1. Instant pure-Kotlin/Android local parsers (TXT/MD/CSV/JSON/HTML/DOCX/Android 15+ PDF).
 * 2. Local Linux capability packs (`pdf`, `doc_convert`, `office_modern`, `ocr`) when installed.
 * 3. If a format needs an uninstalled local pack -> prompts user to install that local pack.
 * 4. If a file is abnormally huge (>16MB or >120 PDF pages) -> pops up explicit user consent dialog.
 * NEVER silently uploads any local document to the cloud.
 */
object KnowledgeDocumentConverter {
    const val LOCAL_SAFE_SIZE_BYTES = 16L * 1024 * 1024
    const val LOCAL_MAX_PDF_PAGES = 120
    const val LOCAL_MAX_OUTPUT_CHARS = 320_000

    private val plainExtensions = setOf(
        "txt", "md", "markdown", "csv", "tsv", "json", "yaml", "yml", "xml", "log", "ini", "toml",
        "kt", "java", "py", "js", "ts", "tsx", "jsx", "go", "rs", "c", "cpp", "h", "sh", "sql", "css",
    )
    private val htmlExtensions = setOf("html", "htm", "xhtml")
    private val officePackExtensions = setOf("xlsx", "xls", "pptx", "ppt", "doc", "epub", "rtf", "odt")
    private val imageOcrExtensions = setOf("png", "jpg", "jpeg", "webp", "bmp", "tif", "tiff")

    suspend fun convertUri(
        context: Context,
        uri: Uri,
        allowLocalTruncate: Boolean = false,
    ): KnowledgeConversionOutcome = withContext(Dispatchers.IO) {
        val (displayName, mimeType, sizeBytes) = inspectUri(context, uri)
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val container = ext == "pdf" || ext == "docx"
        val maxContainer = if (allowLocalTruncate && container) {
            // Random-access containers need a complete central directory. Do not exhaust the cache
            // when a provider reports a stale or unknown length.
            val available = (context.cacheDir.usableSpace - LOCAL_SAFE_SIZE_BYTES).coerceAtLeast(0L)
            minOf(sizeBytes.takeIf { it > 0 } ?: available, available)
        } else LOCAL_SAFE_SIZE_BYTES
        val suffix = ext.filter { it.isLetterOrDigit() }.take(12).ifBlank { "tmp" }
        val staged = try {
            File.createTempFile("kb_import_", ".$suffix", context.cacheDir)
        } catch (_: IOException) {
            return@withContext KnowledgeConversionOutcome.Failed("无法读取所选文件，请确认文件权限有效")
        }
        try {
            val copied = stageDocument(staged, maxContainer + 1) { context.contentResolver.openInputStream(uri) }
            if (!copied || (allowLocalTruncate && container &&
                    (staged.length() > maxContainer || sizeBytes > staged.length()))) {
                return@withContext KnowledgeConversionOutcome.Failed("无法读取所选文件，请确认文件权限有效")
            }
            val actualSize = staged.length().coerceAtLeast(sizeBytes)
            if (staged.length() <= 0L) {
                return@withContext KnowledgeConversionOutcome.Failed("文件内容为空")
            }
            if (actualSize > LOCAL_SAFE_SIZE_BYTES && !allowLocalTruncate) {
                val suggested = suggestedPackFor(ext)
                return@withContext KnowledgeConversionOutcome.NeedsCloudConsent(
                    fileName = displayName,
                    fileSizeBytes = actualSize,
                    reason = "文件体积为 ${"%.1f".format(actualSize / (1024.0 * 1024.0))} MB，超过本地一次性安全上限（16 MB）。可选择本地截断导入前段，或由你明确决定是否授权云端解析。",
                    suggestedPackId = suggested?.id,
                    suggestedPackName = suggested?.displayName,
                    canLocalTruncate = ext in plainExtensions || ext in htmlExtensions || ext == "pdf" || ext == "docx",
                )
            }
            convertLocalFile(context, staged, displayName, ext, mimeType, allowLocalTruncate)
        } finally {
            staged.delete()
        }
    }

    fun htmlToCleanMarkdown(html: String, baseUrl: String = ""): Pair<String, String> {
        val doc = Jsoup.parse(html, baseUrl)
        val title = doc.title().trim().ifBlank {
            doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { "网页文档" }
        }
        doc.select("script, style, nav, footer, aside, noscript, iframe, svg, form, .advertisement, .ads").remove()
        val mainRoot = doc.selectFirst("article")
            ?: doc.selectFirst("main")
            ?: doc.selectFirst("[role=main]")
            ?: doc.body()
            ?: return title to ""

        val out = StringBuilder()
        val pending = ArrayDeque<Element>()
        pending.addLast(mainRoot)
        while (pending.isNotEmpty() && out.length < LOCAL_MAX_OUTPUT_CHARS) {
            val el = pending.removeLast()
            when (el.tagName().lowercase()) {
                "h1" -> appendBlock(out, "# ${el.text().trim()}")
                "h2" -> appendBlock(out, "## ${el.text().trim()}")
                "h3" -> appendBlock(out, "### ${el.text().trim()}")
                "h4", "h5", "h6" -> appendBlock(out, "#### ${el.text().trim()}")
                "pre" -> appendBlock(out, "```\n${el.text().trimEnd()}\n```")
                "blockquote" -> {
                    val text = el.text().trim()
                    if (text.isNotEmpty()) appendBlock(out, "> $text")
                }
                "li" -> {
                    val text = el.text().trim()
                    if (text.isNotEmpty()) out.append("- ").append(text).append('\n')
                }
                "p" -> {
                    val text = el.text().trim()
                    if (text.isNotEmpty()) appendBlock(out, text)
                }
                "tr" -> {
                    val cells = el.select("th, td").map { it.text().trim().replace("|", "\\|") }
                    if (cells.isNotEmpty()) out.append("| ").append(cells.joinToString(" | ")).append(" |\n")
                }
                else -> {
                    if (el.children().isEmpty()) {
                        val text = el.ownText().trim()
                        if (text.length >= 16) appendBlock(out, text)
                    } else {
                        el.children().asReversed().forEach(pending::addLast)
                    }
                }
            }
        }
        val cleaned = out.toString().replace(Regex("\n{3,}"), "\n\n").trim()
        val fallback = if (cleaned.length < 40) mainRoot.text().trim() else cleaned
        return title to fallback.take(LOCAL_MAX_OUTPUT_CHARS)
    }

    private fun appendBlock(out: StringBuilder, text: String) {
        if (text.isBlank()) return
        if (out.isNotEmpty() && !out.endsWith("\n\n")) {
            if (!out.endsWith("\n")) out.append('\n')
            out.append('\n')
        }
        out.append(text).append("\n\n")
    }

    private suspend fun convertLocalFile(
        context: Context,
        file: File,
        displayName: String,
        ext: String,
        mimeType: String,
        allowLocalTruncate: Boolean,
    ): KnowledgeConversionOutcome {
        val baseTitle = displayName.substringBeforeLast('.').ifBlank { displayName }
        return when {
            ext in htmlExtensions || mimeType.substringBefore(';').equals("text/html", true) -> {
                val raw = file.bufferedReader().use { it.readPrefix(MAX_WEB_CHARS) }
                val (t, md) = htmlToCleanMarkdown(raw)
                KnowledgeConversionOutcome.Ready(t.ifBlank { baseTitle }, md, "local_native", "text/markdown")
            }
            ext in plainExtensions || mimeType.startsWith("text/") -> {
                val raw = file.bufferedReader().use { it.readPrefix(LOCAL_MAX_OUTPUT_CHARS) }
                val md = if (ext == "csv" || ext == "tsv") csvToMarkdown(raw, if (ext == "tsv") '\t' else ',')
                else if (ext in setOf("json", "yaml", "yml", "xml", "kt", "java", "py", "js", "ts", "go", "rs", "sh", "sql")) {
                    "# $baseTitle\n\n```$ext\n${raw.trim()}\n```"
                } else {
                    raw.trim()
                }
                KnowledgeConversionOutcome.Ready(baseTitle, md.take(LOCAL_MAX_OUTPUT_CHARS), "local_native", mimeType)
            }
            ext == "docx" -> {
                val job = currentCoroutineContext()
                val md = try {
                    docxToMarkdown(file) { job.ensureActive() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    try {
                        NotepadDocumentText.extract(file) { job.ensureActive() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        return KnowledgeConversionOutcome.Failed("DOCX 本地解析失败：${err.message ?: "格式异常"}")
                    }
                }
                if (md.isBlank()) KnowledgeConversionOutcome.Failed("DOCX 中没有可提取的正文文字")
                else KnowledgeConversionOutcome.Ready(baseTitle, "# $baseTitle\n\n$md".take(LOCAL_MAX_OUTPUT_CHARS), "local_native", "text/markdown")
            }
            ext == "pdf" -> convertPdfLocally(context, file, baseTitle, displayName, allowLocalTruncate)
            ext in officePackExtensions -> convertViaLinuxPackOrPrompt(
                context = context,
                file = file,
                baseTitle = baseTitle,
                displayName = displayName,
                preferredPack = LinuxCapabilityCatalog.OFFICE_MODERN,
                fallbackPack = LinuxCapabilityCatalog.DOC_CONVERT,
                commandBuilder = { guestPath ->
                    "if [ -x ${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/markitdown ]; then " +
                        "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/markitdown \"$guestPath\"; " +
                        "elif command -v pandoc >/dev/null 2>&1; then pandoc \"$guestPath\" -t gfm; else exit 42; fi"
                },
            )
            ext in imageOcrExtensions || mimeType.startsWith("image/") -> convertImageLocally(
                context = context,
                file = file,
                baseTitle = baseTitle,
                displayName = displayName,
                ext = ext,
            )
            else -> KnowledgeConversionOutcome.Failed("暂不支持直接解析 .$ext 格式，建议先转为 Markdown / PDF / DOCX / TXT。")
        }
    }

    private fun suggestedPackFor(ext: String): LinuxPackageProfile? = when {
        ext == "pdf" -> LinuxCapabilityCatalog.PDF
        ext in officePackExtensions -> LinuxCapabilityCatalog.OFFICE_MODERN
        ext in imageOcrExtensions -> LinuxCapabilityCatalog.OCR
        else -> null
    }

    private fun inspectUri(context: Context, uri: Uri): Triple<String, String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "document"
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) c.getString(nameIdx)?.takeIf(String::isNotBlank)?.let { name = it }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
        }
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty().ifBlank { "application/octet-stream" }
        return Triple(name, mime, size)
    }
}
