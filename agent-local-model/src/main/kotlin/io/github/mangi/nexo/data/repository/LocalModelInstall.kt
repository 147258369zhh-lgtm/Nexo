package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.model.mnn.MnnModelPackage
import io.github.mangi.nexo.data.model.Model
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun LocalModelStore.installMnnDirectory(
    context: Context,
    id: String,
    displayName: String,
    sourceDirectory: File,
    sourceName: String,
    sizeBytes: Long,
    sha256: String,
    sourceUrl: String?,
): LocalModelRecord {
    require(MnnModelPackage.isModelDirectory(sourceDirectory)) {
        "MNN 模型目录不完整：需要 config.json 与 llm.mnn"
    }
    MnnModelPackage.validateForRuntime(sourceDirectory)
    val folderBase = LocalModelFiles.safeFileName(
        "${sha256.take(16)}-${LocalModelFiles.safeFileName(displayName.ifBlank { sourceName.substringBeforeLast('.') })}-MNN",
    )
    val modalities = buildList {
        add(Model.TEXT_MODALITY)
        if (MnnModelPackage.hasVision(sourceDirectory)) add(Model.IMAGE_MODALITY)
    }
    val record = LocalModelRecord(
        id = id,
        displayName = displayName.trim().ifBlank { folderBase },
        fileName = folderBase,
        format = LocalModelFormat.MNN,
        sizeBytes = sizeBytes,
        sha256 = sha256.lowercase(),
        sourceUrl = sourceUrl,
        license = null,
        lastVerifiedAt = System.currentTimeMillis(),
        contextWindow = 8_192,
        inputModalities = modalities,
        outputModalities = listOf(Model.TEXT_MODALITY),
        serverModelId = folderBase,
        runtime = LocalModelRuntime.BUILT_IN_PENDING,
    )
    return commitArtifact(context, record, sourceDirectory)
}

internal suspend fun LocalModelStore.installSpeechDirectory(
    context: Context, id: String, displayName: String, root: File, tts: Boolean,
    sourceUrl: String?, license: String? = null, archiveSha256: String? = null,
): LocalModelRecord {
    val job = currentCoroutineContext()
    val hash = MnnModelPackage.sha256(root) { job.ensureActive() }
    val size = MnnModelPackage.directorySize(root)
    val fileName = LocalModelFiles.safeFileName("${hash.take(16)}-${root.name}")
    val record = LocalModelRecord(id = id, displayName = displayName.ifBlank { root.name }, fileName = fileName,
        format = LocalModelFormat.ONNX, sizeBytes = size, sha256 = hash, sourceUrl = sourceUrl, license = license, archiveSha256 = archiveSha256,
        runtime = LocalModelRuntime.BUILT_IN_PENDING,
        inputModalities = listOf(if (tts) "text" else "audio"),
        outputModalities = listOf(if (tts) "audio" else "text"))
    return commitArtifact(context, record, root)
}

internal suspend fun LocalModelStore.installArtifact(
    context: Context,
    id: String,
    displayName: String,
    sourceName: String,
    format: LocalModelFormat,
    part: File,
    sizeBytes: Long,
    sha256: String,
    sourceUrl: String?,
    license: String?,
    inputModalities: List<String>,
    outputModalities: List<String>,
): LocalModelRecord {
    val base = LocalModelFiles.safeFileName(sourceName)
    val safeFileName = LocalModelFiles.safeFileName("${sha256.take(16)}-$base")
    val record = LocalModelRecord(
        id = id,
        displayName = displayName.trim().ifBlank { sourceName.substringBeforeLast('.') },
        fileName = safeFileName,
        format = format,
        sizeBytes = sizeBytes,
        sha256 = sha256.lowercase(),
        sourceUrl = sourceUrl,
        license = license?.takeIf(String::isNotBlank),
        lastVerifiedAt = System.currentTimeMillis(),
        // The runtime profile can raise this later; 4K avoids turning a first load into an
        // avoidable KV-cache allocation failure on a phone.
        contextWindow = 8_192,
        inputModalities = inputModalities.ifEmpty { listOf(Model.TEXT_MODALITY) }.distinct(),
        outputModalities = outputModalities.ifEmpty { listOf(Model.TEXT_MODALITY) }.distinct(),
        serverModelId = sourceName.substringBeforeLast('.').ifBlank { sourceName },
        // LiteRT-LM and GGUF both have first-party in-process adapters. Other formats still
        // need a compatible external OpenAI service (or a future dedicated adapter).
        runtime = if (format in setOf(LocalModelFormat.LITERT_LM, LocalModelFormat.GGUF)) {
            LocalModelRuntime.BUILT_IN_PENDING
        } else {
            LocalModelRuntime.EXTERNAL_OPENAI_COMPATIBLE
        },
    )
    return commitArtifact(context, record, part)
}

internal suspend fun cancellableSha(file: File): String {
    val job = currentCoroutineContext()
    return LocalModelFiles.sha256(file) { job.ensureActive() }
}

private suspend fun LocalModelStore.commitArtifact(
    context: Context, incoming: LocalModelRecord, source: File,
): LocalModelRecord {
    val job = currentCoroutineContext()
    job.ensureActive()
    require(LocalModelFiles.validSegment(incoming.id))
    if (source.isDirectory) LocalModelFiles.checkTree(source)
    return withCatalogWrite(context) {
        job.ensureActive()
        val catalog = readCatalog(context)
        val old = catalog.models.firstOrNull {
            it.format == incoming.format && it.sha256.equals(incoming.sha256, ignoreCase = true)
        }
        val target = artifactFile(context, old ?: incoming)
        val record = if (old != null) {
            normalizePresetMetadata(old.copy(
                sourceUrl = old.sourceUrl?.takeIf(String::isNotBlank) ?: incoming.sourceUrl,
                license = old.license?.takeIf(String::isNotBlank) ?: incoming.license,
                archiveSha256 = incoming.archiveSha256 ?: old.archiveSha256,
                sizeBytes = incoming.sizeBytes,
            ))
        } else {
            require(catalog.models.none { it.id == incoming.id || it.fileName == incoming.fileName }) {
                "已存在同名但内容不同的模型，请先核对原文件"
            }
            normalizePresetMetadata(incoming)
        }
        val updated = catalog.copy(models = catalog.models.filterNot { it.id == record.id } + record)
        if (old != null && target.exists()) {
            val hash = if (target.isDirectory) {
                LocalModelFiles.checkTree(target)
                MnnModelPackage.sha256(target) { job.ensureActive() }
            } else {
                LocalModelFiles.sha256(target) { job.ensureActive() }
            }
            require(hash.equals(incoming.sha256, ignoreCase = true) && source.isDirectory == target.isDirectory) {
                "已登记模型与实际内容不一致，请先核对原文件"
            }
            job.ensureActive()
            if (old != record) writeCatalog(context, updated)
            if (source.isFile) Files.deleteIfExists(source.toPath())
        } else {
            job.ensureActive()
            moveWithRollback(source, target) { writeCatalog(context, updated) }
        }
        mutableModels.value = updated.models.sortedByDescending { it.installedAt }
        record
    }
}

internal fun moveWithRollback(source: File, target: File, commit: () -> Unit) {
    Files.move(source.toPath(), target.toPath())
    try {
        commit()
    } catch (failure: Throwable) {
        try {
            Files.move(target.toPath(), source.toPath())
        } catch (rollback: IOException) {
            failure.addSuppressed(rollback)
        }
        throw failure
    }
}
