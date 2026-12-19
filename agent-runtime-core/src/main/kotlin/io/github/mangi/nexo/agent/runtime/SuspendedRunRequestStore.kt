package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.io.RandomAccessFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Atomic disk persistence for suspended `WAITING_FOR_APPROVAL` [AgentRuntimeWire.RunRequest]s
 * under `noBackupFilesDir/suspended-runs/<canonicalRunId>.json`, surviving process death.
 */
object SuspendedRunRequestStore {
    private const val DIR_NAME = "suspended-runs"
    private const val DEFAULT_TTL_MS = 48L * 60L * 60L * 1_000L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @Serializable
    private data class PersistedImage(
        val reference: String,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
        val preserveOriginal: Boolean = false,
    )

    @Serializable
    private data class PersistedHandoff(
        val id: String,
        val source: String,
        val payload: String,
        val dismissEntrySurfaceOnForegroundOperation: Boolean = false,
    )

    @Serializable
    private data class PersistedPreloadedSkill(
        val id: String,
        val tools: List<String> = emptyList(),
    )

    @Serializable
    private data class PersistedA2AGrant(
        val taskId: String,
        val messageId: String,
        val continuationCount: Int,
        val allowedTools: Set<String> = emptySet(),
        val allowedToolEffects: Set<String> = emptySet(),
        val originalGrantFingerprint: String = "",
        val currentGrantFingerprint: String = "",
        val pendingTool: String = "",
        val pendingEffect: String = "",
        val pendingArgumentsDigest: String = "",
    )

    @Serializable
    private data class PersistedRange(val first: Int, val last: Int)

    @Serializable
    private data class PersistedRunRequest(
        val rawRunId: String,
        val canonicalRunId: String,
        val savedAtMs: Long,
        val prompt: String,
        val config: ModelConfig,
        val images: List<PersistedImage> = emptyList(),
        val history: List<ConversationMessage> = emptyList(),
        val handoff: PersistedHandoff? = null,
        val modelSessionId: String = "",
        val operation: String = AgentRuntimeWire.OP_CHAT,
        val rewriteTargetMessageId: String? = null,
        val assistantScreenContext: String = "",
        val toolAllowlist: List<String>? = null,
        val toolDenylist: List<String> = emptyList(),
        val compactionSelection: PersistedRange? = null,
        val compactionSelections: List<PersistedRange> = emptyList(),
        val promptScopeJson: String = "{}",
        val a2aLocalApproval: PersistedA2AGrant? = null,
        val a2aContinuationCount: Int? = null,
        val a2aSettledCalls: List<String> = emptyList(),
        val quietProgress: Boolean = false,
        val directMediaArguments: String? = null,
        val preloadedWorkflowSkill: PersistedPreloadedSkill? = null,
        val onDeviceOnly: Boolean = false,
        val resumeFromApproval: Boolean = false,
        val resumedFromRunId: String? = null,
    )

    // Host and runtime processes may prune/delete the same snapshot. A replacement must
    // not slip between inspecting the owner of an older snapshot and deleting its file.
    private inline fun <T> locked(dir: File, action: () -> T): T {
        val lock = File(dir, ".suspension.lock")
        check(!Files.isSymbolicLink(lock.toPath()))
        return RandomAccessFile(lock, "rw").use { handle -> handle.channel.lock().use { action() } }
    }

    @Synchronized
    fun save(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = runCatching {
        val dir = storageDir(context)
        require(request.runId.isNotBlank())
        check((dir.isDirectory || dir.mkdirs()) && !Files.isSymbolicLink(dir.toPath()))
        val canonical = canonicalKey(request.runId)
        val payload = encodeRunRequestJson(request, nowMs)
        val target = File(dir, "$canonical.json")
        val tmp = File.createTempFile("run-", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            locked(dir) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }.onFailure { failure ->
        AndroidAgentLogger.warnThrottled("suspended_run_save_failed") {
            "Suspended run request persistence failed: type=${failure.safeLogType()}"
        }
    }.getOrDefault(false)

    @Synchronized
    fun load(context: Context, runId: String): AgentRuntimeWire.RunRequest? {
        if (runId.isBlank()) return null
        val owner = LegacyRunIds.runId(runId).value
        for (file in candidates(context, runId)) {
            if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            // A corrupt current file must not resurrect an older pre-migration payload.
            return readRequest(file)?.takeIf { LegacyRunIds.runId(it.runId).value == owner }
        }
        return null
    }

    private fun readRequest(file: File): AgentRuntimeWire.RunRequest? {
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            decodeRunRequestJson(file.readBytes().decodeToString(throwOnInvalidSequence = true))
        } catch (failure: Exception) {
            AndroidAgentLogger.warnThrottled("suspended_run_load_failed") {
                "Suspended run request load failed: type=${failure.safeLogType()}"
            }
            null
        }
    }

    fun exists(context: Context, runId: String): Boolean = load(context, runId) != null

    @Synchronized
    fun delete(context: Context, runId: String) {
        if (runId.isBlank()) return
        val owner = LegacyRunIds.runId(runId).value
        val dir = storageDir(context)
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        locked(dir) {
            for (file in candidates(context, runId)) {
                val request = readRequest(file) ?: continue
                if (LegacyRunIds.runId(request.runId).value != owner) continue
                if (!file.delete() && file.exists()) AndroidAgentLogger.warn("Suspended run request cleanup failed")
            }
        }
    }

    private fun candidates(context: Context, runId: String): List<File> {
        val dir = storageDir(context)
        if (Files.isSymbolicLink(dir.toPath())) return emptyList()
        return listOf(canonicalKey(runId), legacyKey(runId)).distinct().map { File(dir, "$it.json") }
    }

    @Synchronized
    fun pruneExpired(
        context: Context,
        maxAgeMs: Long = DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val dir = storageDir(context)
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return
        locked(dir) {
            dir.listFiles().orEmpty().forEach { file ->
                if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return@forEach
                val expired = when {
                    file.name.endsWith(".json") -> {
                        val time = try {
                            json.decodeFromString<PersistedRunRequest>(file.readText(Charsets.UTF_8)).savedAtMs
                        } catch (_: java.io.IOException) {
                            return@forEach
                        } catch (_: kotlinx.serialization.SerializationException) {
                            file.lastModified()
                        }
                        nowMs - time > maxAgeMs
                    }
                    file.name.endsWith(".tmp") || ".json.tmp." in file.name -> nowMs - file.lastModified() > 60_000L
                    else -> false
                }
                if (expired && !file.delete() && file.exists()) AndroidAgentLogger.warn("Expired suspension cleanup failed")
            }
        }
    }

    internal fun encodeRunRequestJson(
        request: AgentRuntimeWire.RunRequest,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val safeConfig = if (request.config.authMode == ProviderAuthModes.API_KEY) {
            request.config
        } else {
            request.config.copy(apiKey = "")
        }
        val dto = PersistedRunRequest(
            rawRunId = request.runId,
            canonicalRunId = canonicalKey(request.runId),
            savedAtMs = nowMs,
            prompt = request.prompt,
            config = safeConfig,
            images = request.images.map { img ->
                PersistedImage(
                    reference = img.reference,
                    mimeType = img.mimeType,
                    bytes = img.bytes,
                    width = img.width,
                    height = img.height,
                    source = img.source,
                    preserveOriginal = img.preserveOriginal,
                )
            },
            history = request.history,
            handoff = request.handoff?.let {
                PersistedHandoff(it.id, it.source, it.payload, it.dismissEntrySurfaceOnForegroundOperation)
            },
            modelSessionId = request.modelSessionId,
            operation = request.operation,
            rewriteTargetMessageId = request.rewriteTargetMessageId,
            assistantScreenContext = request.assistantScreenContext,
            toolAllowlist = request.toolPolicy.allowedTools,
            toolDenylist = request.toolPolicy.disallowedTools,
            compactionSelection = request.compactionSelection?.let { PersistedRange(it.first, it.last) },
            compactionSelections = request.compactionSelections.map { PersistedRange(it.first, it.last) },
            promptScopeJson = request.promptScope.toJson().toString(),
            a2aLocalApproval = request.a2aLocalApproval?.let {
                PersistedA2AGrant(
                    taskId = it.taskId,
                    messageId = it.messageId,
                    continuationCount = it.continuationCount,
                    allowedTools = it.allowedTools,
                    allowedToolEffects = it.allowedToolEffects,
                    originalGrantFingerprint = it.originalGrantFingerprint,
                    currentGrantFingerprint = it.currentGrantFingerprint,
                    pendingTool = it.pendingTool,
                    pendingEffect = it.pendingEffect,
                    pendingArgumentsDigest = it.pendingArgumentsDigest,
                )
            },
            a2aContinuationCount = request.a2aContinuationCount,
            a2aSettledCalls = request.a2aSettledCalls,
            quietProgress = request.quietProgress,
            directMediaArguments = request.directMediaArguments,
            preloadedWorkflowSkill = request.preloadedWorkflowSkill?.let {
                PersistedPreloadedSkill(it.id, it.tools)
            },
            onDeviceOnly = request.onDeviceOnly,
            resumeFromApproval = request.resumeFromApproval,
            resumedFromRunId = request.resumedFromRunId,
        )
        return json.encodeToString(dto)
    }

    /** A recognized snapshot cannot fall through to the less restrictive prompt-only path. */
    fun decodeSubmission(raw: String, owner: io.github.zhh_lgtm.nexo.kernel.api.RunId): AgentRuntimeWire.RunRequest? {
        if (raw.isBlank()) return null
        // Ordinary submissions may carry only metadata. A malformed object must never
        // fall back to that path since it could contain a damaged suspended request.
        if (!raw.trimStart().startsWith("{")) return null
        val payload = org.json.JSONObject(raw)
        if (!payload.has("rawRunId") && !payload.has("canonicalRunId") && !payload.has("savedAtMs")) return null
        val request = requireNotNull(decodeRunRequestJson(raw)) { "INVALID_SUSPENSION" }
        require(!request.resumeFromApproval && request.resumedFromRunId == null) { "APPROVAL_ENTRY_REQUIRED" }
        require(LegacyRunIds.runId(request.runId) == owner) { "SUSPENSION_OWNER_MISMATCH" }
        return request
    }

    internal fun decodeRunRequestJson(raw: String): AgentRuntimeWire.RunRequest? {
        if (raw.isBlank()) return null
        val dto = runCatching { json.decodeFromString<PersistedRunRequest>(raw) }.getOrNull() ?: return null
        if (dto.rawRunId.isBlank() || dto.canonicalRunId !in setOf(canonicalKey(dto.rawRunId), legacyKey(dto.rawRunId))) return null
        return AgentRuntimeWire.RunRequest(
            runId = dto.rawRunId,
            prompt = dto.prompt,
            config = dto.config,
            images = dto.images.map { img ->
                AgentToolProtocol.ModelImage(
                    reference = img.reference,
                    mimeType = img.mimeType,
                    bytes = img.bytes,
                    width = img.width,
                    height = img.height,
                    source = img.source,
                    preserveOriginal = img.preserveOriginal,
                )
            },
            history = dto.history,
            handoff = dto.handoff?.let {
                AgentRuntimeWire.EntryHandoff(it.id, it.source, it.payload, it.dismissEntrySurfaceOnForegroundOperation)
            },
            modelSessionId = dto.modelSessionId,
            operation = dto.operation,
            rewriteTargetMessageId = dto.rewriteTargetMessageId,
            assistantScreenContext = dto.assistantScreenContext,
            toolPolicy = AgentToolPolicy(dto.toolAllowlist, dto.toolDenylist),
            compactionSelection = dto.compactionSelection?.let { it.first..it.last },
            compactionSelections = dto.compactionSelections.map { it.first..it.last },
            promptScope = PromptRunScope.fromJson(dto.promptScopeJson),
            a2aLocalApproval = dto.a2aLocalApproval?.let {
                AgentRuntimeWire.A2ALocalApprovalGrant(
                    taskId = it.taskId,
                    messageId = it.messageId,
                    continuationCount = it.continuationCount,
                    allowedTools = it.allowedTools,
                    allowedToolEffects = it.allowedToolEffects,
                    originalGrantFingerprint = it.originalGrantFingerprint,
                    currentGrantFingerprint = it.currentGrantFingerprint,
                    pendingTool = it.pendingTool,
                    pendingEffect = it.pendingEffect,
                    pendingArgumentsDigest = it.pendingArgumentsDigest,
                )
            },
            a2aContinuationCount = dto.a2aContinuationCount,
            a2aSettledCalls = dto.a2aSettledCalls,
            quietProgress = dto.quietProgress,
            directMediaArguments = dto.directMediaArguments,
            preloadedWorkflowSkill = dto.preloadedWorkflowSkill?.let {
                AgentRuntimeWire.PreloadedWorkflowSkill(it.id, it.tools)
            },
            onDeviceOnly = dto.onDeviceOnly,
            resumeFromApproval = dto.resumeFromApproval,
            resumedFromRunId = dto.resumedFromRunId,
        )
    }

    // Historical escaping folded ":" into "_". Separate the filename namespaces
    // and verify the embedded owner when reading a pre-migration snapshot.
    private fun canonicalKey(runId: String): String {
        val canonical = LegacyRunIds.runId(runId).value
        if (':' !in canonical && '_' !in canonical && canonical.length <= 230) return canonical
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return "~" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun legacyKey(runId: String): String {
        val canonical = if (runId.startsWith("run-")) runId else LegacyRunIds.runId(runId).value
        return canonical.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    private fun storageDir(context: Context): File {
        val app = context.applicationContext ?: context
        val base = runCatching { app.noBackupFilesDir }.getOrNull() ?: app.filesDir
        return File(base, DIR_NAME)
    }
}
