package io.github.mangi.nexo.agent.capability

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

object SkillArchiveSources {
    fun candidates(primary: String?, mirrors: List<String>): List<String> =
        (listOfNotNull(primary) + mirrors).mapNotNull { raw ->
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return@mapNotNull null
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
                uri.rawUserInfo != null || uri.rawFragment != null || uri.port !in setOf(-1, 443)) null
            else uri.toASCIIString()
        }.distinct().take(9)
}

/** 独立解析器便于在不访问网络的情况下验证来源清单格式。 */
object SkillCatalogParser {
    fun parse(root: JSONObject, source: SkillSourceDefinition): List<SkillMarketItem> {
        if (root.optString("schema") != SCHEMA) {
            throw SkillCatalogException(
                "INVALID_CATALOG_SCHEMA",
                "目录必须声明 schema=" + SCHEMA,
            )
        }
        val values = root.optJSONArray("skills") ?: JSONArray()
        if (values.length() > MAX_ITEMS) {
            throw SkillCatalogException("CATALOG_ITEM_LIMIT", "目录最多包含 500 个 Skill")
        }
        val result = buildList {
            for (index in 0 until values.length()) {
                val value = values.optJSONObject(index)
                    ?: throw SkillCatalogException("INVALID_CATALOG_ITEM", "目录条目格式无效")
                add(parseItem(value, source, index))
            }
        }
        if (result.map(SkillMarketItem::skillId).distinct().size != result.size) {
            throw SkillCatalogException("DUPLICATE_SKILL_ID", "目录包含重复 Skill id")
        }
        return result
    }

    private fun parseItem(
        value: JSONObject,
        source: SkillSourceDefinition,
        index: Int,
    ): SkillMarketItem {
        val skillId = value.optString("id").trim()
        if (!SKILL_ID.matches(skillId)) {
            throw SkillCatalogException(
                "INVALID_SKILL_ID",
                "第 " + (index + 1) + " 个 Skill id 无效",
            )
        }
        val name = visible(value.optString("name"), 1, 120)
            ?: throw SkillCatalogException("INVALID_SKILL_NAME", "Skill 名称无效：" + skillId)
        val description = visible(value.optString("description"), 0, 2_048).orEmpty()
        val archiveUrl = value.optString("archiveUrl").trim()
        if (archiveUrl.isBlank()) {
            throw SkillCatalogException(
                "MISSING_ARCHIVE_URL",
                "Skill 缺少 archiveUrl：" + skillId,
            )
        }
        val checksum = value.optString("archiveSha256").trim()
            .takeIf(String::isNotBlank)
            ?.takeIf(SHA256::matches)
            ?: if (value.has("archiveSha256") && !value.isNull("archiveSha256")) {
                throw SkillCatalogException(
                    "INVALID_CHECKSUM",
                    "Skill 校验和格式无效：" + skillId,
                )
            } else {
                null
            }
        return SkillMarketItem(
            sourceId = source.id,
            sourceName = source.name,
            sourceType = source.type,
            trust = source.trust,
            skillId = skillId,
            displayName = name,
            description = description,
            version = visible(value.optString("version"), 0, 64),
            publisher = visible(value.optString("publisher"), 0, 120),
            repository = visible(value.optString("repository"), 0, 160),
            ref = visible(value.optString("ref"), 0, 200),
            path = visible(value.optString("path"), 0, 1_000),
            archiveUrl = archiveUrl,
            archiveMirrors = stringList(value.optJSONArray("archiveMirrors"), 8, 2_048)
                .map { raw ->
                    runCatching { URI(raw) }.getOrNull()?.takeIf {
                        it.scheme.equals("https", true) && !it.host.isNullOrBlank() && it.rawUserInfo == null &&
                            it.rawFragment == null && it.port in setOf(-1, 443)
                    }?.toASCIIString() ?: throw SkillCatalogException(
                        "INVALID_ARCHIVE_URL", "Skill 镜像地址无效：$skillId",
                    )
                },
            archiveSha256 = checksum,
            tags = stringList(value.optJSONArray("tags"), 12, 40),
            usage = visible(value.optString("usage"), 0, 8_000),
            dependencies = stringList(value.optJSONArray("dependencies"), 32, 160),
            dependenciesDeclared = value.has("dependencies") && !value.isNull("dependencies"),
            permissions = stringList(value.optJSONArray("permissions"), 32, 160),
            releaseNotes = visible(value.optString("releaseNotes"), 0, 2_000),
        )
    }

    private fun visible(raw: String, min: Int, max: Int): String? {
        val value = raw.trim()
        if (value.length !in min..max) return null
        if (value.any { it.isISOControl() && it != '\n' && it != '\t' }) return null
        return value
    }

    private fun stringList(values: JSONArray?, maxItems: Int, maxLength: Int): List<String> {
        if (values == null) return emptyList()
        if (values.length() > maxItems) {
            throw SkillCatalogException("INVALID_CATALOG_ITEM", "目录列表字段超过数量上限")
        }
        return buildList {
            for (index in 0 until values.length()) {
                val item = values.optString(index).trim()
                if (item.isBlank() || item.length > maxLength || item.any(Char::isISOControl)) {
                    throw SkillCatalogException("INVALID_CATALOG_ITEM", "目录列表字段格式无效")
                }
                add(item)
            }
        }.distinct()
    }

    const val SCHEMA = "nexo-skill-catalog/v1"
    private const val MAX_ITEMS = 500
    private val SKILL_ID = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    private val SHA256 = Regex("[a-f0-9]{64}")
}
