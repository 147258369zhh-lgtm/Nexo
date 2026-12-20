package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.core.StoragePressure
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import io.github.zhh_lgtm.nexo.run.RunCancellationHandle
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.mangi.nexo.data.repository.RunArtifactDirectory
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import io.github.mangi.nexo.data.repository.VerifiedFileDelivery
import java.io.InputStream
import java.nio.file.Files
import java.io.File
import java.io.FileOutputStream
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.ProtocolException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.Request
import okhttp3.HttpUrl
import org.json.JSONObject

/** Explicit, anonymous download. Never shares browser sessions, credentials, cookies or model HTTP clients. */
object MediaDownloadExecution {
    private fun maxDownloadMb(): Int {
        val limits = RuntimeLimitsProvider.current()
        return maxOf(limits.browserDownloadMaxMb, limits.fileAttachmentMaxMb).coerceAtLeast(32)
    }
    private val client by lazy { AgentHttpClient.client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build() }

    fun execute(
        context: Context,
        call: AgentToolProtocol.ToolCall,
        args: JSONObject,
        owner: VerifiedFileDelivery.Owner,
        controller: RunCancellationHandle,
        validateUrl: (String) -> HttpUrl,
    ): AgentToolProtocol.ToolResult {
        controller.throwIfCancelled()
        val startUrl = validateUrl(args.getString("url"))
        val maxMb = maxDownloadMb()
        val maxBytes = maxMb.toLong() * 1024L * 1024L
        val budget = args.optLong("max_bytes", 8L * 1024 * 1024)
        require(budget in 1..maxBytes) { "max_bytes 必须在 1 字节到 $maxMb MiB 之间" }
        val expectedHash = args.optString("expected_sha256").lowercase().takeIf(String::isNotBlank)
        require(expectedHash == null || expectedHash.matches(Regex("[a-f0-9]{64}"))) { "expected_sha256 无效" }
        val root = WorkspaceLayout.workspace(context.filesDir).canonicalFile
        val outputs = RunArtifactDirectory(root, owner.run)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        var publishStarted = false
        fun attempt(): AgentToolProtocol.ToolResult {
            var url = startUrl
            for (redirect in 0..4) {
                controller.throwIfCancelled()
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "DOWNLOAD_TIMEOUT" }
                val request = io.github.mangi.nexo.agent.model.ModelHttpTransport.googleFrontendClientForLargeResponse(client, url.toString()).newCall(Request.Builder().url(url).header("Accept", "*/*").get().build())
                request.timeout().timeout(remaining, TimeUnit.NANOSECONDS)
                val cancellation = controller.registerCancel(request::cancel)
                try {
                    request.execute().use { response ->
                        if (response.code in setOf(301, 302, 303, 307, 308)) {
                            check(redirect < 4) { "DOWNLOAD_REDIRECT_LIMIT" }
                            val next = response.header("Location")?.let(url::resolve) ?: error("DOWNLOAD_REDIRECT_INVALID")
                            check(url.scheme != "https" || next.scheme == "https") { "DOWNLOAD_INSECURE_REDIRECT" }
                            url = validateUrl(next.toString())
                            return@use
                        }
                        check(response.isSuccessful) { "DOWNLOAD_HTTP_${response.code}" }
                        val declaredLength = response.body.contentLength()
                        check(declaredLength <= budget) { "DOWNLOAD_TOO_LARGE" }
                        val suggested = args.optString("name").ifBlank {
                            response.header("Content-Disposition")?.let { header ->
                                Regex("filename=\\\"?([^\\\";]+)", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)
                            }.orEmpty().ifBlank { url.pathSegments.lastOrNull().orEmpty() }
                        }
                        val name = suggested.substringAfterLast('/').substringAfterLast('\\')
                            .replace(Regex("[\\p{Cntrl}\\\\/:*?\"<>|]"), "_").trim('.', ' ').take(120).ifBlank { "download" }
                        val folder = outputs.prepare("downloads")
                        StoragePressure.beforeWrite(folder, declaredLength.takeIf { it >= 0 })
                        val file = File(folder, "${digest(call.id).take(24)}-${UUID.randomUUID()}-$name")
                        val partial = File(folder, ".${UUID.randomUUID()}.partial")
                        var moved = false
                        var registeredOutput = false
                        try {
                            val payload = response.body.byteStream().use {
                                saveBody(it, partial, declaredLength, budget, deadline, expectedHash, controller)
                            }
                            controller.throwIfCancelled()
                            check(outputs.contains(partial) && partial.canonicalFile == partial) { "DOWNLOAD_STORAGE_UNAVAILABLE" }
                            Files.move(partial.toPath(), file.toPath())
                            moved = true
                            val mediaType = NexoArtifactMedia.detectedMimeType(
                                response.header("Content-Type"), name, file.path, payload.header,
                            )
                            val receipt = JSONObject().put("ok", true).put("path", file.absolutePath).put("label", name)
                                .put("mime_type", mediaType).put("bytes", payload.size).put("size_bytes", payload.size)
                                .put("source_sha256", payload.sha256)
                            // Never retry publication. Verify the exact bytes we received before exposing the receipt.
                            controller.throwIfCancelled()
                            publishStarted = true
                            val registered = VerifiedFileDelivery.register(context, file, owner, receipt, automatic = false)
                            val artifactId = registered.optString("artifact_id").takeIf(String::isNotBlank) ?: error("DOWNLOAD_REGISTRATION_FAILED")
                            registeredOutput = true
                            val mime = NexoArtifactMedia.mimeType(registered.optString("mime_type"), name, file.path)
                            return AgentToolProtocol.ToolResult(registered.put("sha256", payload.sha256).toString(), sensitive = true,
                                artifacts = listOf(RunArtifactReference(artifactId, name, mime)))
                        } finally {
                            if (!moved) partial.delete()
                            if (moved && !registeredOutput) VerifiedFileDelivery.discardUnregisteredOutput(context, file)
                        }
                    }
                } finally { cancellation.close() }
            }
            error("DOWNLOAD_REDIRECT_LIMIT")
        }
        var retried = false
        while (true) {
            try { return attempt() }
            catch (failure: java.io.IOException) {
                controller.throwIfCancelled()
                if (failure is DownloadWriteException) throw failure
                val causes = generateSequence<Throwable>(failure, Throwable::cause).take(6).toList()
                val timeout = causes.any { it is SocketTimeoutException }
                val transient = timeout || causes.any { cause ->
                    cause is SocketException || cause is EOFException ||
                        (cause is ProtocolException && cause.message?.contains("unexpected end", ignoreCase = true) == true)
                }
                if (!publishStarted && transient && !retried && deadline - System.nanoTime() >= TimeUnit.SECONDS.toNanos(4)) {
                    retried = true
                    continue
                }
                if (!transient && !publishStarted) throw failure
                val code = if (publishStarted) "DOWNLOAD_PUBLICATION_UNCONFIRMED" else if (timeout)
                    "DOWNLOAD_TIMEOUT" else "DOWNLOAD_CONNECTION_INTERRUPTED"
                return AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", code)
                    .put("status", if (publishStarted) "unconfirmed" else "not_saved")
                    .put("message", if (publishStarted) "文件归档结果待核对，不要自动重复下载。" else "下载连接中断，未保存不完整文件。")
                    .toString(), sensitive = true)
            }
        }
    }

    internal data class DownloadedBody(val size: Long, val sha256: String, val header: ByteArray)

    internal fun saveBody(
        source: InputStream,
        partial: File,
        declaredLength: Long,
        budget: Long,
        deadline: Long,
        expectedHash: String?,
        controller: RunCancellationHandle,
        openOutput: (File) -> FileOutputStream = { FileOutputStream(it) },
    ): DownloadedBody {
        val hash = MessageDigest.getInstance("SHA-256")
        val header = ByteArray(4096)
        var count = 0L
        val sink = try { openOutput(partial) } catch (failure: java.io.IOException) {
            throw DownloadWriteException(failure)
        }
        sink.use { sink ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                controller.throwIfCancelled()
                check(System.nanoTime() < deadline) { "DOWNLOAD_TIMEOUT" }
                val read = source.read(buffer)
                if (read < 0) break
                check(count + read <= budget) { "DOWNLOAD_TOO_LARGE" }
                if (count < header.size) {
                    val offset = count.toInt()
                    buffer.copyInto(header, offset, 0, minOf(read, header.size - offset))
                }
                count += read
                hash.update(buffer, 0, read)
                try { sink.write(buffer, 0, read) } catch (failure: java.io.IOException) {
                    throw DownloadWriteException(failure)
                }
            }
            try { sink.fd.sync() } catch (failure: java.io.IOException) {
                throw DownloadWriteException(failure)
            }
        }
        check(count > 0 && (declaredLength < 0 || count == declaredLength)) { "DOWNLOAD_INCOMPLETE" }
        val sha256 = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(expectedHash == null || expectedHash == sha256) { "DOWNLOAD_HASH_MISMATCH" }
        return DownloadedBody(count, sha256, header.copyOf(minOf(count, header.size.toLong()).toInt()))
    }

    private class DownloadWriteException(cause: java.io.IOException) :
        java.io.IOException("保存下载文件失败，请检查存储空间和目录权限", cause)

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
