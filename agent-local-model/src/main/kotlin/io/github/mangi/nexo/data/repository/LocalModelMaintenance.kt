package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.model.mnn.MnnModelPackage
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun LocalModelStore.removeArtifact(context: Context, recordId: String) = withContext(Dispatchers.IO) {
    init(context)
    val removed = withCatalogWrite(context) {
        val current = readCatalog(context)
        val record = current.models.firstOrNull { it.id == recordId } ?: return@withCatalogWrite null
        val updated = current.copy(models = current.models.filterNot { it.id == recordId })
        val file = artifactFile(context, record)
        val shared = updated.models.any { it.fileName == record.fileName }
        if (!shared && file.exists()) {
            if (file.isDirectory) LocalModelFiles.checkTree(file)
            val trash = LocalModelFiles.child(downloadDirectory(context), "${UUID.randomUUID()}.removed")
            moveWithRollback(file, trash) { writeCatalog(context, updated) }
            if (!trash.deleteRecursively()) {
                AndroidAgentLogger.warn("Could not remove retired local artifact")
            }
        } else {
            writeCatalog(context, updated)
        }
        mutableModels.value = updated.models.sortedByDescending { it.installedAt }
        record
    } ?: return@withContext
    if (transfer.tryLock()) {
        try {
            if (download.value.let { it.id != recordId || it.stage !in activeStages }) {
                LocalModelFiles.child(downloadDirectory(context), "$recordId.part").delete()
                partMetaFile(context, recordId).delete()
            }
        } finally {
            transfer.unlock()
        }
    }
    val boundProvider = removed.boundProviderId
    val boundSelection = removed.boundModelSelectionId
    if (boundProvider != null && boundSelection != null) {
        providers.deleteModel(boundProvider, boundSelection)
    }
}

internal suspend fun LocalModelStore.verifyArtifact(recordId: String): LocalModelRecord = withContext(Dispatchers.IO) {
    val context = requireContext()
    val record = mutableModels.value.firstOrNull { it.id == recordId }
        ?: throw IllegalArgumentException("本地模型记录不存在")
    val file = artifactFile(context, record)
    val directoryModel = record.format == LocalModelFormat.MNN || record.format == LocalModelFormat.ONNX && file.isDirectory
    require(if (directoryModel) file.isDirectory else file.isFile) {
        "模型${if (record.format == LocalModelFormat.MNN) "目录" else "文件"}已丢失，请重新导入或下载"
    }
    val actualSize = if (directoryModel) {
        LocalModelFiles.checkTree(file)
        MnnModelPackage.directorySize(file)
    } else {
        file.length()
    }
    require(actualSize == record.sizeBytes) { "模型文件大小与记录不一致" }
    val sha = if (directoryModel) {
        val job = currentCoroutineContext()
        MnnModelPackage.sha256(file) { job.ensureActive() }
    } else {
        cancellableSha(file)
    }
    require(sha.equals(record.sha256, ignoreCase = true)) { "模型文件 SHA-256 校验失败" }
    if (record.format == LocalModelFormat.MNN) {
        require(MnnModelPackage.isModelDirectory(file)) { "MNN 模型目录不完整" }
    } else {
        if (record.format == LocalModelFormat.ONNX && file.isDirectory) requireNotNull(archives.speechOutputsAudio(file))
        else validateArtifact(file, record.format)
    }
    currentCoroutineContext().ensureActive()
    mutateRecord(record.id) {
        check(record.sha256 == it.sha256 && record.fileName == it.fileName)
        it.copy(lastVerifiedAt = System.currentTimeMillis())
    }
}

/** 清理不属于当前任务的 .part/.meta，以及写索引时中断留下的临时文件。 */
internal fun LocalModelStore.cleanupStaleDownloads(context: Context) {
    val state = download.value
    val keepId = state.id.takeIf { state.stage in activeStages }
    val cutoff = System.currentTimeMillis() - STALE_PART_RETENTION_MS
    downloadDirectory(context).listFiles()?.forEach { file ->
        val name = file.name
        if (!name.endsWith(".part") && !name.endsWith(PART_META_SUFFIX)) return@forEach
        if (keepId != null && name.startsWith(keepId)) return@forEach
        if (file.lastModified() < cutoff) file.delete()
    }
    val tempIndex = dataDirectory(context).resolve("$INDEX_FILE.tmp")
    if (tempIndex.isFile && tempIndex.lastModified() < cutoff) tempIndex.delete()
}

internal fun validateArtifactOrDelete(file: File, format: LocalModelFormat, meta: File?) {
    try {
        validateArtifact(file, format)
    } catch (failure: Exception) {
        failure.rethrowStop()
        file.delete()
        meta?.delete()
        throw LocalModelException(
            failure.message ?: "模型文件格式校验失败，临时文件已清理",
            cause = failure,
        )
    }
}

private fun validateArtifact(file: File, format: LocalModelFormat) {
    require(file.isFile && file.length() > 0) { "模型文件为空或不存在" }
    val prefix = ByteArray(minOf(file.length(), 512L).toInt())
    FileInputStream(file).use { input -> require(input.read(prefix) > 0) { "模型文件头不完整" } }
    // 模型库登录页/错误页常被直接存成 .gguf/.litertlm，扩展名对了内容却是 HTML。
    require(!looksLikeTextPayload(prefix)) { "文件内容是网页或文本，而不是模型二进制" }
    if (format == LocalModelFormat.GGUF) {
        require(prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "GGUF") {
            "文件扩展名为 GGUF，但文件头无效"
        }
        io.github.mangi.nexo.agent.model.AgentModelGgufModelMetadata.inspect(file).validateTextRuntime()
    }
    if (format == LocalModelFormat.LITERT_LM) {
        require(prefix.size >= 8 && String(prefix, 0, 8, Charsets.US_ASCII) == "LITERTLM") {
            "文件扩展名为 LiteRT-LM，但文件头无效"
        }
    }
    if (format == LocalModelFormat.TASK) {
        require(prefix.size >= 2 && prefix[0] == 0x50.toByte() && prefix[1] == 0x4B.toByte()) {
            "TASK 模型包不是有效 ZIP 容器"
        }
    }
}
