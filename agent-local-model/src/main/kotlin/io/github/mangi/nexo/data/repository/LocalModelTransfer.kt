package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.StoragePressure
import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import android.content.Context
import io.github.mangi.nexo.agent.model.ModelHttpTransport
import io.github.mangi.nexo.agent.model.mnn.MnnModelPackage
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response

/** 续传元数据：确认 .part 属于哪个地址，并支持 If-Range 防止远端文件变更后拼接出错。 */
@Serializable
internal data class LocalModelPartMeta(
    val id: String,
    val url: String,
    val etag: String? = null,
    val lastModified: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

private val http = ModelHttpTransport.httpsOnly(NexoHttpClient.forScope(TailscaleTrafficScope.MODELS).newBuilder())
    .followRedirects(true)
    .followSslRedirects(false)
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(90, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

/** Close sockets on parent cancellation, even during a blocking connect or body read. */
internal suspend fun <T> Call.consume(block: suspend (Response) -> T): T = coroutineScope {
    val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            this@consume.cancel()
        }
    }
    try {
        ensureActive()
        execute().use { block(it) }
    } catch (failure: IOException) {
        ensureActive()
        throw failure
    } finally {
        watcher.cancel()
    }
}

internal fun partMetaFile(context: Context, id: String): File =
    LocalModelFiles.child(downloadDirectory(context), "$id$PART_META_SUFFIX")

private fun LocalModelStore.readPartMeta(file: File): LocalModelPartMeta? =
    if (!file.isFile || file.length() > 64 * 1024) null else try {
        json.decodeFromString<LocalModelPartMeta>(file.readText(Charsets.UTF_8))
    } catch (_: IllegalArgumentException) {
        null
    }

private fun LocalModelStore.writePartMeta(file: File, meta: LocalModelPartMeta) {
    val target = file.toPath()
    val staged = Files.createTempFile(target.parent, "meta.", ".new")
    try {
        Files.write(staged, json.encodeToString(meta).toByteArray())
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(staged)
    }
}

private fun LocalModelPartMeta.validator(): String? =
    etag?.takeIf { it.length > 1 && it.startsWith('"') && it.endsWith('"') }
        ?: lastModified?.takeIf { it.isNotBlank() }

internal suspend fun LocalModelStore.downloadArtifact(
    context: Context,
    id: String,
    displayName: String,
    sourceUrl: String,
    expectedSize: Long?,
    expectedSha: String?,
    license: String?,
    inputModalities: List<String>,
    outputModalities: List<String>,
    onProgress: suspend (downloaded: Long, total: Long?) -> Unit,
): LocalModelRecord = withContext(Dispatchers.IO) {
    init(context)
    val validated = validateDownloadUrl(sourceUrl)
    val nameFromUrl = validated.toHttpUrlOrNull()?.pathSegments?.lastOrNull().orEmpty()
    val sourceName = nameFromUrl.ifBlank { displayName }
    val format = LocalModelFormat.fromFileName(sourceName)
        ?: LocalModelFormat.ONNX.takeIf { LocalModelFiles.isArchive(sourceName) }
        ?: throw LocalModelException("下载地址必须指向受支持的模型文件")
    require(LocalModelFiles.validSegment(id))
    val part = LocalModelFiles.child(downloadDirectory(context), "$id.part")
    val metaFile = partMetaFile(context, id)
    try {
        val metadata = readPartMeta(metaFile)?.takeIf { it.id == id && it.url == validated }
        var offset = part.takeIf { it.isFile }?.length() ?: 0L
        var completeSha: String? = null
        if (offset > 0 && offset <= MAX_ARTIFACT_BYTES && expectedSize == offset &&
            !expectedSha.isNullOrBlank()
        ) {
            onProgress(offset, offset)
            val hash = cancellableSha(part)
            if (hash.equals(expectedSha, ignoreCase = true)) completeSha = hash
        }
        if (completeSha == null && (metadata == null || offset > MAX_ARTIFACT_BYTES ||
                expectedSize != null && offset >= expectedSize ||
                metadata.validator() == null && expectedSha.isNullOrBlank())) {
            Files.deleteIfExists(part.toPath())
            Files.deleteIfExists(metaFile.toPath())
            offset = 0
        }
        val total = if (completeSha == null) {
            fetchModel(validated, part, metaFile, id, offset, metadata, expectedSize,
                hasExpectedHash = !expectedSha.isNullOrBlank(), onProgress = onProgress)
        } else offset
        val actualSize = part.length()
        val knownTotal = total ?: expectedSize
        if (knownTotal != null && actualSize != knownTotal) {
            throw LocalModelException(
                if (actualSize < knownTotal) {
                    "下载不完整，已保留临时文件供续传"
                } else {
                    "下载内容超出预期长度，已保留临时文件"
                },
                retryable = true,
            )
        }
        if (actualSize > MAX_ARTIFACT_BYTES) {
            throw LocalModelException("模型文件超过 8 GiB 安全上限")
        }
        // 哈希 2 GiB 以上模型耗时很长，先把 UI 切到“校验中”，避免看起来卡在 100%。
        if (completeSha == null) onProgress(actualSize, actualSize)
        val sha = completeSha ?: cancellableSha(part)
        if (!expectedSha.isNullOrBlank() && !sha.equals(expectedSha, ignoreCase = true)) {
            throw LocalModelException("模型 SHA-256 校验失败，临时文件已删除")
        }
        currentCoroutineContext().ensureActive()
        if (LocalModelFiles.isArchive(sourceName)) {
            val unpack = LocalModelFiles.child(downloadDirectory(context), "${UUID.randomUUID()}.speech-unpack")
            try {
                val downloadContext = currentCoroutineContext()
                val root = FileInputStream(part).use { input ->
                    archives.extract(input, sourceName, unpack, availableArtifactBudget(context)) {
                        downloadContext.ensureActive()
                    }
                }
                val tts = archives.speechOutputsAudio(root)
                val installed = if (tts != null) {
                    installSpeechDirectory(context, id, displayName, root, tts, validated, license, sha)
                } else {
                    installMnnDirectory(context, id, displayName, root, sourceName,
                        MnnModelPackage.directorySize(root),
                        MnnModelPackage.sha256(root) { downloadContext.ensureActive() }, validated)
                }
                part.delete()
                metaFile.delete()
                return@withContext installed
            } finally {
                unpack.deleteRecursively()
            }
        }
        validateArtifactOrDelete(part, format, metaFile)
        installArtifact(
            context = context,
            id = id,
            displayName = displayName,
            sourceName = sourceName,
            format = format,
            part = part,
            sizeBytes = actualSize,
            sha256 = sha,
            sourceUrl = validated,
            license = license,
            inputModalities = inputModalities,
            outputModalities = outputModalities,
        ).also { metaFile.delete() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        failure.rethrowStop()
        if (failure is android.app.ForegroundServiceStartNotAllowedException) throw failure
        currentCoroutineContext().ensureActive()
        // 可续传的失败保留 .part；其它失败（格式错、大小不符、文件损坏）立即清理。
        val keepPartial = if (failure is LocalModelException) failure.retryable else failure is IOException && failure !is ModelWriteException
        if (!keepPartial) {
            part.delete()
            metaFile.delete()
        }
        if (failure is LocalModelException) throw failure
        throw LocalModelException(
            "下载失败：${failure.message.orEmpty().take(160)}",
            retryable = failure is IOException && failure !is ModelWriteException,
            cause = failure,
        )
    }
}

internal suspend fun LocalModelStore.fetchModel(
    validated: String, part: File, metaFile: File, id: String,
    offset: Long, metadata: LocalModelPartMeta?, expectedSize: Long?,
    hasExpectedHash: Boolean,
    onProgress: suspend (downloaded: Long, total: Long?) -> Unit,
): Long? {
    var startBytes = offset
    val request = Request.Builder().url(validated).get()
    if (startBytes > 0) {
        request.header("Range", "bytes=$startBytes-")
        metadata?.validator()?.let { request.header("If-Range", it) }
    }
    val call = ModelHttpTransport.forEndpoint(http, validated).newCall(request.build())
    return call.consume { res ->
        val total: Long?
        val plan = planDownloadResponse(
            statusCode = res.code,
            requestedOffset = startBytes,
            contentRange = parseContentRange(res.header("Content-Range")),
            contentLength = res.body.contentLength().takeIf { it >= 0 },
            expectedSize = expectedSize,
        )
        when (plan) {
            is DownloadResponsePlan.Fail -> {
                if (plan.discardPartial) {
                    part.delete()
                    metaFile.delete()
                }
                throw LocalModelException(plan.message, retryable = plan.retryable)
            }

            is DownloadResponsePlan.Restart -> {
                Files.deleteIfExists(part.toPath())
                startBytes = 0
                total = plan.totalBytes
                // 例如 416：响应本身没有可用正文，清掉临时文件后交给重试做一次完整下载。
                if (!res.isSuccessful) {
                    throw LocalModelException(plan.reason, retryable = true)
                }
            }

            is DownloadResponsePlan.Append -> {
                // Servers may ignore If-Range. With no pinned hash, require the same validator.
                val validator = metadata?.validator()
                val etag = res.header("ETag")
                val received = if (validator == metadata?.etag) etag else res.header("Last-Modified")
                val etagChanged = metadata?.etag != null && etag != null && etag != metadata.etag
                val mismatch = validator != null && received != validator && (received != null || !hasExpectedHash)
                if (plan.offset > 0 && (etagChanged || mismatch)) {
                    Files.deleteIfExists(part.toPath())
                    Files.deleteIfExists(metaFile.toPath())
                    throw LocalModelException("下载资源已更新，正在重新下载", retryable = true)
                }
                startBytes = plan.offset
                total = plan.totalBytes
            }
        }
        val contentType = res.header("Content-Type").orEmpty().lowercase()
        if (contentType.startsWith("text/") || contentType.contains("html")) {
            throw LocalModelException("下载地址返回了网页而不是模型文件，请检查链接是否需要登录或已失效")
        }
        // 续传只需要剩余空间，不能拿完整文件大小去卡已经下了一大半的任务。
        StoragePressure.beforeWrite(checkNotNull(part.parentFile), total?.let { (it - startBytes).coerceAtLeast(0L) })
        try { writePartMeta(
            metaFile,
            LocalModelPartMeta(
                id = id,
                url = validated,
                etag = res.header("ETag") ?: metadata?.etag?.takeIf { startBytes > 0 },
                lastModified = res.header("Last-Modified") ?: metadata?.lastModified?.takeIf { startBytes > 0 },
            ),
        ) } catch (failure: IOException) { throw ModelWriteException(failure) }
        copyResponseBody(
            body = res.body.byteStream(),
            part = part,
            offset = startBytes,
            total = total,
            responseEnd = if (res.code == 206) {
                requireNotNull(parseContentRange(res.header("Content-Range"))).end + 1
            } else total,
            onProgress = onProgress,
        )
        total
    }
}

/** 解压仍受防止压缩炸弹的格式上限约束。低空间只预警。 */
internal fun availableArtifactBudget(context: Context): Long {
    StoragePressure.beforeWrite(context.filesDir)
    return MAX_ARTIFACT_BYTES
}

internal suspend fun copyResponseBody(
    body: InputStream,
    part: File,
    offset: Long,
    total: Long?,
    responseEnd: Long?,
    onProgress: suspend (downloaded: Long, total: Long?) -> Unit,
    openOutput: (File, Boolean) -> FileOutputStream = { file, append -> FileOutputStream(file, append) },
) {
    val buffer = ByteArray(256 * 1024)
    val fileOutput = try { openOutput(part, offset > 0) } catch (failure: IOException) {
        throw ModelWriteException(failure)
    }
    fileOutput.use { fileOutput ->
        BufferedOutputStream(fileOutput).use { output ->
            body.buffered().use { input ->
                var downloaded = offset
                var lastReport = offset
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    downloaded += read
                    if (responseEnd != null && downloaded > responseEnd) throw LocalModelException("下载内容超出预期长度")
                    if (downloaded > MAX_ARTIFACT_BYTES) {
                        throw LocalModelException("模型文件超过 8 GiB 安全上限")
                    }
                    try { output.write(buffer, 0, read) } catch (failure: IOException) { throw ModelWriteException(failure) }
                    if (downloaded - lastReport >= 4L * 1024 * 1024 || downloaded == total) {
                        try { output.flush() } catch (failure: IOException) { throw ModelWriteException(failure) }
                        lastReport = downloaded
                        onProgress(downloaded, total)
                    }
                }
                try { output.flush() } catch (failure: IOException) { throw ModelWriteException(failure) }
                try { fileOutput.fd.sync() } catch (failure: IOException) { throw ModelWriteException(failure) }
                if (responseEnd != null && downloaded < responseEnd) {
                    throw LocalModelException("下载不完整，已保留临时文件供续传", retryable = true)
                }
            }
        }
    }
}

internal class ModelWriteException(cause: IOException) : IOException("保存模型文件失败，请检查存储空间和目录权限", cause)
