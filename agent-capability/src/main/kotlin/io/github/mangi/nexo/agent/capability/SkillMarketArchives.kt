package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.skill.GitHubSkillRepositoryParser
import io.github.mangi.nexo.agent.skill.GitLabSkillRepositoryParser
import io.github.mangi.nexo.agent.skill.GiteeSkillRepositoryParser
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.mangi.nexo.agent.skill.PublicGitLabSkillSource
import io.github.mangi.nexo.agent.skill.PublicGiteeSkillSource
import io.github.mangi.nexo.agent.skill.SkillArchiveQuota
import io.github.mangi.nexo.agent.skill.SkillArchiveQuotaException
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request

/** Archive sources and private staging for a single market instance. */
internal class SkillMarketArchives(
    private val appContext: Context,
    baseClient: OkHttpClient,
) : Closeable {
    private val archiveQuota = SkillArchiveQuota()
    val githubSource = PublicGitHubSkillSource(
        cacheRoot = appContext.cacheDir,
        baseClient = baseClient,
    )
    val gitlabSource = PublicGitLabSkillSource(appContext.cacheDir, baseClient)
    val giteeSource = PublicGiteeSkillSource(appContext.cacheDir, baseClient)
    val httpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    override fun close() {
        githubSource.close()
        gitlabSource.close()
        giteeSource.close()
    }

    inline fun <T> withRepositoryArchive(item: SkillMarketItem, block: (File, String) -> T): T {
        val ref = item.ref?.takeIf(MARKET_COMMIT_SHA::matches)
            ?: throw SkillCatalogException("MISSING_COMMIT", "来源未固定 commit，请重新搜索")
        val repository = item.repository ?: throw SkillCatalogException("MISSING_REPOSITORY", "来源缺少仓库信息")
        return when (item.sourceType) {
            SkillSourceType.GITHUB_REPOSITORY ->
                githubSource.downloadArchive(GitHubSkillRepositoryParser.parse(repository).copy(ref = ref))
                    .use { block(it.file, verifyCommit(ref, it.commitSha)) }
            SkillSourceType.GITLAB_REPOSITORY ->
                gitlabSource.downloadArchive(GitLabSkillRepositoryParser.parse(repository).copy(ref = ref))
                    .use { block(it.file, verifyCommit(ref, it.commitSha)) }
            SkillSourceType.GITEE_REPOSITORY ->
                giteeSource.downloadArchive(GiteeSkillRepositoryParser.parse(repository).copy(ref = ref))
                    .use { block(it.file, verifyCommit(ref, it.commitSha)) }
            else -> throw SkillCatalogException("UNSUPPORTED_SOURCE", "不支持的 Skill 来源类型")
        }
    }

    private fun verifyCommit(expected: String, resolved: String): String {
        if (expected != resolved) throw SkillCatalogException("CHECKSUM_MISMATCH", "下载归档的 commit 与固定版本不一致")
        return resolved
    }

    fun downloadHttpArchive(
        item: SkillMarketItem,
        isCancelled: () -> Boolean,
    ): DownloadedArchive {
        val urls = SkillArchiveSources.candidates(item.archiveUrl, item.archiveMirrors)
        if (urls.isEmpty()) throw SkillCatalogException("INVALID_ARCHIVE_URL", "Skill 归档地址无效")
        var lastFailure: Throwable? = null
        urls.forEach { url ->
            if (isCancelled()) throw SkillCatalogException("INSTALL_CANCELLED", "Skill 安装已取消")
            try {
                return downloadHttpArchive(url, item.archiveSha256, isCancelled)
            } catch (failure: Throwable) {
                failure.rethrowMarketCancellation()
                if (isCancelled() || (failure as? SkillCatalogException)?.code == "INSTALL_CANCELLED") throw failure
                lastFailure = failure
            }
        }
        throw (lastFailure ?: SkillCatalogException("SOURCE_UNAVAILABLE", "所有 Skill 下载地址均不可用"))
    }

    fun materializeLocalArchive(
        openStream: () -> InputStream,
        isCancelled: () -> Boolean,
    ): DownloadedArchive {
        val directory = File(appContext.filesDir, ".nexo-skill-root-staging")
        ensureSafeDirectory(directory)
        val file = File.createTempFile("nexo-local-skill-", ".zip", directory)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val total = copyStagedArchive(openStream, file, digest, isCancelled)
            if (total == 0L) {
                throw SkillCatalogException("EMPTY_ARCHIVE", "Skill 归档为空")
            }
            return DownloadedArchive(
                file,
                digest.digest().joinToString("") { byte ->
                    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
                },
            )
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    private fun downloadHttpArchive(
        url: String,
        expectedSha256: String?,
        isCancelled: () -> Boolean,
    ): DownloadedArchive {
        val directory = File(appContext.cacheDir, "capability-center/downloads")
        ensureSafeDirectory(directory)
        val file = File.createTempFile("nexo-skill-market-", ".zip", directory)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/zip, application/octet-stream")
                .header("User-Agent", "Nexo-Capability-Center/1")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (response.isRedirect) {
                    throw SkillCatalogException("ARCHIVE_REDIRECT", "归档下载发生重定向，已拒绝")
                }
                if (!response.isSuccessful) {
                    throw SkillCatalogException(
                        "ARCHIVE_HTTP_ERROR",
                        "归档下载失败（HTTP " + response.code + "）",
                    )
                }
                val total = copyStagedArchive(
                    openStream = { response.body.byteStream() },
                    target = file,
                    digest = digest,
                    isCancelled = isCancelled,
                    declaredBytes = response.body.contentLength(),
                )
                if (total == 0L) {
                    throw SkillCatalogException("EMPTY_ARCHIVE", "Skill 归档为空")
                }
            }
            val actual = digest.digest().joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }
            expectedSha256?.let { expected ->
                if (actual != expected) {
                    throw SkillCatalogException(
                        "CHECKSUM_MISMATCH",
                        "Skill 归档校验失败，文件可能已损坏或被替换",
                    )
                }
            }
            return DownloadedArchive(file, actual)
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    private fun copyStagedArchive(
        openStream: () -> InputStream,
        target: File,
        digest: MessageDigest,
        isCancelled: () -> Boolean,
        declaredBytes: Long = -1L,
    ): Long = try {
        archiveQuota.copyArchive(
            openStream = openStream,
            target = target,
            declaredBytes = declaredBytes,
            digest = digest,
            checkCancelled = {
                if (isCancelled()) {
                    throw SkillCatalogException("INSTALL_CANCELLED", "Skill 安装已取消")
                }
            },
        )
    } catch (failure: SkillArchiveQuotaException) {
        throw SkillCatalogException(failure.reason.name, failure.message.orEmpty(), failure)
    }

    private fun ensureSafeDirectory(directory: File) {
        val path = directory.toPath()
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw SkillCatalogException("CACHE_UNSAFE", "Skill 下载缓存目录不安全")
            }
            return
        }
        if ((!directory.mkdirs() && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) || Files.isSymbolicLink(path)) {
            throw SkillCatalogException("CACHE_UNAVAILABLE", "无法创建 Skill 下载缓存")
        }
    }

    data class DownloadedArchive(
        val file: File,
        val sha256: String,
    )

}
