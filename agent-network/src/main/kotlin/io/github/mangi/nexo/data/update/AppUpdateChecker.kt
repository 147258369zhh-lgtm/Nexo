package io.github.mangi.nexo.data.update

import io.github.mangi.nexo.agent.network.NexoHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject

/** GitHub 最新 Release 信息，[version] 已去掉 tag 的 v 前缀。 */
data class AppLatestRelease(
    val version: String,
    val url: String,
)

/**
 * 应用更新检查：读取 GitHub 最新 Release 并与当前版本比较。
 *
 * 版本号遵循发版流程的 v 前缀 + 点分数字约定（v3.0.6），比较按段进行：两段都是数字时
 * 按数值比较，否则按字符串比较。当前版本的构建类型后缀（-debug）与 CI 构建元数据（+提交号）不参与比较。
 * 所有网络与响应错误统一抛 [IOException]，由调用方提示。
 */
object AppUpdateChecker {

    fun fetchLatest(sourceUrl: String = AppUpdateSourceStore.DEFAULT): AppLatestRelease {
        val normalized = AppUpdateSourceStore.normalize(sourceUrl)
        val request = Request.Builder()
            .url(normalized)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("GitHub Release 请求失败（HTTP ${response.code}）")
            }
            if (response.isRedirect) throw IOException("更新源发生重定向，已拒绝")
            val json = runCatching { JSONObject(response.body.string()) }
                .getOrElse { throw IOException("GitHub Release 响应不是有效 JSON", it) }
            return parseRelease(json)
        }
    }

    internal fun parseRelease(json: JSONObject): AppLatestRelease {
        val tag = json.optString("tag_name").trim()
        if (!stableTag.matches(tag) || json.optBoolean("draft") || json.optBoolean("prerelease")) {
            throw IOException("更新源没有正式版本")
        }
        val fileName = "Nexo-$tag.apk"
        val assets = json.optJSONArray("assets") ?: throw IOException("正式版缺少 APK")
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            if (asset.optString("name") != fileName || asset.optString("state") != "uploaded" || asset.optLong("size") <= 0L) continue
            val url = asset.optString("browser_download_url").toHttpUrlOrNull() ?: continue
            if (url.isHttps && url.host == "github.com" && url.port == 443 && url.username.isEmpty() &&
                url.password.isEmpty() && url.query == null && url.fragment == null &&
                url.pathSegments.size == 6 &&
                url.pathSegments[0] == "147258369zhh-lgtm" &&
                url.pathSegments[1].equals("Nexo", ignoreCase = true) &&
                url.pathSegments.subList(2, 6) == listOf("releases", "download", tag, fileName)) {
                return AppLatestRelease(version = tag.removePrefix("v"), url = url.toString())
            }
        }
        throw IOException("没有找到该版本的正式 APK")
    }

    private val stableTag = Regex("""v[0-9]+(?:\.[0-9]+){2,3}""")

    fun isNewer(latest: String, current: String): Boolean {
        val latestParts = latest.removePrefix("v").split('.')
        val currentParts =
            current.removePrefix("v").substringBefore('+').substringBefore('-').split('.')
        for (index in 0 until maxOf(latestParts.size, currentParts.size)) {
            val latestPart = latestParts.getOrNull(index) ?: "0"
            val currentPart = currentParts.getOrNull(index) ?: "0"
            val latestNumber = latestPart.toIntOrNull()
            val currentNumber = currentPart.toIntOrNull()
            if (latestNumber != null && currentNumber != null) {
                if (latestNumber != currentNumber) return latestNumber > currentNumber
            } else {
                val compared = latestPart.compareTo(currentPart)
                if (compared != 0) return compared > 0
            }
        }
        return false
    }

    private val client = NexoHttpClient.base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private const val USER_AGENT = "Nexo-Update-Checker"
}
