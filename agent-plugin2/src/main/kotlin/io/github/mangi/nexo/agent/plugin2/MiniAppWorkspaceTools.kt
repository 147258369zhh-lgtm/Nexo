package io.github.mangi.nexo.agent.plugin2

import android.util.Base64
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactFilter
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleIds
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import io.github.zhh_lgtm.nexo.workspace.files.FileTransferLimits
import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Controlled `workspace.tools` handler for the host capability broker:
 * - `workspace.list`
 * - `workspace.readText`
 * - `workspace.writeText`
 * - `artifact.list`
 * - `artifact.resolve`
 *
 * Enforces strict canonical `/workspace` confinement (blocking traversal and symlink escapes)
 * and integrates with the supplied artifact bus.
 */
class MiniAppWorkspaceTools(
    private val workspaceRootProvider: () -> File,
    private val artifactBusProvider: () -> ArtifactBus,
    internal val mimeTypeForName: (String) -> String,
) {
    private val directories = pluginWorkspaceDirectory()

    suspend fun execute(method: String, params: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        when (method) {
            "workspace.list" -> listWorkspace(params)
            "workspace.readText" -> readWorkspaceText(params)
            "workspace.readBinary" -> readWorkspaceBinary(params)
            "workspace.writeText" -> writeWorkspaceText(params)
            "artifact.list" -> listArtifacts(params)
            "artifact.resolve" -> resolveArtifact(params)
            else -> throw Plugin2InvocationDenied("不支持的工作区工具方法：$method", "PLUGIN2_WORKSPACE_METHOD_UNSUPPORTED")
        }
    }

    private fun listWorkspace(params: JSONObject): JSONObject {
        val rawPath = params.optString("path", "").trim()
        val maxEntries = params.optInt("maxEntries", DEFAULT_LIST_LIMIT).coerceIn(1, MAX_LIST_LIMIT)
        val (target, guestPath) = resolveConfinedPath(rawPath, allowRoot = true)
        if (!target.exists()) {
            return JSONObject()
                .put("path", guestPath)
                .put("exists", false)
                .put("entries", JSONArray())
        }
        if (!target.isDirectory) {
            throw Plugin2InvocationDenied("目标不是目录：$guestPath", "PLUGIN2_WORKSPACE_NOT_DIRECTORY")
        }
        val entries = JSONArray()
        val root = ensureWorkspaceRoot()
        directories.use(root, target, create = false) { directory ->
            directory.listFiles()
                ?.filter { child -> child.canonicalFile.toPath().startsWith(root.toPath()) }
                ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                ?.take(maxEntries)
                ?.forEach { child ->
                    val childGuest = if (guestPath == WORKSPACE_PREFIX) {
                        "$WORKSPACE_PREFIX/${child.name}"
                    } else {
                        "$guestPath/${child.name}"
                    }
                    entries.put(
                        JSONObject()
                            .put("name", child.name)
                            .put("path", childGuest)
                            .put("isDir", child.isDirectory)
                            .put("size", if (child.isFile) child.length() else 0L)
                            .put("lastModified", child.lastModified()),
                    )
                }
        }
        return JSONObject()
            .put("path", guestPath)
            .put("exists", true)
            .put("entries", entries)
    }

    private fun readWorkspaceText(params: JSONObject): JSONObject {
        val rawPath = params.optString("path", "").trim()
        require(rawPath.isNotEmpty()) { "workspace.readText 需要非空 path" }
        val maxChars = params.optInt("maxChars", DEFAULT_READ_CHARS).coerceIn(1, MAX_READ_CHARS)
        val (target, guestPath) = resolveConfinedPath(rawPath, allowRoot = false)
        if (!target.exists()) {
            return JSONObject()
                .put("path", guestPath)
                .put("exists", false)
                .put("content", "")
                .put("truncated", false)
                .put("size", 0L)
        }
        if (!target.isFile || !target.canRead()) {
            throw Plugin2InvocationDenied("工作区文件不可读：$guestPath", "PLUGIN2_WORKSPACE_FILE_UNREADABLE")
        }
        if (target.length() > MAX_FILE_BYTES) {
            throw Plugin2InvocationDenied("工作区文件超过 2MB 读取上限：$guestPath", "PLUGIN2_WORKSPACE_FILE_TOO_LARGE")
        }
        val fileBytes = readBounded(target, MAX_FILE_BYTES, guestPath)
        val fullText = fileBytes.toString(Charsets.UTF_8)
        val truncated = fullText.length > maxChars
        val end = if (truncated && fullText[maxChars - 1].isHighSurrogate()) maxChars - 1 else maxChars
        val content = if (truncated) fullText.substring(0, end) else fullText
        return JSONObject()
            .put("path", guestPath)
            .put("exists", true)
            .put("content", content)
            .put("truncated", truncated)
            .put("size", fileBytes.size)
    }

    private fun readWorkspaceBinary(params: JSONObject): JSONObject {
        val rawPath = params.optString("path", "").trim()
        require(rawPath.isNotEmpty()) { "workspace.readBinary 需要非空 path" }
        val maxBytes = params.optInt("maxBytes", MAX_FILE_BYTES).coerceIn(1, MAX_FILE_BYTES)
        val (target, guestPath) = resolveConfinedPath(rawPath, allowRoot = false)
        if (!target.exists()) {
            return JSONObject()
                .put("ok", true)
                .put("path", guestPath)
                .put("exists", false)
                .put("size", 0L)
                .put("mimeType", "application/octet-stream")
                .put("base64", "")
                .put("dataUrl", "")
        }
        if (!target.isFile || !target.canRead()) {
            throw Plugin2InvocationDenied("工作区文件不可读：$guestPath", "PLUGIN2_WORKSPACE_FILE_UNREADABLE")
        }
        if (target.length() > maxBytes.toLong()) {
            throw Plugin2InvocationDenied("工作区二进制文件超过读取上限 ($maxBytes B)：$guestPath", "PLUGIN2_WORKSPACE_FILE_TOO_LARGE")
        }
        val bytes = readBounded(target, maxBytes, guestPath)
        val byName = mimeTypeForName(target.name)
        val mimeType = if (byName != "application/octet-stream") byName
        else MiniAppModelImages.sniffImageMimeOrNull(bytes) ?: "application/octet-stream"
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return JSONObject()
            .put("ok", true)
            .put("path", guestPath)
            .put("exists", true)
            .put("size", bytes.size)
            .put("mimeType", mimeType)
            .put("base64", base64)
            .put("dataUrl", "data:$mimeType;base64,$base64")
    }

    private fun writeWorkspaceText(params: JSONObject): JSONObject {
        val rawPath = params.optString("path", "").trim()
        require(rawPath.isNotEmpty()) { "workspace.writeText 需要非空 path" }
        val content = params.optString("content", "")
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) {
            throw Plugin2InvocationDenied("写入内容超过 2MB 上限", "PLUGIN2_WORKSPACE_FILE_TOO_LARGE")
        }
        val append = params.optBoolean("append", false)
        val registerArtifact = params.optBoolean("registerArtifact", true)
        val (target, guestPath) = resolveConfinedPath(rawPath, allowRoot = false)
        val rootCanonical = ensureWorkspaceRoot()
        verifyNoSymlinkEscapeOnAncestors(target, rootCanonical)
        if (target.exists() && target.isDirectory) {
            throw Plugin2InvocationDenied("目标路径为目录，不可作为文件写入：$guestPath", "PLUGIN2_WORKSPACE_IS_DIRECTORY")
        }
        val writtenSize = writeConfined(target, bytes, MAX_FILE_BYTES, append)
        val artifactId = if (registerArtifact) {
            val safeKey = target.name.replace(Regex("[^A-Za-z0-9._:-]+"), "-").trim('-')
                .ifBlank { "ws-${Integer.toHexString(guestPath.hashCode())}" }
            val handleId = ArtifactHandleIds.format(ArtifactHandleKind.WORKSPACE_FILE, safeKey)
            val registered = artifactBusProvider().register(
                ArtifactHandle(
                    id = handleId,
                    kind = ArtifactHandleKind.WORKSPACE_FILE,
                    label = target.name,
                    uriOrPath = guestPath,
                    hostPath = target.absolutePath,
                    guestPath = guestPath,
                    mimeType = "text/plain",
                    sizeBytes = writtenSize,
                ),
            )
            registered.id
        } else null
        return JSONObject()
            .put("ok", true)
            .put("path", guestPath)
            .put("bytesWritten", bytes.size)
            .apply { if (artifactId != null) put("artifactId", artifactId) }
    }

    internal fun writeConfined(target: File, bytes: ByteArray, limit: Int, append: Boolean = false): Long {
        val root = ensureWorkspaceRoot()
        val limits = object : FileTransferLimits {
            override val readBytes = limit
            override val writeBytes = limit
        }
        val backend = LocalFileToolBackend(limits, root, confinedRoot = root)
        try {
            return directories.use(root, requireNotNull(target.parentFile), create = true) { directory ->
                backend.writeChild(directory.toPath(), target.name, bytes, append).stat.sizeBytes
            }
        } catch (failure: FileToolException) {
            when (failure.code) {
                "CONTENT_TOO_LARGE" -> throw Plugin2InvocationDenied("追加后文件超过 2MB 上限", "PLUGIN2_WORKSPACE_FILE_TOO_LARGE")
                "ON_DEVICE_WORKSPACE_REQUIRED" -> throw Plugin2InvocationDenied("路径越界，仅允许写入 /workspace 内文件", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
                else -> throw failure
            }
        }
    }

    internal fun readBounded(target: File, limit: Int, guestPath: String): ByteArray {
        val root = ensureWorkspaceRoot()
        val bytes = directories.use(root, requireNotNull(target.parentFile), create = false) { directory ->
            val path = directory.toPath().resolve(target.name)
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw Plugin2InvocationDenied("工作区文件不可读：$guestPath", "PLUGIN2_WORKSPACE_FILE_UNREADABLE")
            }
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        }
        if (bytes.size > limit) {
            throw Plugin2InvocationDenied("工作区文件超过读取上限：$guestPath", "PLUGIN2_WORKSPACE_FILE_TOO_LARGE")
        }
        return bytes
    }

    private fun listArtifacts(params: JSONObject): JSONObject {
        val kindRaw = params.optString("kind", "").trim()
        val kind = if (kindRaw.isEmpty()) null else ArtifactHandleKind.fromWireValue(kindRaw)
        val query = params.optString("query", "").trim().takeIf(String::isNotEmpty)
        val limit = params.optInt("limit", 50).coerceIn(1, 100)
        val items = artifactBusProvider().list(ArtifactFilter(kind = kind, query = query, limit = limit))
        val arr = JSONArray()
        items.forEach { handle -> arr.put(handleToJson(handle)) }
        return JSONObject()
            .put("count", items.size)
            .put("artifacts", arr)
    }

    private fun resolveArtifact(params: JSONObject): JSONObject {
        val handleId = params.optString("handleId").ifBlank { params.optString("id") }.trim()
        require(handleId.isNotEmpty()) { "artifact.resolve 需要提供 handleId" }
        val targetKindRaw = params.optString("targetKind", ArtifactHandleKind.WORKSPACE_FILE.wireValue).trim()
        val targetKind = ArtifactHandleKind.fromWireValue(targetKindRaw) ?: ArtifactHandleKind.WORKSPACE_FILE
        val bus = artifactBusProvider()
        val handle = bus.get(handleId)
            ?: throw Plugin2InvocationDenied("未找到对象句柄：$handleId", "PLUGIN2_ARTIFACT_NOT_FOUND")
        val route = bus.resolveForTarget(handleId, targetKind)
        return JSONObject()
            .put("handle", handleToJson(handle))
            .put(
                "route",
                route?.let {
                    JSONObject()
                        .put("sourceHandleId", it.sourceHandleId)
                        .put("targetKind", it.targetKind.wireValue)
                        .put("targetUriOrPath", it.targetUriOrPath)
                        .put("zeroCopy", it.zeroCopy)
                        .put("actionHint", it.actionHint)
                } ?: JSONObject.NULL,
            )
    }

    internal fun resolveConfinedPath(rawPath: String, allowRoot: Boolean): Pair<File, String> {
        if ('\u0000' in rawPath || rawPath.any(Char::isISOControl)) {
            throw Plugin2InvocationDenied("路径包含非法控制字符", "PLUGIN2_WORKSPACE_PATH_INVALID")
        }
        val normalized = rawPath.replace('\\', '/').trim()
        val stripped = when {
            normalized.isEmpty() || normalized == "/" || normalized == WORKSPACE_PREFIX || normalized == "$WORKSPACE_PREFIX/" -> ""
            normalized.startsWith("$WORKSPACE_PREFIX/") -> normalized.removePrefix("$WORKSPACE_PREFIX/")
            normalized.startsWith("/") -> normalized.removePrefix("/")
            else -> normalized
        }
        val segments = stripped.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw Plugin2InvocationDenied("路径禁止包含上级目录跳转（..）", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
        }
        if (!allowRoot && segments.isEmpty()) {
            throw Plugin2InvocationDenied("请指定 /workspace 下的具体文件路径", "PLUGIN2_WORKSPACE_PATH_INVALID")
        }
        val rootCanonical = ensureWorkspaceRoot()
        val relative = segments.joinToString("/")
        val candidate = if (relative.isEmpty()) rootCanonical else File(rootCanonical, relative)
        verifyNoSymlinkEscapeOnAncestors(candidate, rootCanonical)
        val canonicalTarget = candidate.canonicalFile
        if (!canonicalTarget.toPath().startsWith(rootCanonical.toPath())) {
            throw Plugin2InvocationDenied("路径越界，仅允许访问 /workspace 内文件", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
        }
        val guestPath = if (relative.isEmpty()) WORKSPACE_PREFIX else "$WORKSPACE_PREFIX/$relative"
        return canonicalTarget to guestPath
    }

    private fun ensureWorkspaceRoot(): File {
        val root = workspaceRootProvider().absoluteFile
        val parent = requireNotNull(root.parentFile)
        if (Files.isSymbolicLink(parent.toPath()) || Files.isSymbolicLink(root.toPath())) {
            throw Plugin2InvocationDenied("检测到工作区外部符号链接越界", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
        }
        if (!root.mkdirs() && !Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw Plugin2InvocationDenied("工作区目录不可用", "PLUGIN2_WORKSPACE_NOT_DIRECTORY")
        }
        return File(parent.canonicalFile, root.name)
    }

    private fun verifyNoSymlinkEscapeOnAncestors(target: File, rootCanonical: File) {
        var cursor: File? = target
        val rootPath = rootCanonical.toPath()
        while (cursor != null) {
            if (Files.isSymbolicLink(cursor.toPath())) {
                val resolved = cursor.canonicalFile.toPath()
                if (!resolved.startsWith(rootPath)) {
                    throw Plugin2InvocationDenied("检测到工作区外部符号链接越界", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
                }
            }
            if (cursor.canonicalFile.toPath() == rootPath) break
            cursor = cursor.parentFile
        }
    }

    private fun handleToJson(handle: ArtifactHandle): JSONObject = JSONObject()
        .put("id", handle.id)
        .put("kind", handle.kind.wireValue)
        .put("label", handle.label)
        .put("uriOrPath", handle.guestPath ?: handle.uriOrPath)
        .put("guestPath", handle.guestPath ?: JSONObject.NULL)
        .put("mimeType", handle.mimeType ?: JSONObject.NULL)
        .put("sizeBytes", handle.sizeBytes ?: JSONObject.NULL)
        .put("createdAtMs", handle.createdAtMs)

    companion object {
        const val WORKSPACE_PREFIX = "/workspace"
        private const val DEFAULT_LIST_LIMIT = 100
        private const val MAX_LIST_LIMIT = 200
        private const val DEFAULT_READ_CHARS = 65_536
        private const val MAX_READ_CHARS = 262_144
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024

        val METHODS: Set<String> = setOf(
            "workspace.list",
            "workspace.readText",
            "workspace.readBinary",
            "workspace.writeText",
            "artifact.list",
            "artifact.resolve",
        )
    }
}
