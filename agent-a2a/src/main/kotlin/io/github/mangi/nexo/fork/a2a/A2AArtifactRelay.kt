package io.github.mangi.nexo.fork.a2a

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

@Serializable
data class RelayArtifactEnvelope(
    val relayId: String,
    val sourceDeviceId: String,
    val targetPeerId: String,
    val taskId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String,
    val base64Payload: String? = null,
    val chunkedStreamRef: String? = null,
    val createdAt: Long,
) {
    fun toA2AArtifact(): A2AArtifact {
        val meta = buildJsonObject {
            put("relayId", relayId); put("sourceDeviceId", sourceDeviceId); put("targetPeerId", targetPeerId)
            put("taskId", taskId); put("sizeBytes", sizeBytes); put("sha256", sha256); put("createdAt", createdAt)
        }
        val part = if (base64Payload != null) {
            A2APart(raw = base64Payload, filename = fileName, mediaType = mimeType, metadata = meta)
        } else {
            A2APart(url = chunkedStreamRef, filename = fileName, mediaType = mimeType, metadata = meta)
        }
        return A2AArtifact(relayId, fileName, "cross-device relay artifact ($taskId)", listOf(part), meta)
    }

    fun toJson(): String = A2A_JSON.encodeToString(this)

    companion object {
        fun fromA2AArtifact(artifact: A2AArtifact): RelayArtifactEnvelope? {
            val part = artifact.parts.firstOrNull() ?: return null
            val meta: JsonObject = part.metadata ?: artifact.metadata ?: return null
            val fileName = part.filename ?: artifact.name ?: return null
            val sha256 = meta["sha256"]?.jsonPrimitive?.contentOrNull ?: return null
            val taskId = meta["taskId"]?.jsonPrimitive?.contentOrNull ?: return null
            val sourceDeviceId = meta["sourceDeviceId"]?.jsonPrimitive?.contentOrNull ?: return null
            val targetPeerId = meta["targetPeerId"]?.jsonPrimitive?.contentOrNull ?: return null
            val sizeBytes = meta["sizeBytes"]?.jsonPrimitive?.longOrNull ?: return null
            if ((part.raw == null) == (part.url == null)) return null
            return RelayArtifactEnvelope(
                artifact.artifactId, sourceDeviceId, targetPeerId, taskId, fileName,
                part.mediaType ?: "application/octet-stream", sizeBytes, sha256,
                part.raw, part.url, meta["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }
    }
}

@Serializable
data class RelayComputeRequest(
    val taskId: String,
    val sourceDeviceId: String,
    val targetPeerId: String,
    val prompt: String,
    val inputArtifacts: List<RelayArtifactEnvelope> = emptyList(),
    val createdAt: Long,
)

@Serializable
data class RelayComputeResult(
    val taskId: String,
    val peerId: String,
    val ok: Boolean,
    val summary: String,
    val outputArtifacts: List<RelayArtifactEnvelope> = emptyList(),
    val errorCode: String? = null,
)

fun interface RelayComputePeerTransport {
    suspend fun execute(request: RelayComputeRequest): RelayComputeResult
}

sealed interface ArtifactRelayResult<out T> {
    data class Success<T>(val value: T) : ArtifactRelayResult<T>
    data class Rejected(val code: String, val message: String) : ArtifactRelayResult<Nothing>
}

data class MaterializedComputeResult(
    val taskId: String,
    val ok: Boolean,
    val summary: String,
    val materializedFiles: List<File>,
    val rejectedOutputs: List<String> = emptyList(),
)

/**
 * Bidirectional Cross-Device A2A Task & Artifact Relay (isolated `:a2a` safe; zero data/storage refs).
 * Enforces workspace confinement, symlink rejection, inline/stream size limits, SHA-256 verification,
 * and Option B RL4 credential/private-file egress blocking before outbound relay.
 */
class A2AArtifactRelay(
    private val maxInlineBytes: Long = DEFAULT_MAX_INLINE_BYTES,
    private val maxStreamedBytes: Long = DEFAULT_MAX_STREAMED_BYTES,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { "relay-${UUID.randomUUID().toString().take(12)}" },
) {
    init {
        require(maxInlineBytes in 1L..DEFAULT_MAX_STREAMED_BYTES && maxStreamedBytes >= maxInlineBytes) {
            "Invalid relay size bounds"
        }
    }

    fun packFile(
        workspaceRoot: File,
        sourceFile: File,
        sourceDeviceId: String,
        targetPeerId: String,
        taskId: String,
        mimeType: String? = null,
        chunkedStreamRef: String? = null,
        explicitlyAuthorizedByOwner: Boolean = false,
    ): ArtifactRelayResult<RelayArtifactEnvelope> {
        validateTaskId(taskId)?.let { return it }
        if (sourceDeviceId.isBlank() || targetPeerId.isBlank()) {
            return ArtifactRelayResult.Rejected(CODE_INVALID_PEER, "sourceDeviceId and targetPeerId required")
        }
        val confined = resolveConfinedExistingFile(workspaceRoot, sourceFile)
            ?: return ArtifactRelayResult.Rejected(CODE_PATH_TRAVERSAL, "Source escapes workspace or is a symlink")
        validateSafeRelativePath(confined.relativePath)?.let { return it }

        val sizeBytes = confined.file.length()
        if (sizeBytes < 0L || sizeBytes > maxStreamedBytes) {
            return ArtifactRelayResult.Rejected(CODE_FILE_TOO_LARGE, "Artifact exceeds streamed limit ($maxStreamedBytes B)")
        }
        val useStreamRef = !chunkedStreamRef.isNullOrBlank()
        if (!useStreamRef && sizeBytes > maxInlineBytes) {
            return ArtifactRelayResult.Rejected(CODE_INLINE_TOO_LARGE, "Artifact exceeds inline limit ($maxInlineBytes B)")
        }
        checkOutboundRl4Guard(confined.relativePath, readContentSample(confined.file, MAX_RL4_SCAN_BYTES), targetPeerId, explicitlyAuthorizedByOwner)
            ?.let { return it }

        val sha256 = sha256File(confined.file)
        val base64 = if (useStreamRef) null else Base64.getEncoder().encodeToString(confined.file.readBytes())
        return ArtifactRelayResult.Success(
            RelayArtifactEnvelope(
                idGenerator(), sourceDeviceId.trim(), targetPeerId.trim(), taskId.trim(), confined.relativePath,
                mimeType?.trim().takeIf { !it.isNullOrEmpty() } ?: inferMimeType(confined.relativePath),
                sizeBytes, sha256, base64, chunkedStreamRef?.trim()?.takeIf(String::isNotEmpty), clockMs(),
            ),
        )
    }

    fun unpackEnvelope(envelope: RelayArtifactEnvelope, workspaceRoot: File): ArtifactRelayResult<File> {
        validateEnvelopeMetadata(envelope, requireInline = true)?.let { return it }
        val encoded = envelope.base64Payload ?: return ArtifactRelayResult.Rejected(CODE_MISSING_PAYLOAD, "base64Payload missing")
        if (encoded.length.toLong() > ((maxInlineBytes + 2L) / 3L) * 4L + 16L) {
            return ArtifactRelayResult.Rejected(CODE_INLINE_TOO_LARGE, "Encoded payload exceeds inline limit")
        }
        val decoded = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
            ?: return ArtifactRelayResult.Rejected(CODE_INVALID_BASE64, "Malformed base64 payload")
        if (decoded.size.toLong() > maxInlineBytes) return ArtifactRelayResult.Rejected(CODE_INLINE_TOO_LARGE, "Decoded size exceeds limit")
        if (decoded.size.toLong() != envelope.sizeBytes) {
            return ArtifactRelayResult.Rejected(CODE_SIZE_MISMATCH, "Size mismatch: declared=${envelope.sizeBytes}, actual=${decoded.size}")
        }
        if (!ImSignatureCrypto.constantTimeEquals(envelope.sha256.lowercase(Locale.ROOT), sha256Bytes(decoded))) {
            return ArtifactRelayResult.Rejected(CODE_SHA256_MISMATCH, "Artifact SHA-256 verification failed")
        }
        val target = resolveMaterializationTarget(workspaceRoot, envelope.taskId, envelope.fileName)
            ?: return ArtifactRelayResult.Rejected(CODE_PATH_TRAVERSAL, "Target escapes /workspace/relay/${envelope.taskId}/")
        return writeAtomically(target, decoded)
    }

    fun unpackStreamedEnvelope(envelope: RelayArtifactEnvelope, inputStream: InputStream, workspaceRoot: File): ArtifactRelayResult<File> {
        validateEnvelopeMetadata(envelope, requireInline = false)?.let { return it }
        if (envelope.chunkedStreamRef.isNullOrBlank()) return ArtifactRelayResult.Rejected(CODE_MISSING_PAYLOAD, "chunkedStreamRef missing")
        val target = resolveMaterializationTarget(workspaceRoot, envelope.taskId, envelope.fileName)
            ?: return ArtifactRelayResult.Rejected(CODE_PATH_TRAVERSAL, "Target escapes /workspace/relay/${envelope.taskId}/")
        val parent = target.parentFile ?: return ArtifactRelayResult.Rejected(CODE_IO_ERROR, "Invalid parent")
        if (!parent.exists() && !parent.mkdirs()) return ArtifactRelayResult.Rejected(CODE_IO_ERROR, "Unable to mkdir relay dir")
        val tmp = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileOutputStream(tmp).use { fos ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = inputStream.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > maxStreamedBytes) return ArtifactRelayResult.Rejected(CODE_FILE_TOO_LARGE, "Stream exceeds limit")
                    digest.update(buf, 0, read)
                    fos.write(buf, 0, read)
                }
                fos.flush()
            }
            if (total != envelope.sizeBytes) return ArtifactRelayResult.Rejected(CODE_SIZE_MISMATCH, "Stream size mismatch")
            val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (!ImSignatureCrypto.constantTimeEquals(envelope.sha256.lowercase(Locale.ROOT), actualSha)) {
                return ArtifactRelayResult.Rejected(CODE_SHA256_MISMATCH, "Streamed SHA-256 mismatch")
            }
            moveIntoPlace(tmp, target)
            ArtifactRelayResult.Success(target)
        } catch (failure: Exception) {
            ArtifactRelayResult.Rejected(CODE_IO_ERROR, failure.message ?: "Streamed unpack failed")
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    /** Packs workspace inputs -> dispatches to peer compute node -> verifies & materializes outputs under `/workspace/relay/<taskId>/`. */
    suspend fun delegateCompute(
        workspaceRoot: File,
        taskId: String,
        sourceDeviceId: String,
        targetPeerId: String,
        prompt: String,
        inputFiles: List<File>,
        transport: RelayComputePeerTransport,
        explicitlyAuthorizedByOwner: Boolean = false,
    ): ArtifactRelayResult<MaterializedComputeResult> {
        validateTaskId(taskId)?.let { return it }
        if (prompt.isBlank()) return ArtifactRelayResult.Rejected(CODE_INVALID_REQUEST, "Compute prompt blank")
        val packedInputs = mutableListOf<RelayArtifactEnvelope>()
        for (file in inputFiles) {
            when (val packed = packFile(workspaceRoot, file, sourceDeviceId, targetPeerId, taskId, explicitlyAuthorizedByOwner = explicitlyAuthorizedByOwner)) {
                is ArtifactRelayResult.Success -> packedInputs += packed.value
                is ArtifactRelayResult.Rejected -> return packed
            }
        }
        val request = RelayComputeRequest(taskId.trim(), sourceDeviceId.trim(), targetPeerId.trim(), prompt.trim(), packedInputs, clockMs())
        val response = runCatching { transport.execute(request) }.getOrElse {
            return ArtifactRelayResult.Rejected(CODE_TRANSPORT_ERROR, it.message ?: "Peer relay transport failed")
        }
        val materialized = mutableListOf<File>()
        val rejectedOutputs = mutableListOf<String>()
        for (output in response.outputArtifacts) {
            val normalized = if (output.taskId == request.taskId) output else output.copy(taskId = request.taskId)
            when (val unpacked = unpackEnvelope(normalized, workspaceRoot)) {
                is ArtifactRelayResult.Success -> materialized += unpacked.value
                is ArtifactRelayResult.Rejected -> rejectedOutputs += "${output.fileName}:${unpacked.code}"
            }
        }
        return ArtifactRelayResult.Success(
            MaterializedComputeResult(request.taskId, response.ok && rejectedOutputs.isEmpty(), response.summary, materialized, rejectedOutputs),
        )
    }

    private fun validateEnvelopeMetadata(envelope: RelayArtifactEnvelope, requireInline: Boolean): ArtifactRelayResult.Rejected? {
        validateTaskId(envelope.taskId)?.let { return it }
        validateSafeRelativePath(envelope.fileName)?.let { return it }
        if (envelope.relayId.isBlank() || envelope.sourceDeviceId.isBlank() || envelope.targetPeerId.isBlank()) {
            return ArtifactRelayResult.Rejected(CODE_INVALID_REQUEST, "Relay identity metadata missing")
        }
        val limit = if (requireInline) maxInlineBytes else maxStreamedBytes
        if (envelope.sizeBytes < 0L || envelope.sizeBytes > limit) {
            return ArtifactRelayResult.Rejected(if (requireInline) CODE_INLINE_TOO_LARGE else CODE_FILE_TOO_LARGE, "Artifact size exceeds limit")
        }
        return if (!SHA256_HEX_PATTERN.matches(envelope.sha256.lowercase(Locale.ROOT))) {
            ArtifactRelayResult.Rejected(CODE_SHA256_MISMATCH, "Invalid SHA-256 format")
        } else null
    }

    private fun checkOutboundRl4Guard(
        relativeName: String,
        sampleBytes: ByteArray,
        targetPeerId: String,
        explicitlyAuthorizedByOwner: Boolean,
    ): ArtifactRelayResult.Rejected? {
        if (explicitlyAuthorizedByOwner) return null
        val sensitiveFile = isSensitiveFilename(relativeName)
        val sensitiveBody = !sensitiveFile && looksLikeSensitiveTextContent(sampleBytes)
        if (!sensitiveFile && !sensitiveBody) return null
        val decision = PolicyEngine.evaluate(
            PolicyRequest(
                origin = PolicyOrigin.A2A_REMOTE, actionName = "a2a_artifact_relay", risk = PolicyRisk.EXTERNAL_EGRESS,
                effectClass = EffectClass.EXTERNAL_SIDE_EFFECT, dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
                target = relativeName, a2aPeerAllowed = true, a2aPeerId = targetPeerId, learnableScope = false,
            ),
            AgentPermissionMode.FULL_ACCESS,
        )
        val detail = if (sensitiveFile) "敏感凭据文件（$relativeName）" else "高敏私钥/令牌/验证码内容"
        val rl4 = (decision as? PolicyDecision.AskUser)?.redLine == HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS
        return ArtifactRelayResult.Rejected(CODE_RL4_SENSITIVE_BLOCKED, if (rl4) "RL4 高敏外发拦截：$detail，需本机明确授权" else "禁止未经授权中继：$detail")
    }

    private data class ConfinedFile(val file: File, val relativePath: String)

    private fun resolveConfinedExistingFile(workspaceRoot: File, sourceFile: File): ConfinedFile? {
        if (!workspaceRoot.isDirectory || !sourceFile.exists() || !sourceFile.isFile) return null
        if (hasSymlinkAlongPath(workspaceRoot, sourceFile)) return null
        val rootCanonical = runCatching { workspaceRoot.canonicalFile }.getOrNull() ?: return null
        val fileCanonical = runCatching { sourceFile.canonicalFile }.getOrNull() ?: return null
        val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
        if (!fileCanonical.path.startsWith(rootPrefix)) return null
        val relative = fileCanonical.path.removePrefix(rootPrefix).replace('\\', '/')
        return if (relative.isEmpty()) null else ConfinedFile(fileCanonical, relative)
    }

    private fun resolveMaterializationTarget(workspaceRoot: File, taskId: String, safeRelativeName: String): File? {
        val rootCanonical = runCatching { workspaceRoot.canonicalFile }.getOrNull() ?: return null
        val relayTaskDir = File(File(rootCanonical, RELAY_SUBDIR), taskId)
        val candidate = File(relayTaskDir, safeRelativeName)
        val candidateCanonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val relayTaskCanonical = runCatching { relayTaskDir.canonicalFile }.getOrNull() ?: return null
        val requiredPrefix = relayTaskCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
        if (!candidateCanonical.path.startsWith(requiredPrefix)) return null
        return if (hasSymlinkAlongPath(rootCanonical, candidate)) null else candidateCanonical
    }

    private fun hasSymlinkAlongPath(root: File, target: File): Boolean {
        val rootAbs = root.toPath().toAbsolutePath().normalize()
        var cursor: java.nio.file.Path? = target.toPath().toAbsolutePath().normalize()
        while (cursor != null && cursor.startsWith(rootAbs)) {
            if (Files.exists(cursor) && Files.isSymbolicLink(cursor)) return true
            if (cursor == rootAbs) break
            cursor = cursor.parent
        }
        return false
    }

    private fun writeAtomically(target: File, bytes: ByteArray): ArtifactRelayResult<File> {
        val parent = target.parentFile ?: return ArtifactRelayResult.Rejected(CODE_IO_ERROR, "Invalid target parent")
        if (!parent.exists() && !parent.mkdirs()) return ArtifactRelayResult.Rejected(CODE_IO_ERROR, "Failed to mkdir relay dir")
        val tmp = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
        return try {
            FileOutputStream(tmp).use { it.write(bytes); it.flush() }
            moveIntoPlace(tmp, target)
            ArtifactRelayResult.Success(target)
        } catch (failure: Exception) {
            ArtifactRelayResult.Rejected(CODE_IO_ERROR, failure.message ?: "Materialize failed")
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun moveIntoPlace(tmp: File, target: File) {
        try { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: Exception) { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    companion object {
        const val DEFAULT_MAX_INLINE_BYTES: Long = 8L * 1024L * 1024L
        const val DEFAULT_MAX_STREAMED_BYTES: Long = 64L * 1024L * 1024L
        const val RELAY_SUBDIR: String = "relay"
        private const val MAX_RL4_SCAN_BYTES = 256 * 1024

        const val CODE_PATH_TRAVERSAL = "RELAY_PATH_TRAVERSAL"; const val CODE_INLINE_TOO_LARGE = "RELAY_INLINE_TOO_LARGE"
        const val CODE_FILE_TOO_LARGE = "RELAY_FILE_TOO_LARGE"; const val CODE_SHA256_MISMATCH = "RELAY_SHA256_MISMATCH"
        const val CODE_SIZE_MISMATCH = "RELAY_SIZE_MISMATCH"; const val CODE_INVALID_BASE64 = "RELAY_INVALID_BASE64"
        const val CODE_MISSING_PAYLOAD = "RELAY_MISSING_PAYLOAD"; const val CODE_INVALID_PEER = "RELAY_INVALID_PEER"
        const val CODE_INVALID_REQUEST = "RELAY_INVALID_REQUEST"; const val CODE_RL4_SENSITIVE_BLOCKED = "RL4_SENSITIVE_ARTIFACT_BLOCKED"
        const val CODE_TRANSPORT_ERROR = "RELAY_TRANSPORT_ERROR"; const val CODE_IO_ERROR = "RELAY_IO_ERROR"

        private val TASK_ID_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
        private val SHA256_HEX_PATTERN = Regex("^[0-9a-f]{64}$")
        private val DRIVE_PREFIX_PATTERN = Regex("^[A-Za-z]:")
        private val SENSITIVE_EXACT_NAMES = setOf(
            ".env", "cookies.json", "cookies.txt", "cookies.sqlite",
            "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "authorized_keys",
            "credentials.json", "secrets.json", "secrets.yaml", "secrets.yml",
            ".netrc", ".npmrc", ".pypirc", "keystore.jks", "passwords.txt", "passwords.csv",
        )
        private val SENSITIVE_EXTENSIONS = setOf("pem", "key", "p12", "pfx", "jks", "kdbx", "env")
        private val SENSITIVE_NAME_MARKERS = listOf("private_key", "sms_otp", "otp_code", "credential", "secret", "cookie", "passwd")
        private val SENSITIVE_CONTENT_PATTERN = Regex(
            """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|\b(?:AKIA|ASIA)[A-Z0-9]{16}\b|\b(?:gh[pousr]_|github_pat_|xox[baprs]-|sk-)[A-Za-z0-9_-]{12,}|(?:验证码|校验码)\s*[:：]?\s*\d{4,8}""",
            RegexOption.IGNORE_CASE,
        )

        fun validateTaskId(taskId: String): ArtifactRelayResult.Rejected? {
            val trimmed = taskId.trim()
            return if (!TASK_ID_PATTERN.matches(trimmed) || trimmed == "." || trimmed == ".." || trimmed.contains("..")) {
                ArtifactRelayResult.Rejected(CODE_PATH_TRAVERSAL, "Invalid relay taskId")
            } else null
        }

        fun validateSafeRelativePath(path: String): ArtifactRelayResult.Rejected? {
            if (path.isBlank() || path.length > 240) return ArtifactRelayResult.Rejected(CODE_PATH_TRAVERSAL, "Filename blank or too long")
            if (path.startsWith("/") || path.startsWith("\\") || path.contains('\\') || path.contains('\u0000') ||
                DRIVE_PREFIX_PATTERN.containsMatchIn(path) || path.any(Char::isISOControl)
            ) return ArtifactRelayResult.Rejected(CODE_PATH_TRAVERSAL, "Absolute or unsafe path rejected")
            if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                return ArtifactRelayResult.Rejected(CODE_PATH_TRAVERSAL, "Path traversal segment rejected")
            }
            return null
        }

        fun isSensitiveFilename(relativePath: String): Boolean {
            val base = relativePath.substringAfterLast('/').lowercase(Locale.ROOT)
            if (base in SENSITIVE_EXACT_NAMES || base.startsWith(".env.")) return true
            return base.substringAfterLast('.', "") in SENSITIVE_EXTENSIONS || SENSITIVE_NAME_MARKERS.any(base::contains)
        }

        private fun looksLikeSensitiveTextContent(sample: ByteArray): Boolean =
            sample.isNotEmpty() && sample.none { it == 0.toByte() } &&
                SENSITIVE_CONTENT_PATTERN.containsMatchIn(sample.toString(Charsets.UTF_8))

        private fun readContentSample(file: File, maxBytes: Int): ByteArray = runCatching {
            val len = minOf(file.length(), maxBytes.toLong()).toInt().coerceAtLeast(0)
            if (len == 0) return@runCatching ByteArray(0)
            FileInputStream(file).use { fis ->
                val out = ByteArray(len); var offset = 0
                while (offset < len) { val r = fis.read(out, offset, len - offset); if (r <= 0) break; offset += r }
                if (offset == len) out else out.copyOf(offset)
            }
        }.getOrDefault(ByteArray(0))

        fun sha256Bytes(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun sha256File(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(16 * 1024)
                while (true) { val r = fis.read(buf); if (r < 0) break; digest.update(buf, 0, r) }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        private fun inferMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "txt", "log", "csv" -> "text/plain"; "md" -> "text/markdown"; "json" -> "application/json"
            "pdf" -> "application/pdf"; "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"
            "zip" -> "application/zip"; else -> "application/octet-stream"
        }
    }
}
