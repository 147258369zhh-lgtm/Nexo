package io.github.mangi.nexo.agent.skill

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.DiffLineKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillDiffHunk
import io.github.zhh_lgtm.nexo.kernel.api.SkillDiffLine
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDraftStatus
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionEvidence
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Atomic file-backed store for immutable Skill version snapshots and evidence-gated Diff drafts
 * under `context.filesDir/capability-center/skill-evolution/` (zero Room schema changes).
 * Supports both installed `SKILL.md` skills and `SkillRecipe`s.
 */
class SkillEvolutionHistoryStore(context: Context) {
    private val appContext = context.applicationContext
    private val rootDir = File(appContext.filesDir, "capability-center/skill-evolution")
    private val versionsRootDir = File(rootDir, "versions")
    private val draftsRootDir = File(rootDir, "drafts")

    fun computeContentSha256(body: String): String =
        sha256Hex(body.toByteArray(Charsets.UTF_8))

    fun verifyIntegrity(version: SkillImmutableVersion): Boolean =
        computeContentSha256(version.body) == version.contentSha256

    /**
     * Appends a new monotonic immutable version snapshot. Past versions are never mutated or overwritten.
     */
    fun appendVersion(
        skillId: String,
        title: String,
        description: String,
        body: String,
        tools: List<String> = emptyList(),
        parentVersion: Int? = null,
        triggerKind: SkillEvolutionTriggerKind = SkillEvolutionTriggerKind.NONE,
        evidenceRunId: String? = null,
        createdAtMs: Long = System.currentTimeMillis(),
    ): SkillImmutableVersion = synchronized(STORE_LOCK) {
        val dir = skillVersionsDir(skillId)
        check(dir.mkdirs() || dir.isDirectory) { "无法创建 Skill 历史版本目录" }
        val existingVersions = existingVersionNumbersLocked(dir)
        val latest = existingVersions.maxOrNull()
        val nextVersion = (latest ?: 0) + 1
        val resolvedParent = when {
            parentVersion != null -> {
                require(parentVersion in 1 until nextVersion) {
                    "parentVersion ($parentVersion) 必须位于 1..${nextVersion - 1}"
                }
                parentVersion
            }
            else -> latest
        }
        val targetFile = File(dir, "v$nextVersion.json")
        check(!targetFile.exists()) { "不可变版本 v$nextVersion 已存在，禁止覆盖" }

        val snapshot = SkillImmutableVersion(
            skillId = skillId,
            version = nextVersion,
            title = title.trim().ifBlank { skillId },
            description = description.trim(),
            body = body,
            tools = tools.map(String::trim).filter(String::isNotEmpty).distinct(),
            contentSha256 = computeContentSha256(body),
            parentVersion = resolvedParent,
            triggerKind = triggerKind,
            evidenceRunId = evidenceRunId?.trim()?.takeIf(String::isNotEmpty),
            createdAtMs = createdAtMs.coerceAtLeast(0L),
        )
        writeImmutableJsonLocked(targetFile, encodeVersion(snapshot))
        snapshot
    }

    /** Returns all SHA-256 verified immutable versions for [skillId], newest first. */
    fun listVersions(skillId: String): List<SkillImmutableVersion> = synchronized(STORE_LOCK) {
        val dir = skillVersionsDir(skillId)
        if (!dir.isDirectory) return@synchronized emptyList()
        dir.listFiles { f -> f.isFile && VERSION_FILE_PATTERN.matches(f.name) }
            .orEmpty()
            .mapNotNull { file -> runCatching { decodeVersion(JSONObject(file.readText(Charsets.UTF_8))) }.getOrNull() }
            .filter { it.skillId == skillId && verifyIntegrity(it) }
            .sortedByDescending(SkillImmutableVersion::version)
    }

    fun latestVersion(skillId: String): SkillImmutableVersion? =
        listVersions(skillId).firstOrNull()

    fun hasVersions(skillId: String): Boolean = synchronized(STORE_LOCK) {
        val dir = skillVersionsDir(skillId)
        dir.isDirectory && existingVersionNumbersLocked(dir).isNotEmpty()
    }

    /**
     * Reads a specific immutable version and strictly verifies its SHA-256 digest before returning.
     * Throws [IllegalStateException] if tampered or unreadable, returns `null` if the version does not exist.
     */
    fun getVerifiedVersion(skillId: String, version: Int): SkillImmutableVersion? = synchronized(STORE_LOCK) {
        require(version >= 1) { "版本号必须 >= 1" }
        val file = File(skillVersionsDir(skillId), "v$version.json")
        if (!file.isFile) return@synchronized null
        val decoded = runCatching { decodeVersion(JSONObject(file.readText(Charsets.UTF_8))) }.getOrElse { error ->
            throw IllegalStateException("SKILL_VERSION_CORRUPTED: 无法解析版本 v$version", error)
        }
        check(decoded.skillId == skillId && decoded.version == version) {
            "SKILL_VERSION_IDENTITY_MISMATCH: 版本元数据与请求不一致"
        }
        check(verifyIntegrity(decoded)) {
            "SKILL_VERSION_CHECKSUM_MISMATCH: 版本 v$version SHA-256 校验失败，已拒绝回滚"
        }
        decoded
    }

    fun listVersionedSkillIds(): List<String> = synchronized(STORE_LOCK) {
        if (!versionsRootDir.isDirectory) return@synchronized emptyList()
        versionsRootDir.listFiles { f -> f.isDirectory }
            .orEmpty()
            .mapNotNull { dir ->
                val sample = dir.listFiles { f -> f.isFile && VERSION_FILE_PATTERN.matches(f.name) }
                    ?.firstOrNull() ?: return@mapNotNull null
                runCatching { JSONObject(sample.readText(Charsets.UTF_8)).optString("skillId") }
                    .getOrNull()
                    ?.takeIf(String::isNotBlank)
            }
            .distinct()
            .sorted()
    }

    fun saveDraft(draft: SkillEvolutionDiffDraft): SkillEvolutionDiffDraft = synchronized(STORE_LOCK) {
        check(draftsRootDir.mkdirs() || draftsRootDir.isDirectory) { "无法创建 Skill 变更草稿目录" }
        val file = draftFile(draft.draftId)
        writeAtomicJsonLocked(file, encodeDraft(draft))
        draft
    }

    fun getDraft(draftId: String): SkillEvolutionDiffDraft? = synchronized(STORE_LOCK) {
        val file = draftFile(draftId)
        if (!file.isFile) return@synchronized null
        runCatching { decodeDraft(JSONObject(file.readText(Charsets.UTF_8))) }.getOrNull()
    }

    fun listDrafts(
        skillId: String? = null,
        status: SkillEvolutionDraftStatus? = null,
    ): List<SkillEvolutionDiffDraft> = synchronized(STORE_LOCK) {
        if (!draftsRootDir.isDirectory) return@synchronized emptyList()
        draftsRootDir.listFiles { f -> f.isFile && f.extension == "json" }
            .orEmpty()
            .mapNotNull { file -> runCatching { decodeDraft(JSONObject(file.readText(Charsets.UTF_8))) }.getOrNull() }
            .filter { draft ->
                (skillId.isNullOrBlank() || draft.skillId == skillId) &&
                    (status == null || draft.status == status)
            }
            .sortedByDescending(SkillEvolutionDiffDraft::createdAtMs)
    }

    fun updateDraftStatus(
        draftId: String,
        newStatus: SkillEvolutionDraftStatus,
    ): SkillEvolutionDiffDraft? = synchronized(STORE_LOCK) {
        val current = getDraft(draftId) ?: return@synchronized null
        val updated = current.copy(status = newStatus)
        writeAtomicJsonLocked(draftFile(draftId), encodeDraft(updated))
        updated
    }

    fun versionFileForTesting(skillId: String, version: Int): File =
        File(skillVersionsDir(skillId), "v$version.json")

    fun clearAllForTests() = synchronized(STORE_LOCK) {
        rootDir.deleteRecursively()
    }

    private fun skillVersionsDir(skillId: String): File =
        File(versionsRootDir, safeKey(skillId, "skill"))

    private fun draftFile(draftId: String): File =
        File(draftsRootDir, "${safeKey(draftId, "draft")}.json")

    private fun safeKey(raw: String, fallbackPrefix: String): String {
        val prefix = raw.lowercase()
            .replace(Regex("[^a-z0-9._-]"), "_")
            .trim('_', '.')
            .take(48)
            .ifBlank { fallbackPrefix }
        val hash = sha256Hex(raw.toByteArray(Charsets.UTF_8)).take(12)
        return "$prefix-$hash"
    }

    private fun existingVersionNumbersLocked(dir: File): List<Int> =
        dir.listFiles { f -> f.isFile }
            .orEmpty()
            .mapNotNull { file ->
                VERSION_FILE_PATTERN.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()
            }

    private fun writeImmutableJsonLocked(targetFile: File, json: JSONObject) {
        val parent = requireNotNull(targetFile.parentFile) { "历史目录无效" }
        check(parent.mkdirs() || parent.isDirectory) { "无法创建历史目录" }
        val tmp = File.createTempFile("nexo-skill-ver-", ".tmp", parent)
        try {
            tmp.writeText(json.toString(), Charsets.UTF_8)
            check(!targetFile.exists()) { "不可变版本已存在，禁止覆盖" }
            runCatching {
                Files.move(tmp.toPath(), targetFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }.getOrElse {
                check(!targetFile.exists()) { "不可变版本已存在，禁止覆盖" }
                Files.move(tmp.toPath(), targetFile.toPath())
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun writeAtomicJsonLocked(targetFile: File, json: JSONObject) {
        val parent = requireNotNull(targetFile.parentFile) { "草稿目录无效" }
        check(parent.mkdirs() || parent.isDirectory) { "无法创建草稿目录" }
        val tmp = File.createTempFile("nexo-skill-draft-", ".tmp", parent)
        try {
            tmp.writeText(json.toString(), Charsets.UTF_8)
            runCatching {
                Files.move(
                    tmp.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.getOrElse {
                Files.move(tmp.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun encodeVersion(v: SkillImmutableVersion): JSONObject = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("skillId", v.skillId)
        .put("version", v.version)
        .put("title", v.title)
        .put("description", v.description)
        .put("body", v.body)
        .put("tools", JSONArray(v.tools))
        .put("contentSha256", v.contentSha256)
        .put("parentVersion", v.parentVersion ?: JSONObject.NULL)
        .put("triggerKind", v.triggerKind.wireValue)
        .put("evidenceRunId", v.evidenceRunId ?: JSONObject.NULL)
        .put("createdAtMs", v.createdAtMs)

    private fun decodeVersion(json: JSONObject): SkillImmutableVersion = SkillImmutableVersion(
        skillId = json.getString("skillId"),
        version = json.getInt("version"),
        title = json.getString("title"),
        description = json.optString("description", ""),
        body = json.getString("body"),
        tools = json.optJSONArray("tools").toStringList(),
        contentSha256 = json.getString("contentSha256"),
        parentVersion = if (json.isNull("parentVersion")) null else json.optInt("parentVersion").takeIf { it >= 1 },
        triggerKind = SkillEvolutionTriggerKind.fromWireValue(json.optString("triggerKind")),
        evidenceRunId = json.optionalNonBlank("evidenceRunId"),
        createdAtMs = json.optLong("createdAtMs", 0L),
    )

    private fun encodeDraft(draft: SkillEvolutionDiffDraft): JSONObject = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("draftId", draft.draftId)
        .put("skillId", draft.skillId)
        .put("baseVersion", draft.baseVersion)
        .put("title", draft.title)
        .put("evidence", encodeEvidence(draft.evidence))
        .put("oldBody", draft.oldBody)
        .put("proposedBody", draft.proposedBody)
        .put("hunks", JSONArray().apply { draft.hunks.forEach { put(encodeHunk(it)) } })
        .put("addedLines", draft.addedLines)
        .put("removedLines", draft.removedLines)
        .put("summary", draft.summary)
        .put("createdAtMs", draft.createdAtMs)
        .put("status", draft.status.wireValue)

    private fun decodeDraft(json: JSONObject): SkillEvolutionDiffDraft {
        val hunksArr = json.getJSONArray("hunks")
        val hunks = (0 until hunksArr.length()).map { decodeHunk(hunksArr.getJSONObject(it)) }
        return SkillEvolutionDiffDraft(
            draftId = json.getString("draftId"),
            skillId = json.getString("skillId"),
            baseVersion = json.getInt("baseVersion"),
            title = json.getString("title"),
            evidence = decodeEvidence(json.getJSONObject("evidence")),
            oldBody = json.getString("oldBody"),
            proposedBody = json.getString("proposedBody"),
            hunks = hunks,
            addedLines = json.getInt("addedLines"),
            removedLines = json.getInt("removedLines"),
            summary = json.getString("summary"),
            createdAtMs = json.getLong("createdAtMs"),
            status = SkillEvolutionDraftStatus.fromWireValue(json.optString("status")),
        )
    }

    private fun encodeEvidence(e: SkillEvolutionEvidence): JSONObject = JSONObject()
        .put("runId", e.runId)
        .put("skillId", e.skillId)
        .put("triggerKind", e.triggerKind.wireValue)
        .put("errorCodes", JSONArray(e.errorCodes))
        .put("correctionExcerpt", e.correctionExcerpt)
        .put("verifiedTools", JSONArray(e.verifiedTools))
        .put("timestampMs", e.timestampMs)

    private fun decodeEvidence(json: JSONObject): SkillEvolutionEvidence = SkillEvolutionEvidence(
        runId = json.getString("runId"),
        skillId = json.getString("skillId"),
        triggerKind = SkillEvolutionTriggerKind.fromWireValue(json.getString("triggerKind")),
        errorCodes = json.optJSONArray("errorCodes").toStringList(),
        correctionExcerpt = json.optString("correctionExcerpt", ""),
        verifiedTools = json.optJSONArray("verifiedTools").toStringList(),
        timestampMs = json.optLong("timestampMs", 0L),
    )

    private fun encodeHunk(h: SkillDiffHunk): JSONObject = JSONObject()
        .put("oldStart", h.oldStart)
        .put("oldCount", h.oldCount)
        .put("newStart", h.newStart)
        .put("newCount", h.newCount)
        .put("lines", JSONArray().apply {
            h.lines.forEach { line ->
                put(
                    JSONObject()
                        .put("kind", line.kind.name)
                        .put("oldLineNumber", line.oldLineNumber ?: JSONObject.NULL)
                        .put("newLineNumber", line.newLineNumber ?: JSONObject.NULL)
                        .put("text", line.text),
                )
            }
        })

    private fun decodeHunk(json: JSONObject): SkillDiffHunk {
        val linesArr = json.getJSONArray("lines")
        val lines = (0 until linesArr.length()).map { idx ->
            val obj = linesArr.getJSONObject(idx)
            SkillDiffLine(
                kind = DiffLineKind.valueOf(obj.getString("kind")),
                oldLineNumber = if (obj.isNull("oldLineNumber")) null else obj.optInt("oldLineNumber").takeIf { it >= 1 },
                newLineNumber = if (obj.isNull("newLineNumber")) null else obj.optInt("newLineNumber").takeIf { it >= 1 },
                text = obj.getString("text"),
            )
        }
        return SkillDiffHunk(
            oldStart = json.getInt("oldStart"),
            oldCount = json.getInt("oldCount"),
            newStart = json.getInt("newStart"),
            newCount = json.getInt("newCount"),
            lines = lines,
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { idx -> optString(idx).takeIf(String::isNotBlank) }
    }

    private fun JSONObject.optionalNonBlank(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private companion object {
        const val SCHEMA_VERSION = 1
        val VERSION_FILE_PATTERN = Regex("^v([1-9][0-9]*)\\.json$")
        val STORE_LOCK = Any()
    }
}
