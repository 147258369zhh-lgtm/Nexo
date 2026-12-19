package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

data class SkillUpdateState(
    val checkedAt: Long = 0L,
    val updates: List<SkillMarketItem> = emptyList(),
    val failedSourceCount: Int = 0,
    val error: String? = null,
)

class SkillUpdateStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "capability-center/skill-updates.json")

    @Synchronized
    fun read(): SkillUpdateState {
        if (!file.isFile) return SkillUpdateState()
        return runCatching {
            val bytes = file.inputStream().use { it.readNBytes(MAX_CACHE_BYTES + 1) }
            require(bytes.size <= MAX_CACHE_BYTES)
            val root = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            require(root.optInt("version") == VERSION)
            val updates = root.optJSONArray("updates") ?: JSONArray()
            require(updates.length() <= MAX_UPDATES)
            SkillUpdateState(
                checkedAt = root.optLong("checkedAt", 0L).coerceAtLeast(0L),
                updates = buildList {
                    for (index in 0 until updates.length()) {
                        updates.optJSONObject(index)?.let(::parseItem)?.let(::add)
                    }
                }.distinctBy(SkillMarketItem::key),
                failedSourceCount = root.optInt("failedSourceCount", 0)
                    .coerceIn(0, MAX_SOURCES),
                error = root.optionalString("error")?.take(500),
            )
        }.getOrElse { failure ->
            failure.rethrowMarketCancellation()
            AndroidAgentLogger.warn("Skill update cache unavailable: type=${failure.javaClass.simpleName}")
            SkillUpdateState()
        }
    }

    @Synchronized
    fun write(state: SkillUpdateState) {
        val root = JSONObject()
            .put("version", VERSION)
            .put("checkedAt", state.checkedAt.coerceAtLeast(0L))
            .put("failedSourceCount", state.failedSourceCount.coerceIn(0, MAX_SOURCES))
            .put("error", state.error?.take(500) ?: JSONObject.NULL)
            .put("updates", JSONArray().also { values ->
                state.updates.take(MAX_UPDATES).forEach { values.put(encodeItem(it)) }
            })
        val parent = requireNotNull(file.parentFile) { "Skill 更新记录目录无效" }
        check(parent.mkdirs() || parent.isDirectory) { "无法创建 Skill 更新记录目录" }
        val temporary = File.createTempFile("nexo-skill-updates-", ".tmp", parent)
        try {
            val bytes = root.toString().toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_CACHE_BYTES)
            temporary.writeBytes(bytes)
            try {
                Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }

    private fun encodeItem(item: SkillMarketItem): JSONObject = JSONObject()
        .put("sourceId", item.sourceId)
        .put("sourceName", item.sourceName)
        .put("sourceType", item.sourceType)
        .put("trust", item.trust)
        .put("skillId", item.skillId)
        .put("displayName", item.displayName)
        .put("description", item.description)
        .put("version", item.version ?: JSONObject.NULL)
        .put("publisher", item.publisher ?: JSONObject.NULL)
        .put("repository", item.repository ?: JSONObject.NULL)
        .put("ref", item.ref ?: JSONObject.NULL)
        .put("path", item.path ?: JSONObject.NULL)
        .put("archiveUrl", item.archiveUrl ?: JSONObject.NULL)
        .put("archiveMirrors", JSONArray(item.archiveMirrors))
        .put("archiveSha256", item.archiveSha256 ?: JSONObject.NULL)
        .put("tags", JSONArray(item.tags))
        .put("usage", item.usage ?: JSONObject.NULL)
        .put("dependencies", JSONArray(item.dependencies))
        .put("dependenciesDeclared", item.dependenciesDeclared)
        .put("permissions", JSONArray(item.permissions))
        .put("releaseNotes", item.releaseNotes ?: JSONObject.NULL)

    private fun parseItem(value: JSONObject): SkillMarketItem? = runCatching {
        val sourceId = value.optString("sourceId").trim()
        val sourceName = value.optString("sourceName").trim()
        val sourceType = value.optString("sourceType").trim()
        val trust = value.optString("trust").trim()
        val skillId = value.optString("skillId").trim()
        val displayName = value.optString("displayName").trim()
        require(sourceId.isNotEmpty() && sourceName.isNotEmpty())
        require(sourceType in setOf(SkillSourceType.GITHUB_REPOSITORY, SkillSourceType.GITLAB_REPOSITORY, SkillSourceType.GITEE_REPOSITORY, SkillSourceType.HTTP_CATALOG))
        require(trust in setOf(SkillSourceTrust.OFFICIAL, SkillSourceTrust.CURATED, SkillSourceTrust.COMMUNITY, SkillSourceTrust.CUSTOM))
        require(SKILL_ID.matches(skillId) && displayName.length in 1..120)
        val digest = value.optionalString("archiveSha256")
        require(digest == null || ARCHIVE_SHA.matches(digest))
        val archive = value.optionalString("archiveUrl")
        require(archive == null || (archive.length <= 2_048 && validArchiveUrl(archive) != null))
        SkillMarketItem(
            sourceId = sourceId.take(128),
            sourceName = sourceName.take(80),
            sourceType = sourceType,
            trust = trust,
            skillId = skillId,
            displayName = displayName,
            description = value.optString("description").take(2_048),
            version = value.optionalString("version")?.take(64),
            publisher = value.optionalString("publisher")?.take(160),
            repository = value.optionalString("repository")?.take(300),
            ref = value.optionalString("ref")?.take(128),
            path = value.optionalString("path")?.take(1_000),
            archiveUrl = archive,
            archiveMirrors = value.stringList("archiveMirrors").mapNotNull(::validArchiveUrl).take(8),
            archiveSha256 = digest?.lowercase(),
            tags = value.stringList("tags").take(16),
            usage = value.optionalString("usage")?.take(8_000),
            dependencies = value.stringList("dependencies").take(32),
            dependenciesDeclared = value.optBoolean("dependenciesDeclared", false),
            permissions = value.stringList("permissions").take(32),
            releaseNotes = value.optionalString("releaseNotes")?.take(4_000),
        )
    }.getOrNull()

    private fun JSONObject.optionalString(key: String): String? =
        optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }

    private fun validArchiveUrl(raw: String): String? = SkillArchiveSources.candidates(raw, emptyList()).singleOrNull()

    private fun JSONObject.stringList(key: String): List<String> {
        val values = optJSONArray(key) ?: return emptyList()
        return buildList {
            for (index in 0 until values.length()) {
                values.optString(index).trim().takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }

    private companion object {
        const val VERSION = 1
        const val MAX_CACHE_BYTES = 64 * 1024 * 1024
        const val MAX_UPDATES = 200
        const val MAX_SOURCES = 32
        val SKILL_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val ARCHIVE_SHA = Regex("[a-fA-F0-9]{64}")
    }
}
