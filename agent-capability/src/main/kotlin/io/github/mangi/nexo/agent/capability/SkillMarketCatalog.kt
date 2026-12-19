package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.skill.GitHubSkillRepository
import io.github.mangi.nexo.agent.skill.GitHubSkillRepositoryParser
import io.github.mangi.nexo.agent.skill.GitLabSkillRepositoryParser
import io.github.mangi.nexo.agent.skill.GiteeSkillRepositoryParser
import io.github.mangi.nexo.agent.skill.SkillParser
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Reads enabled sources in parallel, preserving ordering and independent source failures. */
internal class SkillMarketCatalog(
    private val sourceStore: SkillSourceStore,
    private val archives: SkillMarketArchives,
) {
    private val httpClient = archives.httpClient
    private val httpAdapter = HttpsSkillCatalogAdapter(httpClient)

    suspend fun search(query: String = ""): SkillMarketSnapshot = withContext(Dispatchers.IO) {
        val enabled = sourceStore.load().filter(SkillSourceDefinition::enabled)
        val statuses = mutableListOf<SkillSourceFetchStatus>()
        val issues = mutableListOf<SkillSourceIssue>()
        val gathered = mutableListOf<SkillMarketItem>()
        val outcomes = coroutineScope {
            enabled.map { source -> async { fetchSource(source) } }.awaitAll()
        }
        outcomes.forEach { outcome ->
            val source = outcome.source
            val failure = outcome.failure
            if (failure == null) {
                gathered += outcome.items
                statuses += SkillSourceFetchStatus(
                    sourceId = source.id,
                    sourceName = source.name,
                    succeeded = true,
                    itemCount = outcome.items.size,
                )
            } else {
                val code = (failure as? SkillCatalogException)?.code ?: "SOURCE_UNAVAILABLE"
                val message = boundedMessage(failure)
                statuses += SkillSourceFetchStatus(
                    sourceId = source.id,
                    sourceName = source.name,
                    succeeded = false,
                    itemCount = 0,
                    message = message,
                )
                issues += SkillSourceIssue(source.id, source.name, code, message)
            }
        }
        val filtered = filterMarketItems(gathered, query)
            .distinctBy(SkillMarketItem::key)
            .sortedWith(
                compareBy<SkillMarketItem> {
                    when (it.trust) {
                        SkillSourceTrust.OFFICIAL -> 0
                        SkillSourceTrust.CURATED -> 1
                        SkillSourceTrust.COMMUNITY -> 2
                        else -> 3
                    }
                }.thenBy { it.displayName.lowercase(Locale.ROOT) },
            )
        SkillMarketSnapshot(
            items = filtered,
            statuses = statuses,
            issues = issues,
            searchedAt = System.currentTimeMillis(),
        )
    }

    private suspend fun fetchSource(source: SkillSourceDefinition): SourceFetchOutcome =
        try {
            val items = when (source.type) {
                SkillSourceType.GITHUB_REPOSITORY -> fetchGitHub(source)
                SkillSourceType.GITLAB_REPOSITORY -> fetchGitLab(source)
                SkillSourceType.GITEE_REPOSITORY -> fetchGitee(source)
                SkillSourceType.HTTP_CATALOG -> httpAdapter.fetch(source)
                else -> throw SkillCatalogException(
                    "UNSUPPORTED_SOURCE",
                    "不支持的 Skill 来源类型",
                )
            }
            SourceFetchOutcome(source, items, null)
        } catch (failure: Throwable) {
            failure.rethrowMarketCancellation()
            SourceFetchOutcome(source, emptyList(), failure)
        }

    private data class SourceFetchOutcome(
        val source: SkillSourceDefinition,
        val items: List<SkillMarketItem>,
        val failure: Throwable?,
    )

    suspend fun loadDetails(item: SkillMarketItem): SkillMarketDetails = withContext(Dispatchers.IO) {
        val path = item.path
        if (item.sourceType != SkillSourceType.GITHUB_REPOSITORY || path.isNullOrBlank()) {
            return@withContext SkillMarketDetails(
                item = item,
                usage = item.usage,
                dependencies = item.dependencies,
                permissions = item.permissions,
                releaseNotes = item.releaseNotes,
            )
        }
        val repository = item.repository?.let(GitHubSkillRepositoryParser::parse)
        val ref = item.ref?.takeIf { MARKET_COMMIT_SHA.matches(it) }
        if (repository == null || ref == null) {
            return@withContext SkillMarketDetails(
                item = item,
                usage = item.usage,
                dependencies = item.dependencies,
                permissions = item.permissions,
                releaseNotes = item.releaseNotes,
                detailWarning = "来源缺少固定 commit，详情无法安全加载",
            )
        }
        val raw = runCatching {
            fetchRawSkillMarkdown(repository, ref, path)
        }.getOrElse {
            it.rethrowMarketCancellation()
            return@withContext SkillMarketDetails(
                item = item,
                usage = item.usage,
                dependencies = item.dependencies,
                permissions = item.permissions,
                releaseNotes = item.releaseNotes,
                detailWarning = "暂时无法读取 SKILL.md，安装时仍会执行完整包检查",
            )
        }
        val parsed = parseSkillMarkdown(raw)
        val name = parsed.frontmatter["name"]?.trim()?.take(120).orEmpty()
        val description = parsed.frontmatter["description"]?.trim()?.take(2_048).orEmpty()
        SkillMarketDetails(
            item = item.copy(
                displayName = name.ifBlank { item.displayName },
                description = description.ifBlank { item.description },
            ),
            usage = item.usage ?: parsed.body.trim().take(8_000).ifBlank { null },
            dependencies = item.dependencies,
            permissions = item.permissions,
            releaseNotes = item.releaseNotes,
            readmeExcerpt = parsed.body.trim().take(8_000).ifBlank { null },
        )
    }

    private fun fetchGitHub(source: SkillSourceDefinition): List<SkillMarketItem> {
        val repository = GitHubSkillRepositoryParser.resolve(
            repository = source.location,
            explicitRef = source.ref,
            explicitPath = source.path,
        )
        val inspection = archives.githubSource.inspect(repository)
        return inspection.candidates.map { candidate ->
            SkillMarketItem(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = source.type,
                trust = source.trust,
                skillId = SkillParser.sanitizeSkillId(candidate.name, null),
                displayName = prettySkillName(candidate.name),
                description = "来自 " + inspection.repository + " 的 Skill，安装前按需读取正文",
                publisher = inspection.repository.substringBefore('/'),
                repository = inspection.repository,
                ref = inspection.commitSha,
                path = candidate.path,
                tags = candidate.path
                    .split('/')
                    .dropLast(1)
                    .filter(String::isNotBlank)
                    .takeLast(4),
            )
        }
    }

    private fun fetchGitLab(source: SkillSourceDefinition): List<SkillMarketItem> {
        val repository = GitLabSkillRepositoryParser.resolve(source.location, source.ref, source.path)
        val inspection = archives.gitlabSource.inspect(repository)
        return inspection.candidates.map { candidate ->
            SkillMarketItem(
                sourceId = source.id, sourceName = source.name, sourceType = source.type, trust = source.trust,
                skillId = SkillParser.sanitizeSkillId(candidate.name, null), displayName = prettySkillName(candidate.name),
                description = "来自 GitLab ${inspection.repository} 的 Skill，安装前按需读取正文",
                publisher = inspection.repository.substringBefore('/'), repository = inspection.repository,
                ref = inspection.commitSha, path = candidate.path,
                tags = candidate.path.split('/').dropLast(1).filter(String::isNotBlank).takeLast(4),
            )
        }
    }

    private fun fetchGitee(source: SkillSourceDefinition): List<SkillMarketItem> {
        val repository = GiteeSkillRepositoryParser.resolve(source.location, source.ref, source.path)
        val inspection = archives.giteeSource.inspect(repository)
        return inspection.candidates.map { candidate ->
            SkillMarketItem(sourceId = source.id, sourceName = source.name, sourceType = source.type, trust = source.trust,
                skillId = SkillParser.sanitizeSkillId(candidate.name, null), displayName = prettySkillName(candidate.name),
                description = "来自 Gitee ${inspection.repository} 的 Skill，安装前按需读取正文",
                publisher = inspection.repository.substringBefore('/'), repository = inspection.repository,
                ref = inspection.commitSha, path = candidate.path,
                tags = candidate.path.split('/').dropLast(1).filter(String::isNotBlank).takeLast(4))
        }
    }

    private fun fetchRawSkillMarkdown(
        repository: GitHubSkillRepository,
        ref: String,
        path: String,
    ): String {
        val normalizedPath = GitHubSkillRepositoryParser.normalizeRelativePath(path)
        val url = okhttp3.HttpUrl.Builder()
            .scheme("https")
            .host("raw.githubusercontent.com")
            .addPathSegment(repository.owner)
            .addPathSegment(repository.repository)
            .addPathSegment(ref)
            .apply {
                normalizedPath.split('/').filter(String::isNotBlank).forEach(::addPathSegment)
            }
            .addPathSegment("SKILL.md")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Nexo-Capability-Center/1")
            .build()
        return httpClient.newCall(request).execute().use { response ->
            if (response.isRedirect) {
                throw SkillCatalogException("DETAIL_REDIRECT", "详情读取发生重定向，已拒绝")
            }
            if (!response.isSuccessful) {
                throw SkillCatalogException("DETAIL_HTTP_ERROR", "详情读取失败")
            }
            readBoundedUtf8(response.body.byteStream(), MAX_DETAIL_BYTES)
        }
    }

    private fun readBoundedUtf8(input: java.io.InputStream, limit: Int): String {
        val output = java.io.ByteArrayOutputStream()
        input.use {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                total += count
                if (total > limit) {
                    throw SkillCatalogException("DETAIL_TOO_LARGE", "远端 Skill 详情超过安全上限")
                }
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    private fun filterMarketItems(
        items: List<SkillMarketItem>,
        rawQuery: String,
    ): List<SkillMarketItem> {
        val tokens = rawQuery.trim().lowercase(Locale.ROOT)
            .split(' ')
            .filter(String::isNotBlank)
        if (tokens.isEmpty()) return items
        return items.filter { item ->
            val haystack = buildString {
                append(item.displayName)
                append(' ')
                append(item.skillId)
                append(' ')
                append(item.description)
                append(' ')
                append(item.publisher.orEmpty())
                append(' ')
                append(item.sourceName)
                append(' ')
                append(item.tags.joinToString(" "))
                append(' ')
                append(item.usage.orEmpty())
            }.lowercase(Locale.ROOT)
            tokens.all(haystack::contains)
        }
    }

    private fun prettySkillName(value: String): String = value
        .replace('-', ' ')
        .replace('_', ' ')
        .split(' ')
        .filter(String::isNotBlank)
        .joinToString(" ") { token ->
            token.replaceFirstChar { char ->
                if (char.isLowerCase()) char.titlecase(Locale.ROOT) else char.toString()
            }
        }
        .ifBlank { value }
        .take(120)

    private fun parseSkillMarkdown(raw: String): ParsedMarkdown {
        val normalized = raw.replace("\r\n", "\n")
        if (!normalized.startsWith("---\n")) {
            return ParsedMarkdown(emptyMap(), normalized.trim())
        }
        val end = normalized.indexOf("\n---", startIndex = 4)
        if (end < 0) return ParsedMarkdown(emptyMap(), normalized.trim())
        val frontmatter = normalized.substring(4, end).trim()
        val body = normalized.substring(end + 4).trim()
        return ParsedMarkdown(SkillParser.parseSimpleFrontmatter(frontmatter), body)
    }

    private data class ParsedMarkdown(
        val frontmatter: Map<String, String>,
        val body: String,
    )

    private companion object {
        const val MAX_DETAIL_BYTES = 256 * 1024
    }
}

private class HttpsSkillCatalogAdapter(
    private val client: OkHttpClient,
) {
    fun fetch(source: SkillSourceDefinition): List<SkillMarketItem> {
        val request = Request.Builder()
            .url(source.location)
            .header("Accept", "application/json")
            .header("User-Agent", "Nexo-Capability-Center/1")
            .build()
        val bytes = client.newCall(request).execute().use { response ->
            if (response.isRedirect) {
                throw SkillCatalogException("CATALOG_REDIRECT", "目录发生重定向，已拒绝")
            }
            if (!response.isSuccessful) {
                throw SkillCatalogException(
                    "CATALOG_HTTP_ERROR",
                    "目录读取失败（HTTP " + response.code + "）",
                )
            }
            if (response.body.contentLength() > MAX_CATALOG_BYTES) {
                throw SkillCatalogException("CATALOG_TOO_LARGE", "目录超过 1 MiB 上限")
            }
            response.body.byteStream().use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_CATALOG_BYTES) {
                        throw SkillCatalogException("CATALOG_TOO_LARGE", "目录超过 1 MiB 上限")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
        val root = runCatching { JSONObject(bytes.decodeToString(throwOnInvalidSequence = true)) }
            .getOrElse {
                it.rethrowMarketCancellation()
                throw SkillCatalogException("INVALID_CATALOG", "目录不是有效 JSON", it)
            }
        return SkillCatalogParser.parse(root, source)
    }

    private companion object {
        const val MAX_CATALOG_BYTES = 1024 * 1024
    }
}
