package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.skill.GitHubPluginManifest
import io.github.mangi.nexo.agent.skill.GitHubSkillRepository
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.zhh_lgtm.nexo.kernel.api.PluginSecurityAuditReport
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import org.json.JSONObject

class GitHubPluginProject(
    val token: String,
    val sourceUrl: String,
    val directory: File,
    val manifest: Plugin2Manifest,
    val digest: ByteArray,
    val auditReport: PluginSecurityAuditReport = Plugin2SecurityAuditor.auditDirectory(directory, "github", manifest),
) : Closeable {
    val trustTier: PluginTrustTier get() = PluginTrustTier.THIRD_PARTY_IMPORTED
    override fun close() {
        if (Files.notExists(directory.toPath())) return
        Files.walk(directory.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    companion object {
        fun prepare(context: Context, source: PublicGitHubSkillSource, repository: GitHubSkillRepository,
            commit: String, candidate: GitHubPluginManifest, expected: Plugin2Manifest): GitHubPluginProject {
            val staging = Files.createTempDirectory(context.cacheDir.toPath(), "github-plugin-").toFile()
            try {
                source.downloadArchive(repository.copy(ref = commit)).use { archive ->
                    GitHubPluginArchive.extract(archive.file, repository.repository, commit, candidate.directory, staging, candidate.blobSha)
                }
                val report = Plugin2Validator.validateDirectory(staging)
                require(report.ok && report.manifest == expected) { "插件项目未通过完整目录校验" }
                val url = HttpUrl.Builder().scheme("https").host("github.com").addPathSegment(repository.owner)
                    .addPathSegment(repository.repository).addPathSegment("tree").addPathSegment(commit)
                if (candidate.directory != ".") candidate.directory.split('/').forEach(url::addPathSegment)
                return GitHubPluginProject(UUID.randomUUID().toString(), url.build().toString(), staging, expected, digest(staging))
            } catch (failure: Throwable) {
                staging.deleteRecursively()
                throw failure
            }
        }

        fun digest(directory: File): ByteArray {
            val sum = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val files = directory.walkTopDown().onEach { require(!Files.isSymbolicLink(it.toPath())) }
                .filter { it.isFile }.sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
            for (file in files) {
                sum.update(file.relativeTo(directory).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
                sum.update(0.toByte())
                val content = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        content.update(buffer, 0, count)
                    }
                }
                sum.update(content.digest())
            }
            return sum.digest()
        }

    }
}

fun verifyGitHubPluginSample(
    directory: File,
    manifest: Plugin2Manifest,
    sample: JSONObject?,
    invoke: (String, String, JSONObject) -> JSONObject,
): String = verifyGitHubPluginSample(
    directory = directory,
    manifest = manifest,
    sample = sample,
    linuxInvoke = null,
    invoke = invoke,
)

fun verifyGitHubPluginSample(
    directory: File,
    manifest: Plugin2Manifest,
    sample: JSONObject?,
    linuxInvoke: ((File, Plugin2Manifest, String, JSONObject) -> JSONObject?)?,
    invoke: (String, String, JSONObject) -> JSONObject,
): String {
    val runtime = manifest.runtime ?: return "declarative_files_validated"
    val entry = File(directory, runtime.entry).canonicalFile
    require(entry.toPath().startsWith(directory.canonicalFile.toPath()) && entry.isFile) {
        "插件运行入口文件缺失或越界：${runtime.entry}"
    }
    if (runtime.type == Plugin2RuntimeTypes.PYTHON || runtime.type == Plugin2RuntimeTypes.JAVASCRIPT) {
        val source = entry.readText(Charsets.UTF_8)
        require(source.isNotBlank()) { "插件运行入口文件为空：${runtime.entry}" }
        if (sample == null || !sample.has("expected")) {
            return "linux_manifest_validated"
        }
        val toolId = sample.optString("tool").trim()
        val explicitHandler = sample.optString("handler").trim()
        val resolvedHandler = when {
            toolId.isNotEmpty() -> {
                val tool = manifest.contributes.tools.singleOrNull { it.id == toolId }
                require(tool != null) { "样例未选择已声明的插件工具" }
                tool.handler
            }
            explicitHandler.isNotEmpty() -> {
                val declaredHandlers = buildSet {
                    manifest.contributes.tools.forEach { add(it.handler) }
                    manifest.watchers.forEach { add(it.handler) }
                    manifest.triggers.forEach { add(it.handler) }
                    manifest.contributes.commands.mapNotNullTo(this) { it.handler }
                    manifest.contributes.uiEntries.mapNotNullTo(this) { it.handler }
                }
                require(declaredHandlers.isEmpty() || explicitHandler in declaredHandlers) {
                    "样例 handler 未在插件清单声明：$explicitHandler"
                }
                explicitHandler
            }
            else -> return "linux_manifest_validated"
        }
        val args = sample.optJSONObject("arguments") ?: JSONObject()
        val reply = linuxInvoke?.invoke(directory, manifest, resolvedHandler, args)
            ?: return "linux_manifest_validated_runtime_pending"
        require(reply.optBoolean("ok") && reply.has("result")) { "Linux 插件样例运行失败" }
        fun jsonValue(value: Any) = Json.parseToJsonElement(org.json.JSONArray().put(value).toString())
        require(jsonValue(reply.get("result")) == jsonValue(sample.get("expected"))) { "插件样例结果与预期不一致" }
        return "ubuntu_sample_passed"
    }
    require(runtime.type == Plugin2RuntimeTypes.QUICKJS) { "不支持的插件运行时：${runtime.type}" }
    require(sample != null && sample.has("expected")) { "QuickJS 插件需要工具样例及预期结果" }
    val tool = manifest.contributes.tools.singleOrNull { it.id == sample.getString("tool") }
    require(tool != null) { "样例未选择已声明的插件工具" }
    val reply = invoke(entry.readText(Charsets.UTF_8), tool.handler, sample.getJSONObject("arguments"))
    require(reply.optBoolean("ok") && reply.has("result")) { "插件样例运行失败" }
    fun jsonValue(value: Any) = Json.parseToJsonElement(org.json.JSONArray().put(value).toString())
    require(jsonValue(reply.get("result")) == jsonValue(sample.get("expected"))) { "插件样例结果与预期不一致" }
    return "quickjs_sample_passed"
}
