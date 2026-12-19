package io.github.mangi.nexo.agent.memory.kb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.RequiresApi
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import io.github.mangi.nexo.agent.terminal.LinuxCapabilityCatalog
import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal suspend fun convertPdfLocally(
    context: Context,
    file: File,
    baseTitle: String,
    displayName: String,
    allowLocalTruncate: Boolean,
): KnowledgeConversionOutcome {
    // 1. Prefer installed local Linux PDF/Office pack (`pdftotext` or `markitdown`) for highest fidelity.
    val linuxResult = tryConvertInLinuxIfInstalled(
        context = context,
        file = file,
        packs = listOf(LinuxCapabilityCatalog.OFFICE_MODERN, LinuxCapabilityCatalog.DOC_CONVERT, LinuxCapabilityCatalog.PDF),
        commandBuilder = { guestPath ->
            "if [ -x ${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/markitdown ]; then " +
                "${ProotCommandBuilder.DEFAULT_GLOBAL_VENV}/bin/markitdown \"$guestPath\"; " +
                "elif command -v pdftotext >/dev/null 2>&1; then pdftotext -layout \"$guestPath\" -; else exit 42; fi"
        },
    )
    if (!linuxResult.isNullOrBlank()) {
        return KnowledgeConversionOutcome.Ready(
            title = baseTitle,
            markdown = "# $baseTitle\n\n${linuxResult.trim()}".take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS),
            conversionMode = "local_linux",
            mimeType = "text/markdown",
        )
    }

    // 2. Native Android 15+ PdfRenderer text extraction (zero cloud, zero extra packages).
    if (Build.VERSION.SDK_INT >= 35) {
        return extractPdfAndroid15(file, baseTitle, displayName, allowLocalTruncate)
    }

    // 3. Prompt user to install local Linux PDF pack (never silently send to cloud).
    return KnowledgeConversionOutcome.NeedsLocalPack(
        fileName = displayName,
        packId = LinuxCapabilityCatalog.PDF.id,
        packDisplayName = LinuxCapabilityCatalog.PDF.displayName,
        reason = "当前系统低于 Android 15，本地转换 PDF 需要安装「${LinuxCapabilityCatalog.PDF.displayName}」（Poppler / Pandoc）本地插件包。",
        canFallbackCloud = true,
    )
}

@RequiresApi(35)
private suspend fun extractPdfAndroid15(
    file: File,
    baseTitle: String,
    displayName: String,
    allowLocalTruncate: Boolean,
): KnowledgeConversionOutcome {
    val pfd = runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }
        .getOrElse { return KnowledgeConversionOutcome.Failed("无法打开 PDF 文件") }
    val renderer = try {
        PdfRenderer(pfd)
    } catch (e: Exception) {
        runCatching { pfd.close() }
        return KnowledgeConversionOutcome.Failed("PDF 损坏或受密码保护，无法本地读取")
    }
    return renderer.use { pdf ->
        val totalPages = pdf.pageCount
        if (totalPages <= 0) return KnowledgeConversionOutcome.Failed("PDF 不包含任何页面")
        if (totalPages > KnowledgeDocumentConverter.LOCAL_MAX_PDF_PAGES && !allowLocalTruncate) {
            return KnowledgeConversionOutcome.NeedsCloudConsent(
                fileName = displayName,
                fileSizeBytes = file.length(),
                reason = "该 PDF 共 $totalPages 页，超过本地快速转换上限（${KnowledgeDocumentConverter.LOCAL_MAX_PDF_PAGES} 页）。可选择仅本地提取前 ${KnowledgeDocumentConverter.LOCAL_MAX_PDF_PAGES} 页、安装本地文档转换插件，或由你决定是否使用云端模型解析。",
                suggestedPackId = LinuxCapabilityCatalog.PDF.id,
                suggestedPackName = LinuxCapabilityCatalog.PDF.displayName,
                canLocalTruncate = true,
            )
        }
        val limitPages = minOf(totalPages, KnowledgeDocumentConverter.LOCAL_MAX_PDF_PAGES)
        val sb = StringBuilder("# ").append(baseTitle).append("\n\n")
        var extractedChars = 0
        for (idx in 0 until limitPages) {
            currentCoroutineContext().ensureActive()
            pdf.openPage(idx).use { page ->
                val pageText = buildString {
                    for (part in page.textContents) {
                        append(part.text)
                        if (!part.text.endsWith("\n")) append('\n')
                    }
                }.trim()
                if (pageText.isNotEmpty()) {
                    sb.append("## 第 ").append(idx + 1).append(" 页\n\n")
                    sb.append(pageText).append("\n\n")
                    extractedChars += pageText.length
                }
            }
            if (sb.length >= KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS) break
        }
        if (extractedChars == 0) {
            // Fallback: render up to first 12 pages and run bundled offline Android ML Kit Chinese+Latin OCR.
            val ocrPages = minOf(totalPages, 12)
            val ocrSb = StringBuilder("# ").append(baseTitle).append("\n\n")
            var ocrChars = 0
            for (idx in 0 until ocrPages) {
                currentCoroutineContext().ensureActive()
                val pageText = pdf.openPage(idx).use { page ->
                    val scale = (1400f / maxOf(page.width, page.height).coerceAtLeast(1)).coerceIn(1f, 2.5f)
                    val w = (page.width * scale).toInt().coerceIn(320, 2200)
                    val h = (page.height * scale).toInt().coerceIn(320, 2800)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    try {
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        recognizeBitmapOffline(bmp)
                    } finally {
                        bmp.recycle()
                    }
                }
                if (!pageText.isNullOrBlank()) {
                    ocrSb.append("## 第 ").append(idx + 1).append(" 页（离线 OCR）\n\n")
                    ocrSb.append(pageText.trim()).append("\n\n")
                    ocrChars += pageText.length
                }
                if (ocrSb.length >= KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS) break
            }
            if (ocrChars > 0) {
                val note = if (totalPages > ocrPages) "扫描件已离线 OCR 识别前 $ocrPages / $totalPages 页" else "扫描件已完成本地离线 OCR 识别"
                return KnowledgeConversionOutcome.Ready(
                    title = baseTitle,
                    markdown = ocrSb.toString().take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS).trim(),
                    conversionMode = "local_android_ocr",
                    mimeType = "text/markdown",
                    truncatedNote = note,
                )
            }
            return KnowledgeConversionOutcome.NeedsLocalPack(
                fileName = displayName,
                packId = LinuxCapabilityCatalog.OCR.id,
                packDisplayName = LinuxCapabilityCatalog.OCR.displayName,
                reason = "该 PDF 似乎是纯图片扫描件（未检测到可选中文字层）。安装本地「${LinuxCapabilityCatalog.OCR.displayName}」（Tesseract 中英文）插件即可增强离线识别。",
                canFallbackCloud = true,
            )
        }
        val note = if (totalPages > limitPages) "已本地提取前 $limitPages / $totalPages 页" else null
        KnowledgeConversionOutcome.Ready(baseTitle, sb.toString().take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS).trim(), "local_native", "text/markdown", note)
    }
}

internal suspend fun convertImageLocally(
    context: Context,
    file: File,
    baseTitle: String,
    displayName: String,
    ext: String,
): KnowledgeConversionOutcome {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
    val width = bounds.outWidth
    val height = bounds.outHeight

    // 1. Built-in 100% offline Android ML Kit Chinese+Latin neural OCR (zero cloud, zero Linux required).
    val androidOcrText = recognizeImageFileOffline(file, width, height)
    if (!androidOcrText.isNullOrBlank()) {
        val md = buildString {
            append("# ").append(baseTitle).append("\n\n")
            if (width > 0 && height > 0) {
                append("> 图片离线文字识别（").append(displayName).append(" · ").append(width).append("×").append(height).append("）\n\n")
            }
            append(androidOcrText.trim())
        }.take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS)
        return KnowledgeConversionOutcome.Ready(
            title = baseTitle,
            markdown = md,
            conversionMode = "local_android_ocr",
            mimeType = "text/markdown",
        )
    }

    // 2. Fallback to installed local Linux Tesseract OCR pack if available.
    val linuxOcr = tryConvertInLinuxIfInstalled(
        context = context,
        file = file,
        packs = listOf(LinuxCapabilityCatalog.OCR),
        commandBuilder = { guestPath ->
            "if command -v tesseract >/dev/null 2>&1; then tesseract \"$guestPath\" stdout -l chi_sim+eng 2>/dev/null; else exit 42; fi"
        },
    )
    if (!linuxOcr.isNullOrBlank()) {
        return KnowledgeConversionOutcome.Ready(
            title = baseTitle,
            markdown = "# $baseTitle\n\n${linuxOcr.trim()}".take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS),
            conversionMode = "local_linux",
            mimeType = "text/markdown",
        )
    }

    // 3. Pure photo / graphic with no legible text: save clean structured image note instead of failing.
    val sizeKb = (file.length() / 1024L).coerceAtLeast(1L)
    val dimText = if (width > 0 && height > 0) "${width} × ${height} px" else "未知尺寸"
    val noteMd = buildString {
        append("# ").append(baseTitle).append("\n\n")
        append("- 文件名：`").append(displayName).append("`\n")
        append("- 格式：").append(ext.uppercase().ifBlank { "IMAGE" }).append('\n')
        append("- 分辨率：").append(dimText).append('\n')
        append("- 大小：").append(sizeKb).append(" KB\n\n")
        append("本地离线 OCR 未在该图片中检测到可识别文字；如需由多模态模型解读画面细节，可在对话中直接发送原图。")
    }
    return KnowledgeConversionOutcome.Ready(
        title = baseTitle,
        markdown = noteMd,
        conversionMode = "local_image_note",
        mimeType = "text/markdown",
        truncatedNote = "图片中未检测到明显文字，已作为图片记录入库",
    )
}

private suspend fun recognizeImageFileOffline(file: File, rawWidth: Int, rawHeight: Int): String? {
    val maxEdge = maxOf(rawWidth, rawHeight)
    var sampleSize = 1
    while (maxEdge > 0 && maxEdge / sampleSize > 2400) {
        sampleSize *= 2
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull() ?: return null
    return try {
        recognizeBitmapOffline(bitmap)
    } finally {
        bitmap.recycle()
    }
}

private suspend fun recognizeBitmapOffline(bitmap: Bitmap): String? {
    val recognizer = runCatching {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }.getOrNull() ?: return null
    return try {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = runInterruptible { Tasks.await(recognizer.process(image), 25, TimeUnit.SECONDS) }
        val blocks = result.textBlocks
            .map { it.text.trim() }
            .filter(String::isNotEmpty)
        if (blocks.isNotEmpty()) blocks.joinToString("\n\n") else result.text.trim().takeIf(String::isNotEmpty)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } finally {
        runCatching { recognizer.close() }
    }
}
