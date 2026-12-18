package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.terminal.LinuxPackageProfiles
import io.github.zhh_lgtm.nexo.kernel.api.PluginRuntimeFence
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption

internal data class Plugin2ValidationReport(
    val ok: Boolean,
    val manifest: Plugin2Manifest?,
    val errors: List<String>,
    val warnings: List<String>,
    val pluginId: String? = manifest?.id,
    val version: String? = manifest?.version,
    val code: String? = if (ok) null else "PLUGIN2_VALIDATION_FAILED",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ok", ok)
        .put("plugin_id", pluginId ?: JSONObject.NULL)
        .put("version", version ?: JSONObject.NULL)
        .apply { code?.let { put("code", it) } }
        .put("errors", org.json.JSONArray(errors))
        .put("warnings", org.json.JSONArray(warnings))
}

/**
 * 安装/热更前防坑静态体检器：提前拦住常见致命错误（路径越界、禁用二进制、
 * 写错 slot、缺 runtime、providers 漏 resident:true、HTML 页面误写相对桥路径）。
 */
internal object Plugin2Validator {
    private val BANNED_EXTENSIONS = setOf("so", "dex", "apk", "jar", "wasm", "class", "exe", "dll")
    private val SDK_ASSETS = setOf("nexo.js", "aicode.js", "nexo-ui.js", "nexo-map.js", "nexo-map.css", "theme.css", "ui.css")
    private val NON_LOCAL_REFERENCE = Regex("^(?:[A-Za-z][A-Za-z0-9+.-]*:|//)")
    private val EXTERNAL_HTTP_REFERENCE = Regex("^(?:https?://|//)", RegexOption.IGNORE_CASE)
    private val UNSAFE_FOLDER_CHAR = Regex("[^A-Za-z0-9._-]")
    private const val MAX_FILE_COUNT = 500
    private const val MAX_TOTAL_BYTES = 24L * 1024L * 1024L

    fun validateDirectory(dir: File, devRoot: File? = null): Plugin2ValidationReport {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        if (!dir.isDirectory) {
            return Plugin2ValidationReport(false, null, listOf("目录不存在：${dir.path}"), emptyList())
        }
        val manifestFile = File(dir, "plugin.json")
        if (!Files.isRegularFile(manifestFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return Plugin2ValidationReport(false, null, listOf("包根目录缺少 plugin.json"), emptyList())
        }

        val canonicalRoot = dir.canonicalFile.toPath()
        var totalFiles = 0
        var totalBytes = 0L
        dir.walkTopDown()
            .onEnter { folder ->
                val allowed = !Files.isSymbolicLink(folder.toPath()) &&
                    folder.canonicalFile.toPath().startsWith(canonicalRoot)
                if (!allowed) errors += "检测到路径越界或非法链接：${folder.name}"
                allowed
            }
            .onFail { folder, _ -> errors += "无法读取包目录：${folder.name}" }
            .filterNot { it.isDirectory }
            .forEach { file ->
                if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    !file.canonicalFile.toPath().startsWith(canonicalRoot)) {
                    errors += "检测到路径越界或非法链接：${file.name}"
                    return@forEach
                }
                totalFiles++
                totalBytes += file.length()
                val ext = file.extension.lowercase()
                if (ext in BANNED_EXTENSIONS) {
                    errors += "不允许打包可执行/二进制文件：${file.relativeTo(dir).invariantSeparatorsPath}"
                }
            }
        if (totalFiles > MAX_FILE_COUNT) errors += "文件数量超过上限 ($MAX_FILE_COUNT)：$totalFiles"
        if (totalBytes > MAX_TOTAL_BYTES) errors += "插件总体积超过上限 24MB"

        val root = try {
            JSONObject(manifestFile.readText(Charsets.UTF_8))
        } catch (err: org.json.JSONException) {
            errors += "plugin.json 解析失败：${err.message ?: err.javaClass.simpleName}"
            return Plugin2ValidationReport(false, null, errors, warnings, code = "PLUGIN2_MANIFEST_PARSE_FAILED")
        } catch (_: java.io.IOException) {
            errors += "无法读取 plugin.json"
            return Plugin2ValidationReport(false, null, errors, warnings)
        }
        fun manifestString(key: String): String? = (root.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
        val pluginId = manifestString("id")
        val version = manifestString("version")
        Plugin2ManifestParser.unknownStyleTokens(root).forEach { warnings += "未知 styleTokens 键：$it" }
        if (pluginId != null && devRoot != null && canonicalRoot.parent == devRoot.canonicalFile.toPath() &&
            dir.name != pluginId.replace(UNSAFE_FOLDER_CHAR, "_")) {
            warnings += "plugin.json 的 id（$pluginId）与开发目录名称（${dir.name}）不一致"
        }
        val manifest = try {
            Plugin2ManifestParser.parse(root)
        } catch (err: IllegalArgumentException) {
            errors += "plugin.json 校验失败：${err.message ?: err.javaClass.simpleName}"
            return Plugin2ValidationReport(false, null, errors, warnings, pluginId, version)
        } catch (err: org.json.JSONException) {
            errors += "plugin.json 校验失败：${err.message ?: err.javaClass.simpleName}"
            return Plugin2ValidationReport(false, null, errors, warnings, pluginId, version)
        }

        fun checkRelFile(rel: String, label: String, requiredExt: Set<String>? = null): File? {
            if (rel.startsWith("/") || ".." in rel.split('/')) {
                errors += "$label 必须是包内安全相对路径：$rel"
                return null
            }
            val target = File(dir, rel)
            if (!Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                !target.canonicalFile.toPath().startsWith(canonicalRoot)) {
                errors += "$label 指向的文件不存在：$rel"
                return null
            }
            if (requiredExt != null && target.extension.lowercase() !in requiredExt) {
                errors += "$label 扩展名不符合要求（期望 ${requiredExt.joinToString("/")}）：$rel"
            }
            return target
        }

        manifest.runtime?.let { rt ->
            checkRelFile(rt.entry, "runtime.entry")
        }

        val needsRuntime = manifest.contributes.tools.isNotEmpty() ||
            manifest.contributes.hooks.isNotEmpty() ||
            manifest.triggers.isNotEmpty() ||
            manifest.watchers.isNotEmpty() ||
            manifest.contributes.screens.any { it.handler != null } ||
            manifest.contributes.uiEntries.any { it.handler != null } ||
            manifest.contributes.commands.any { it.handler != null }

        if (needsRuntime && manifest.runtime == null) {
            errors += "声明了 tools / hooks / triggers / watchers / handler，但未配置 runtime"
        }
        if (manifest.contributes.providers.isNotEmpty() && manifest.runtime?.resident != true) {
            warnings += "contributes.providers 建议设置 runtime.resident=true，否则后台服务可能被回收导致模型接口断连"
        }
        val runtime = manifest.runtime
        if (runtime?.resident == true && runtime.type == Plugin2RuntimeTypes.QUICKJS) {
            warnings += "QuickJS 沙箱按次隔离运行，runtime.resident=true 仅对 Python/Node 后端生效"
        }
        val rawWatchers = root.optJSONArray("watchers") ?: root.optJSONObject("contributes")?.optJSONArray("watchers")
        if (rawWatchers != null) {
            for (i in 0 until rawWatchers.length()) {
                val obj = rawWatchers.optJSONObject(i) ?: continue
                if (obj.has("intervalMinutes") && !obj.isNull("intervalMinutes")) {
                    val requested = obj.optInt("intervalMinutes", Plugin2WatcherRef.DEFAULT_INTERVAL_MINUTES)
                    if (requested < Plugin2WatcherRef.MIN_INTERVAL_MINUTES) {
                        val wid = obj.optString("id", "watcher_$i").ifBlank { "watcher_$i" }
                        warnings += "watchers[$wid].intervalMinutes=$requested 小于 15 分钟，已钳位为 15 分钟"
                    }
                }
            }
        }
        if (manifest.requires.linuxProfiles.isNotEmpty()) {
            val knownProfiles = LinuxPackageProfiles.ALL.map { it.id }.toSet()
            manifest.requires.linuxProfiles.filterNot(knownProfiles::contains).forEach { unknown ->
                warnings += "requires.linuxProfiles 包含未知环境包：$unknown"
            }
        }
        manifest.permissions.forEach { perm ->
            when {
                perm in MiniAppPermissions.FORBIDDEN_HOST_PRIVILEGES ->
                    errors += "插件禁止申请宿主高危权限：$perm"
                perm !in MiniAppPermissions.ALL ->
                    errors += "未知插件权限：$perm"
            }
        }

        manifest.contributes.tools.forEach { t ->
            val schemaFile = checkRelFile(t.inputSchema, "tools[${t.id}].inputSchema", setOf("json"))
            if (schemaFile != null) {
                runCatching { JSONObject(schemaFile.readText(Charsets.UTF_8)) }
                    .onFailure { errors += "tools[${t.id}].inputSchema 不是合法 JSON：${it.message}" }
            }
            t.ui?.takeIf { !it.startsWith("ui://") }?.let { uiPath ->
                checkRelFile(uiPath, "tools[${t.id}].ui")
            }
        }

        val htmlDomainFence = PluginRuntimeFence(
            trustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
            allowedDomains = manifest.network.allowedDomains.toSet(),
        )

        fun checkHtmlBridge(file: File, rel: String) {
            val elements = Jsoup.parse(file, Charsets.UTF_8.name()).select("script[src], link[href]")
            val seen = mutableSetOf<String>()
            for (el in elements) {
                val tag = el.normalName()
                val reference = el.attr(if (tag == "script") "src" else "href").trim()
                if (reference.isEmpty() || !seen.add("$tag:$reference")) continue
                if (EXTERNAL_HTTP_REFERENCE.containsMatchIn(reference)) {
                    val normalizedUrl = if (reference.startsWith("//")) "https:$reference" else reference
                    val host = runCatching { URI(normalizedUrl).host }.getOrNull()
                        ?.let(PluginRuntimeFence::normalizeHost)
                        .orEmpty()
                    val declared = host.isNotEmpty() && htmlDomainFence.isDomainAllowed(host)
                    if (tag == "script") {
                        warnings += if (!declared) {
                            "$rel 中的外部脚本 $reference（域名 ${host.ifEmpty { "unknown" }}）未在 network.allowedDomains 声明，且页面 CSP 禁止外部脚本，请改为本地脚本或 /__nexo/nexo-map.js"
                        } else {
                            "$rel 中的外部脚本 $reference 将被页面 CSP（script-src 'self'）拦截，请打包至插件本地或使用 /__nexo/nexo-map.js"
                        }
                    } else if (!declared) {
                        warnings += "$rel 中的外部资源 $reference（域名 ${host.ifEmpty { "unknown" }}）未在 network.allowedDomains 声明，运行时将被拦截"
                    }
                    continue
                }
                if (NON_LOCAL_REFERENCE.containsMatchIn(reference)) continue
                val path = reference.substringBefore('?').substringBefore('#')
                val asset = path.substringAfterLast('/')
                if (asset !in SDK_ASSETS || path == "/__nexo/$asset" || path == "/__aicode/$asset") continue
                val supportedAsset = if (asset == "aicode.js") "nexo.js" else asset
                warnings += "$rel 中的 SDK 引用 $reference 应改为 /__nexo/$supportedAsset"
            }
        }

        manifest.miniApp?.let { mini ->
            checkRelFile(mini.entry, "miniApp.entry", setOf("html", "htm"))?.let { checkHtmlBridge(it, mini.entry) }
            if (mini.displayMode !in setOf("immersive", "standard")) {
                errors += "miniApp.displayMode 无效：${mini.displayMode}"
            }
            if (mini.schemaVersion < 1) {
                errors += "miniApp.schemaVersion 必须 >= 1"
            }
            mini.permissions.forEach { perm ->
                when {
                    perm in MiniAppPermissions.FORBIDDEN_HOST_PRIVILEGES ->
                        errors += "Mini App 禁止申请宿主高危权限：$perm"
                    perm !in MiniAppPermissions.ALL ->
                        errors += "未知 Mini App 权限：$perm"
                }
            }
        }

        manifest.contributes.uiEntries.forEach { entry ->
            entry.page?.let { rel ->
                val f = checkRelFile(rel, "uiEntries[${entry.id}].page", setOf("html", "htm"))
                if (f != null) checkHtmlBridge(f, rel)
            }
        }
        manifest.contributes.configPage?.let { rel ->
            val f = checkRelFile(rel, "contributes.configPage", setOf("html", "htm"))
            if (f != null) checkHtmlBridge(f, rel)
        }
        manifest.contributes.screens.forEachIndexed { index, scr ->
            scr.file?.let { rel ->
                val label = "screens[$index].file"
                val f = checkRelFile(rel, label, setOf("json"))
                if (f != null) {
                    runCatching {
                        val doc = JSONObject(f.readText(Charsets.UTF_8))
                        require(doc.optInt("v", -1) == 1) { "DSL v 必须为 1" }
                        require(doc.optJSONObject("root") != null) { "缺少 root 节点" }
                    }.onFailure { errors += "$label 无效：${it.message}" }
                }
            }
        }
        manifest.contributes.skills.forEach { checkRelFile(it.file, "skills[${it.id}].file", setOf("md")) }
        manifest.contributes.agents.forEach { checkRelFile(it.file, "agents[${it.id}].file", setOf("md")) }
        manifest.contributes.mcp.forEach { checkRelFile(it.file, "mcp[${it.id}].file", setOf("json")) }

        return Plugin2ValidationReport(
            ok = errors.isEmpty(),
            manifest = manifest,
            errors = errors,
            warnings = warnings,
        )
    }
}
