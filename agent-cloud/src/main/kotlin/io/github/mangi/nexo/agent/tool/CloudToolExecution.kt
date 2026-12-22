package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import io.github.mangi.nexo.agent.cloud.CloudApiException
import io.github.mangi.nexo.agent.cloud.CloudDocumentTools
import io.github.mangi.nexo.agent.cloud.CloudInputFile
import io.github.mangi.nexo.agent.cloud.CloudMediaTaskStore
import io.github.mangi.nexo.agent.cloud.CloudMediaTools
import io.github.mangi.nexo.agent.cloud.CloudToolContext
import io.github.mangi.nexo.agent.cloud.CloudToolAvailability
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.agent.cloud.CloudCallControl
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.repository.SubjectFileStore
import io.github.mangi.nexo.data.repository.RunArtifactDirectory
import io.github.mangi.nexo.data.repository.VerifiedArtifactFiles
import io.github.mangi.nexo.data.repository.VerifiedFileDelivery
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import io.github.mangi.nexo.data.repository.NexoArtifactLedger
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Bridges cloud calls to the same trusted subject, file admission and output ledger as local tools. */
object CloudToolExecution {
    suspend fun execute(context: Context, call: AgentToolProtocol.ToolCall, args: JSONObject,
        subjectType: String?, subjectId: String?, projectWorkspace: String?,
        controller: CloudCallControl, subjectFiles: SubjectFileStore,
        resolveConfig: suspend (Context) -> CloudToolsRuntimeConfig,
        pinnedImageModel: ImageModelBinding? = null, directVideo: Boolean = false,
        screenImage: AgentToolProtocol.ModelImage? = null): AgentToolProtocol.ToolResult =
        withContext(Dispatchers.IO) {
            val runId = controller.cloudRunId ?: throw CloudApiException("run_identity_required")
            val projectId = controller.cloudProjectId
            controller.throwIfStopped()
            val config = resolveConfig(context)
            val operation = args.optString("operation")
            if (call.name == "cloud_media") {
                CloudMediaTools.validateArguments(args)?.let {
                    return@withContext AgentToolProtocol.ToolResult(it.toString(), sensitive = true)
                }
            }
            val screenOcrRequested = call.name == "cloud_document" && operation == "ocr" &&
                args.optString("input_source") == "current_screen"
            if (screenImage != null && !screenOcrRequested) {
                return@withContext failed("screen_ocr_scope_invalid", "当前观察截图只允许用于当前屏幕 OCR")
            }
            if (!screenOcrRequested && (args.has("input_source") || args.has("observation_id"))) {
                return@withContext failed("screen_ocr_scope_invalid", "屏幕 OCR 参数只能用于 cloud_document 的当前屏幕 OCR")
            }
            if (screenOcrRequested && (args.has("file") || args.optString("observation_id").isBlank())) {
                return@withContext failed("screen_ocr_scope_invalid", "当前屏幕 OCR 输入或观察引用无效")
            }
            if (pinnedImageModel != null) {
                require(call.name == "cloud_media" && operation in setOf("image_generate", "image_edit") &&
                    args.optString("provider_id") == pinnedImageModel.providerId && args.optString("model") == pinnedImageModel.modelId)
                // The tool accepts upstream aliases too. For an explicit user command the only
                // permissible match is the exact saved row, in the same configuration snapshot
                // passed to executeConfigured below. A removed row or alias collision fails closed.
                val selected = OnlineImageGeneration.matching(config.imageProviders, args).singleOrNull()
                if (selected == null || selected.provider.id != pinnedImageModel.providerId || selected.model.id != pinnedImageModel.modelId) {
                    return@withContext failed("image_model_not_found", "指定的图片模型不可用，未提交请求。")
                }
            }
            if (directVideo) {
                require(call.name == "cloud_media" && operation == "video_generate")
                val fromImage = args.has("image_path")
                val configured = if (args.has("provider_id") || args.has("model_id")) {
                    val binding = VideoModelBinding(args.optString("provider_id"), args.optString("model_id"))
                    OnlineVideoGeneration.bound(config.imageProviders, fromImage, binding)?.model?.modelId
                } else {
                    val settings = config.settings
                    val default = if (fromImage) settings.defaultImageToVideo else settings.defaultVideoGeneration
                    val bailian = settings.bailian
                    if (default != null) null else (if (fromImage) bailian.imageToVideoModel else bailian.videoGenerationModel).trim()
                }
                if (args.optString("model") != configured) {
                    return@withContext failed("direct_video_model_changed", "所选视频模型配置已变更，未提交请求。")
                }
            }
            CloudToolAvailability.unavailableCode(call.name, operation, config, args)?.let { code ->
                return@withContext failed(code, when (code) {
                    "cloud_tools_disabled" -> "请在系统工具中配置并开启云端工具"
                    "cloud_operation_disabled" -> "此云端能力已停用"
                    "cloud_credentials_missing" -> "请先保存此云端能力的服务商凭据"
                    "music_model_not_configured" -> "请在模型策略选择已授权的默认音乐模型；未提交请求"
                    "music_model_not_selected" -> "请求与用户选定的音乐模型不一致；未提交请求"
                    "default_image_model_unavailable" -> "默认图片模型不可用，请到模型策略重新选择；未提交请求"
                    "default_video_model_unavailable" -> "默认视频模型不可用，请到模型策略重新选择；未提交请求"
                    "video_model_conflicts_with_default", "video_model_selection_required", "video_model_not_found" ->
                        "请求未匹配到当前账号的可用视频模型；未提交请求"
                    "cloud_configuration_invalid" -> "请检查此云端能力的服务地址与路由配置"
                    else -> "不支持的云端操作"
                })
            }
            val screenInput = if (screenOcrRequested) {
                val image = screenImage ?: return@withContext failed(
                    "screen_observation_unavailable", "当前运行没有可用的临时屏幕截图，请重新观察后再识别",
                )
                runCatching { screenOcrInput(image) }.getOrElse {
                    return@withContext failed("screen_image_invalid", "屏幕截图无法安全转换为临时 OCR 输入")
                }
            } else null
            val definition = io.github.mangi.nexo.data.model.CloudCapabilities.definitions.firstOrNull { it.operation == operation }
                ?: return@withContext failed("unknown_cloud_operation", "不支持的云端操作")
            val workspace = TerminalPrivateStorage.workspace(context.filesDir).canonicalFile
            val project = projectWorkspace?.let { File(it).canonicalFile }
            val runOutputs = RunArtifactDirectory(workspace, runId)
            val ledger = NexoArtifactLedger(context)
            // Only already admitted files belonging to this subject or explicit project inputs.
            val needsInput = operation in setOf("ocr", "file_upload", "vision", "baidu_ocr", "document_parse",
                "table_recognize", "image_edit", "video_generate", "video_understand", "speech_transcribe") &&
                listOf("file", "image", "path", "paths", "image_path", "image_paths", "video_path", "audio_path")
                    .any { args.has(it) }
            val admitted = if (!needsInput) emptyList() else if (subjectType in setOf("conversation", "meeting") && !subjectId.isNullOrBlank()) {
                subjectFiles.files(context, checkNotNull(subjectType), subjectId).filterNot { it.directory }.map { it.artifact }
            } else ledger.list(10_000).filter { it.runId == runId }
            val access = VerifiedArtifactFiles(context)
            fun resolve(reference: String): CloudInputFile {
                require(reference.isNotBlank() && reference.length <= 4096 && '\u0000' !in reference) { "文件引用无效" }
                val record = admitted.firstOrNull { it.id == reference || it.path == reference } ?:
                    admitted.firstOrNull { access.readableUri(it.id) == reference }
                val source = record?.let { access.readableUri(it.id) ?: throw CloudApiException("cloud_input_unreadable") } ?: reference
                val uri = Uri.parse(source)
                if (uri.scheme == "content") {
                    check(record != null) { "云端上传只接受当前会话已导入的内容引用" }
                    val mime = record.mediaType ?: context.contentResolver.getType(uri) ?: "application/octet-stream"
                    return CloudInputFile(record.label, mime, record.sizeBytes) {
                        context.contentResolver.openInputStream(uri) ?: throw CloudApiException("cloud_input_unreadable")
                    }
                }
                require(uri.scheme == null || uri.scheme == "file") { "请导入本地文件后再上传，不能使用远程或私有引用" }
                val candidate = if (uri.scheme == "file") File(checkNotNull(uri.path)) else File(source).let {
                    if (it.isAbsolute) it else File(project ?: workspace, source)
                }
                val file = candidate.canonicalFile
                val allowed = record != null || runOutputs.contains(file) ||
                    project?.let { file.toPath().startsWith(it.toPath()) } == true
                require(allowed && file.isFile && file.canRead()) { "文件未导入当前会话/项目，或已不可读" }
                val label = record?.label ?: file.name
                val mime = NexoArtifactMedia.mimeType(record?.mediaType, label, file.path)
                return CloudInputFile(label, mime, file.length()) {
                    check(file.canonicalFile == file && file.isFile) { "文件未导入当前会话/项目，或已不可读" }
                    java.nio.file.Files.newInputStream(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                }
            }
            val artifacts = mutableListOf<RunArtifactReference>()
            val cloudContext = CloudToolContext(context.applicationContext, controller, ::resolve, { name, mime, bytes ->
                controller.throwIfStopped()
                require(bytes.size.toLong() <= 100L * 1024 * 1024) { "云端成果超过100MiB" }
                val folder = runOutputs.prepare("cloud")
                val safeName = name.substringAfterLast('/').substringAfterLast('\\')
                    .replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|]"), "_").trim('.', ' ').take(120).ifBlank { "cloud-output" }
                val output = File(folder, "${UUID.randomUUID()}-$safeName")
                val temporary = File(folder, ".${UUID.randomUUID()}.partial")
                var registeredOutput = false
                var moved = false
                try {
                    io.github.mangi.nexo.core.StoragePressure.beforeWrite(folder, bytes.size.toLong())
                    FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
                    controller.throwIfStopped()
                    check(temporary.renameTo(output)) { "云端成果写入失败" }
                    moved = true
                    val result = JSONObject().put("ok", true).put("path", output.path).put("label", safeName)
                        .put("bytes", output.length()).put("mime_type", mime)
                        .put("content_uri", FileProvider.getUriForFile(context, "${context.packageName}.files", output).toString())
                    val registered = VerifiedFileDelivery.register(
                        context, output, VerifiedFileDelivery.Owner(runId, projectId, subjectType.takeIf { subjectId != null }, subjectId),
                        result, automatic = false,
                    )
                    val id = registered.optString("artifact_id").takeIf(String::isNotBlank)
                        ?: throw CloudApiException("cloud_output_registration_failed", outcomeUnknown = true)
                    registeredOutput = true
                    artifacts += RunArtifactReference(id, safeName, registered.optString("mime_type", mime))
                    registered
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (failure: CloudApiException) {
                    throw failure
                } catch (failure: Exception) {
                    throw CloudApiException("cloud_output_write_failed", outcomeUnknown = true)
                } finally {
                    temporary.delete()
                    if (moved && !registeredOutput) VerifiedFileDelivery.discardUnregisteredOutput(context, output)
                }
            }, scopeKey = CloudMediaTaskStore.subjectScopeKey(subjectType ?: "run", subjectId ?: runId, projectId),
            )
            try {
                val result = if (call.name == "cloud_media") CloudMediaTools.executeConfigured(cloudContext, args, config, submitVideoOnly = directVideo)
                    else CloudDocumentTools.executeConfigured(cloudContext, args, config, screenOcrInput = screenInput)
                // A recovered media result may refer to outputs created by a previous run.
                for (id in recoveredArtifactIds(result)) {
                    val record = ledger.find(id) ?: continue
                    if (mayRecover(record, runId, subjectType, subjectId)) {
                        artifacts += RunArtifactReference(record.id, record.label, record.mediaType ?: "application/octet-stream")
                    }
                }
                AgentToolProtocol.ToolResult(result.put("capability", definition.label).toString(), sensitive = true,
                    artifacts = artifacts.distinctBy { it.id })
            } catch (failure: CloudApiException) {
                AgentToolProtocol.ToolResult(failure.toJson().toString(), sensitive = true)
            }
        }

    private fun failed(code: String, message: String) = AgentToolProtocol.ToolResult(
        JSONObject().put("ok", false).put("code", code).put("message", message).toString(), sensitive = true)

    internal fun screenOcrInput(image: AgentToolProtocol.ModelImage): CloudInputFile {
        require(image.source == "screen")
        val reference = image.reference
        val header = reference.substringBefore(";base64,", missingDelimiterValue = "")
        require(header.startsWith("data:image/"))
        val mime = header.removePrefix("data:").lowercase()
        require(mime in setOf("image/png", "image/jpeg") && image.mimeType.equals(mime, ignoreCase = true))
        val encoded = reference.substringAfter(";base64,", missingDelimiterValue = "")
        require(encoded.isNotBlank() && encoded.length <= MAX_SCREEN_OCR_BYTES * 2)
        val bytes = java.util.Base64.getDecoder().decode(encoded)
        require(bytes.isNotEmpty() && bytes.size <= MAX_SCREEN_OCR_BYTES && bytes.size == image.bytes)
        require(when (mime) {
            "image/png" -> bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            )
            "image/jpeg" -> bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
            else -> false
        })
        val extension = if (mime == "image/png") "png" else "jpg"
        return CloudInputFile("current-screen.$extension", mime, bytes.size.toLong()) {
            ByteArrayInputStream(bytes)
        }
    }

    internal fun mayRecover(record: ArtifactRecord, run: String, type: String?, subject: String?): Boolean =
        record.status == ArtifactStatus.VERIFIED && (
            record.runId == run ||
                (!type.isNullOrBlank() && !subject.isNullOrBlank() && record.subjectType == type && record.subjectId == subject)
            )

    internal fun recoveredArtifactIds(root: JSONObject): Set<String> {
        val ids = linkedSetOf<String>()
        val pending = ArrayDeque<Any>()
        fun enqueue(value: Any?) {
            if (value is JSONObject || value is JSONArray) pending.addLast(value)
        }
        enqueue(root)
        while (pending.isNotEmpty()) {
            when (val value = pending.removeLast()) {
                is JSONObject -> {
                    (value.opt("artifact_id") as? String)?.takeIf(String::isNotBlank)?.let(ids::add)
                    value.keys().asSequence().toList().asReversed().forEach { enqueue(value.opt(it)) }
                }
                is JSONArray -> for (i in value.length() - 1 downTo 0) enqueue(value.opt(i))
            }
        }
        return ids
    }

    private const val MAX_SCREEN_OCR_BYTES = 12 * 1024 * 1024
}
