package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.core.text.HtmlCompat
import io.github.mangi.nexo.agent.device.AgentFileReferenceGateway
import io.github.mangi.nexo.agent.device.BoundedFileCopy
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ClipboardPastePayload(
    val textParts: List<String> = emptyList(),
    val imageUris: List<String> = emptyList(),
    val fileUris: List<String> = emptyList(),
    val hasHtmlFallbackOnly: Boolean = false,
) {
    val hasAttachments: Boolean get() = imageUris.isNotEmpty() || fileUris.isNotEmpty()
    val hasText: Boolean get() = textParts.any { it.isNotEmpty() }
    val isEmpty: Boolean get() = !hasAttachments && !hasText
    fun combinedText(): String = textParts.filter { it.isNotEmpty() }.joinToString("\n")
}

private val CLIPBOARD_IMAGE_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif",
)
private const val MAX_CLIPBOARD_IMAGE_STAGE_BYTES = 24L * 1024 * 1024
private const val MAX_CLIPBOARD_FILE_STAGE_BYTES = 64L * 1024 * 1024

internal fun extractClipboardPastePayload(
    context: Context,
    clipData: ClipData,
): ClipboardPastePayload {
    val textParts = mutableListOf<String>()
    val imageUris = mutableListOf<String>()
    val fileUris = mutableListOf<String>()
    var hasHtmlFallbackOnly = false
    val description = clipData.description
    val singleItem = clipData.itemCount == 1

    for (index in 0 until clipData.itemCount) {
        val item = clipData.getItemAt(index)
        val uri = item.uri
        if (uri != null) {
            val rawUri = uri.toString()
            if (isClipboardImageUri(context, uri, description, singleItem)) {
                imageUris += rawUri
            } else {
                fileUris += rawUri
            }
            val caption = item.text?.toString()?.trim().orEmpty()
            if (caption.isNotEmpty() && caption != rawUri) {
                textParts += caption
            }
            continue
        }

        val plainText = item.text?.toString()
        val rawText = if (!plainText.isNullOrEmpty()) {
            plainText
        } else {
            val html = item.htmlText
            if (!html.isNullOrBlank()) {
                val stripped = HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT)
                    .toString()
                    .trimEnd('\n')
                if (stripped.isNotEmpty()) {
                    hasHtmlFallbackOnly = true
                    stripped
                } else {
                    null
                }
            } else {
                null
            }
        }
        if (rawText.isNullOrEmpty()) continue

        val trimmed = rawText.trim()
        if (trimmed.startsWith("data:image/", ignoreCase = true) && trimmed.contains(";base64,", ignoreCase = true)) {
            imageUris += trimmed
        } else if (trimmed.startsWith("file:///", ignoreCase = true) && !trimmed.contains('\n')) {
            val parsed = Uri.parse(trimmed)
            if (isClipboardImageUri(context, parsed, description, singleItem)) {
                imageUris += trimmed
            } else {
                fileUris += trimmed
            }
        } else {
            textParts += rawText
        }
    }

    return ClipboardPastePayload(
        textParts = textParts,
        imageUris = imageUris.distinct(),
        fileUris = fileUris.distinct(),
        hasHtmlFallbackOnly = hasHtmlFallbackOnly,
    )
}

private fun isClipboardImageUri(
    context: Context,
    uri: Uri,
    description: ClipDescription?,
    singleItem: Boolean,
): Boolean {
    val resolverType = if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
        runCatching { context.contentResolver.getType(uri) }.getOrNull()
    } else {
        null
    }
    if (!resolverType.isNullOrBlank() && resolverType != "*/*" && resolverType != "application/octet-stream") {
        return resolverType.startsWith("image/", ignoreCase = true)
    }

    val displayName = if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
        queryClipboardDisplayName(context, uri)
    } else {
        null
    }
    val candidateName = displayName ?: uri.lastPathSegment ?: uri.path.orEmpty()
    val ext = candidateName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (ext in CLIPBOARD_IMAGE_EXTENSIONS) return true
    if (ext.isNotEmpty() && ext.length <= 8) return false

    if (description != null && description.hasMimeType("image/*")) {
        return singleItem || resolverType.isNullOrBlank() || resolverType == "application/octet-stream"
    }
    return false
}

private fun queryClipboardDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
    }
}.getOrNull()

internal fun insertPastedText(
    state: TextFieldState,
    text: String,
    maxLength: Int?,
    onUserEdit: () -> Unit,
) {
    if (text.isEmpty()) return
    state.edit {
        val sel = selection
        val start = sel.min.coerceIn(0, length)
        val end = sel.max.coerceIn(start, length)
        val clipped = if (maxLength != null) {
            val remaining = (maxLength - (length - (end - start))).coerceAtLeast(0)
            text.take(remaining)
        } else {
            text
        }
        if (clipped.isNotEmpty()) {
            replace(start, end, clipped)
            selection = TextRange(start + clipped.length)
        }
    }
    onUserEdit()
}

internal fun stageTransientPasteUri(
    context: Context,
    rawUri: String,
    isImage: Boolean,
): String {
    if (rawUri.startsWith("data:image/", ignoreCase = true) || rawUri.startsWith("file:", ignoreCase = true)) {
        return rawUri
    }
    val uri = Uri.parse(rawUri)
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return rawUri
    val resolver = context.contentResolver
    val mime = runCatching { resolver.getType(uri) }.getOrNull()
    val rawName = queryClipboardDisplayName(context, uri)
        ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank)
    val safeName = AgentFileReferenceGateway.safeImportName(
        name = rawName ?: if (isImage) "pasted-image" else "pasted-file",
        mimeType = mime ?: if (isImage) "image/png" else null,
    )
    val baseDir = if (isImage) {
        File(context.cacheDir, "clipboard-paste/${UUID.randomUUID()}")
    } else {
        File(TerminalPrivateStorage.workspace(context.filesDir), "imports/clip-${UUID.randomUUID()}")
    }
    val dest = File(baseDir, safeName)
    var ok = false
    return try {
        if (!baseDir.mkdirs() && !baseDir.isDirectory) return rawUri
        val input = runCatching { resolver.openInputStream(uri) }.getOrNull()
            ?: runCatching {
                resolver.openTypedAssetFileDescriptor(uri, if (isImage) "image/*" else "*/*", null)
                    ?.createInputStream()
            }.getOrNull()
            ?: runCatching {
                resolver.openFileDescriptor(uri, "r")?.let { pfd ->
                    ParcelFileDescriptor.AutoCloseInputStream(pfd)
                }
            }.getOrNull()
            ?: return rawUri
        val limit = if (isImage) MAX_CLIPBOARD_IMAGE_STAGE_BYTES else MAX_CLIPBOARD_FILE_STAGE_BYTES
        input.use { src ->
            dest.outputStream().use { out ->
                BoundedFileCopy.copy(src, out, limit)
            }
        }
        ok = dest.isFile && dest.length() > 0L
        if (ok) Uri.fromFile(dest).toString() else rawUri
    } catch (_: Exception) {
        rawUri
    } finally {
        if (!ok) runCatching { baseDir.deleteRecursively() }
    }
}

private fun dispatchClipboardAttachments(
    context: Context,
    scope: CoroutineScope,
    payload: ClipboardPastePayload,
    inputContentInfo: InputContentInfo?,
    onPasteAttachments: (images: List<String>, files: List<String>) -> Unit,
) {
    val appCtx = context.applicationContext
    val permissionGranted = runCatching {
        inputContentInfo?.requestPermission()
        inputContentInfo != null
    }.getOrDefault(false)
    scope.launch {
        try {
            val (stagedImages, stagedFiles) = withContext(Dispatchers.IO) {
                val imgs = payload.imageUris.map { stageTransientPasteUri(appCtx, it, isImage = true) }
                val fls = payload.fileUris.map { stageTransientPasteUri(appCtx, it, isImage = false) }
                imgs to fls
            }
            if (stagedImages.isNotEmpty() || stagedFiles.isNotEmpty()) {
                onPasteAttachments(stagedImages, stagedFiles)
            }
        } finally {
            if (permissionGranted) {
                runCatching { inputContentInfo?.releasePermission() }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Suppress("DEPRECATION")
private fun extractInputContentInfo(content: TransferableContent): InputContentInfo? {
    val extras = content.platformTransferableContent?.extras ?: return null
    val keys = listOf(
        "androidx.core.view.inputmethod.InputConnectionCompat.CONTENT_INFO",
        "android.support.v13.view.inputmethod.InputConnectionCompat.CONTENT_INFO",
    )
    for (key in keys) {
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelable(key, InputContentInfo::class.java)
            } else {
                extras.getParcelable(key)
            }
        }.getOrNull()
        if (info != null) return info
    }
    return null
}

@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.composerPasteReceiver(
    context: Context,
    scope: CoroutineScope,
    state: TextFieldState,
    enabled: Boolean,
    maxLength: Int?,
    onUserEdit: () -> Unit,
    onPasteAttachments: ((images: List<String>, files: List<String>) -> Unit)?,
): Modifier {
    if (!enabled) return this
    val listener = ReceiveContentListener { transferable ->
        val payload = extractClipboardPastePayload(context, transferable.clipEntry.clipData)
        if (!payload.hasAttachments) {
            if (payload.hasHtmlFallbackOnly && payload.hasText) {
                insertPastedText(state, payload.combinedText(), maxLength, onUserEdit)
                return@ReceiveContentListener null
            }
            return@ReceiveContentListener transferable
        }
        if (payload.hasText) {
            insertPastedText(state, payload.combinedText(), maxLength, onUserEdit)
        }
        val attachHandler = onPasteAttachments
        if (attachHandler != null) {
            val info = extractInputContentInfo(transferable)
            dispatchClipboardAttachments(context, scope, payload, info, attachHandler)
        }
        null
    }
    return this
        .contentReceiver(listener)
        .onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.isCtrlPressed && event.key == Key.V && onPasteAttachments != null) {
                val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = runCatching { manager?.primaryClip }.getOrNull()
                if (clip != null) {
                    val payload = extractClipboardPastePayload(context, clip)
                    if (payload.hasAttachments || payload.hasHtmlFallbackOnly) {
                        if (payload.hasText) {
                            insertPastedText(state, payload.combinedText(), maxLength, onUserEdit)
                        }
                        if (payload.hasAttachments) {
                            dispatchClipboardAttachments(context, scope, payload, null, onPasteAttachments)
                        }
                        return@onPreviewKeyEvent true
                    }
                }
            }
            false
        }
}

internal fun pasteFromSystemClipboard(
    context: Context,
    scope: CoroutineScope,
    state: TextFieldState,
    maxLength: Int?,
    onUserEdit: () -> Unit,
    onPasteAttachments: ((images: List<String>, files: List<String>) -> Unit)?,
) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = runCatching { manager?.primaryClip }.getOrNull()
    if (clip == null || clip.itemCount == 0) {
        NexoNotice.show(context, "剪贴板暂无可粘贴内容", NexoNotice.SHORT)
        return
    }
    val payload = extractClipboardPastePayload(context, clip)
    if (payload.isEmpty) {
        NexoNotice.show(context, "剪贴板暂无可粘贴内容", NexoNotice.SHORT)
        return
    }
    if (payload.hasText) {
        insertPastedText(state, payload.combinedText(), maxLength, onUserEdit)
    }
    if (payload.hasAttachments && onPasteAttachments != null) {
        dispatchClipboardAttachments(context, scope, payload, null, onPasteAttachments)
    }
}
