package io.github.mangi.nexo.data.repository

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import io.github.mangi.nexo.agent.model.mnn.MnnModelPackage
import io.github.mangi.nexo.core.StoragePressure
import io.github.mangi.nexo.data.model.Model
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun LocalModelStore.importFile(context: Context, uri: Uri): LocalModelRecord = withContext(Dispatchers.IO) {
    init(context)
    val appContext = context.applicationContext
    val resolver = appContext.contentResolver
    val fileName = queryDisplayName(appContext, uri)?.trim().orEmpty()
    if (LocalModelFiles.isArchive(fileName)) {
        return@withContext importMnnZipUri(appContext, uri, fileName)
    }
    val format = LocalModelFormat.fromFileName(fileName) ?: throw LocalModelException(
        if (fileName.isBlank()) {
            "无法确定所选文件的名称与格式，请改从文件管理器直接选择模型文件"
        } else {
            "不支持该模型文件格式（$fileName）。可导入 " +
                LocalModelFormat.supportedExtensions.sorted().joinToString(", ")
        },
    )
    val id = UUID.randomUUID().toString()
    val part = LocalModelFiles.child(downloadDirectory(appContext), "$id.part")
    val meta = partMetaFile(appContext, id)
    val size = try {
        resolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "无法读取所选模型文件" }
            copyLimited(input, part, availableArtifactBudget(appContext))
        }
    } catch (failure: Exception) {
        part.delete()
        meta.delete()
        throw failure
    }
    try {
        val sha = cancellableSha(part)
        validateArtifactOrDelete(part, format, meta)
        installArtifact(
            context = appContext,
            id = id,
            displayName = fileName.substringBeforeLast('.'),
            sourceName = fileName,
            format = format,
            part = part,
            sizeBytes = size,
            sha256 = sha,
            sourceUrl = uri.toString(),
            license = null,
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf(Model.TEXT_MODALITY),
        )
    } catch (failure: Exception) {
        part.delete()
        meta.delete()
        throw failure
    }
}

/**
 * Imports a zipped MNN repository. MNN LLMs are directory packages, so a lone `llm.mnn` file is
 * never accepted. Extraction is bounded and rejects archive paths outside the staging directory.
 */
private suspend fun LocalModelStore.importMnnZipUri(context: Context, uri: Uri, fileName: String): LocalModelRecord {
    val id = UUID.randomUUID().toString()
    val archive = LocalModelFiles.child(downloadDirectory(context), "$id.mnn.zip")
    val unpack = LocalModelFiles.child(downloadDirectory(context), "$id.mnn-unpack")
    try {
        val bytes = context.contentResolver.openInputStream(uri).use { source ->
            requireNotNull(source) { "无法读取 MNN 模型压缩包" }
            copyLimited(source, archive, availableArtifactBudget(context))
        }
        if (bytes <= 0) throw LocalModelException("MNN 模型压缩包为空")
        val importContext = currentCoroutineContext()
        val modelRoot = FileInputStream(archive).use { input ->
            archives.extract(
                input = input,
                name = fileName,
                target = unpack,
                maxBytes = availableArtifactBudget(context),
                checkActive = { importContext.ensureActive() },
            )
        }
        archives.speechOutputsAudio(modelRoot)?.let { tts ->
            return installSpeechDirectory(context, id, fileName.substringBefore('.'), modelRoot, tts, uri.toString(), archiveSha256 = cancellableSha(archive))
        }
        val size = MnnModelPackage.directorySize(modelRoot)
        val sha = MnnModelPackage.sha256(modelRoot) { importContext.ensureActive() }
        return installMnnDirectory(
            context = context,
            id = id,
            displayName = fileName.removeSuffix(".zip").ifBlank { modelRoot.name },
            sourceDirectory = modelRoot,
            sourceName = fileName,
            sizeBytes = size,
            sha256 = sha,
            sourceUrl = uri.toString(),
        )
    } catch (failure: Exception) {
        failure.rethrowStop()
        throw if (failure is LocalModelException) failure else LocalModelException(
            failure.message ?: "MNN 模型压缩包导入失败",
            cause = failure,
        )
    } finally {
        archive.delete()
        unpack.deleteRecursively()
    }
}

/** Imports an MNN model selected through Android's Storage Access Framework tree picker. */
internal suspend fun LocalModelStore.importTree(context: Context, treeUri: Uri): LocalModelRecord = withContext(Dispatchers.IO) {
    init(context)
    val appContext = context.applicationContext
    val id = UUID.randomUUID().toString()
    val staging = LocalModelFiles.child(downloadDirectory(appContext), "$id.mnn-tree")
    try {
        val rootDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
        copyDocumentDirectory(
            context = appContext,
            treeUri = treeUri,
            documentId = rootDocumentId,
            target = staging,
            maxBytes = availableArtifactBudget(appContext),
        )
        val importContext = currentCoroutineContext()
        archives.speechDirectory(staging) { importContext.ensureActive() }?.let { root ->
            return@withContext installSpeechDirectory(appContext, id,
                documentDisplayName(appContext, treeUri, rootDocumentId) ?: root.name,
                root, requireNotNull(archives.speechOutputsAudio(root)), treeUri.toString())
        }
        val root = MnnModelPackage.findModelRoot(staging)
            ?: throw LocalModelException(
                "MNN 文件夹不完整：需要 config.json、llm.mnn 及权重/tokenizer 文件",
            )
        val displayName = documentDisplayName(appContext, treeUri, rootDocumentId)
            ?.ifBlank { root.name }
            ?: root.name
        installMnnDirectory(
            context = appContext,
            id = id,
            displayName = displayName,
            sourceDirectory = root,
            sourceName = displayName,
            sizeBytes = MnnModelPackage.directorySize(root),
            sha256 = MnnModelPackage.sha256(root) { importContext.ensureActive() },
            sourceUrl = treeUri.toString(),
        )
    } finally {
        staging.deleteRecursively()
    }
}

private suspend fun LocalModelStore.copyDocumentDirectory(
    context: Context,
    treeUri: Uri,
    documentId: String,
    target: File,
    maxBytes: Long,
) {
    val resolver = context.contentResolver
    var total = 0L
    var itemCount = 0
    val visited = mutableSetOf<String>()
    val queue = ArrayDeque<Pair<String, File>>()
    queue += documentId to target
    while (queue.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val names = hashSetOf<String>()
        val (parentId, parentTarget) = queue.removeFirst()
        require(visited.add(parentId)) { "MNN 文件夹包含循环目录" }
        parentTarget.mkdirs()
        resolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId),
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val typeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                itemCount++
                require(itemCount <= MAX_MNN_TREE_ITEMS) { "MNN 模型文件夹项目数过多" }
                val childId = cursor.getString(idIndex)
                val childName = safeMnnPathSegment(cursor.getString(nameIndex).orEmpty())
                require(names.add(childName)) { "MNN 文件夹包含重复文件名" }
                val childTarget = LocalModelFiles.child(parentTarget, childName)
                val mime = cursor.getString(typeIndex).orEmpty()
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    queue += childId to childTarget
                } else {
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    childTarget.parentFile?.mkdirs()
                    val copied = resolver.openInputStream(childUri).use { input ->
                        requireNotNull(input) { "无法读取 MNN 模型文件：$childName" }
                        copyLimitedToStream(input, childTarget, maxBytes - total)
                    }
                    total += copied
                }
            }
        } ?: throw LocalModelException("无法读取所选 MNN 模型文件夹")
    }
}

private fun LocalModelStore.safeMnnPathSegment(raw: String): String {
    val name = raw.trim().replace('/', '_').replace('\\', '_')
    require(name.isNotEmpty() && name != "." && name != "..") { "MNN 文件夹包含无效文件名" }
    return name
}

private fun LocalModelStore.documentDisplayName(context: Context, treeUri: Uri, documentId: String): String? =
    runCatching {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        context.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.onFailure { (it as? Exception)?.rethrowStop() }.getOrNull()

private suspend fun LocalModelStore.copyLimited(input: InputStream, target: File, maxBytes: Long): Long {
    target.parentFile?.mkdirs()
    return copyLimitedToStream(input, target, maxBytes)
}

private suspend fun LocalModelStore.copyLimitedToStream(input: InputStream, target: File, maxBytes: Long): Long {
    require(maxBytes >= 0) { "MNN 模型超过 8 GiB 安全上限" }
    StoragePressure.beforeWrite(target.parentFile)
    var written = 0L
    FileOutputStream(target).use { fileOutput ->
        BufferedOutputStream(fileOutput).use { output ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                written += read
                if (written > maxBytes) throw LocalModelException("模型文件超过 8 GiB 安全上限")
                output.write(buffer, 0, read)
            }
            output.flush()
            fileOutput.fd.sync()
        }
    }
    return written
}

private fun LocalModelStore.queryDisplayName(context: Context, uri: Uri): String? {
    // 部分 SAF 提供方会抛异常或缺少 DISPLAY_NAME 列，这里统一降级为“未知文件名”。
    return runCatching {
        var cursor: Cursor? = null
        try {
            cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor?.moveToFirst() == true && cursor.columnCount > 0) cursor.getString(0) else null
        } finally {
            cursor?.close()
        }
    }.onFailure { (it as? Exception)?.rethrowStop() }.getOrNull()
}
