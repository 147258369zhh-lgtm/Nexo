package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.tool.ToolPreconditionException
import java.io.File
import org.json.JSONObject

object Plugin2Development {
    data class DevelopmentProof(val digest: ByteArray, val verification: String)

    fun prepareDevelopment(dir: File, expectedId: String?, sample: JSONObject?,
        verifySample: (File, Plugin2Manifest, JSONObject) -> String): DevelopmentProof {
        val report = Plugin2Validator.validateDirectory(dir)
        val manifest = report.manifest
        if (!report.ok || manifest == null) {
            throw ToolPreconditionException(report.code ?: "PLUGIN2_VALIDATION_FAILED", "插件校验失败：${report.errors.joinToString("；")}")
        }
        if (expectedId != null && manifest.id != expectedId) {
            throw ToolPreconditionException("PLUGIN2_ID_MISMATCH", "开发目录插件 ID（${manifest.id}）与目标（$expectedId）不一致")
        }
        val digest = GitHubPluginProject.digest(dir)
        if (Plugin2Scaffold.isStarterOnly(dir)) {
            val expectedEntries = expectedEntryFiles(manifest, manifest.appType)
            throw ToolPreconditionException(
                "PLUGIN2_STARTER_ONLY",
                "PLUGIN2_STARTER_ONLY：示例骨架没有实现用户需求，请先修改入口文件（${expectedEntries.joinToString("、")}）后再安装。",
            )
        }
        val verification = if (sample == null) "static_validation_only" else verifySample(dir, manifest, sample)
        if (!digest.contentEquals(GitHubPluginProject.digest(dir))) {
            throw ToolPreconditionException("PLUGIN2_DIR_CHANGED", "已检查的插件文件发生变化，请重试")
        }
        return DevelopmentProof(digest, verification)
    }

    internal fun resolveSourceDir(store: Plugin2Store, rawPath: String, pluginId: String): File {
        if (rawPath.isNotEmpty()) {
            val direct = File(rawPath)
            if (direct.isDirectory) return direct
            val underDev = File(store.devRoot, rawPath)
            if (underDev.isDirectory) return underDev
        }
        if (pluginId.isNotEmpty()) {
            val fromRegistry = store.findRecord(pluginId)?.sourcePath?.let(::File)
            if (fromRegistry != null && fromRegistry.isDirectory) return fromRegistry
            val folder = File(store.devRoot, safeFolderName(pluginId))
            if (folder.isDirectory) return folder
        }
        throw ToolPreconditionException("PLUGIN2_DIR_NOT_FOUND", "找不到插件目录：${rawPath.ifEmpty { pluginId }}")
    }

    internal fun safeFolderName(pluginId: String): String =
        pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_")

    internal fun expectedEntryFiles(manifest: Plugin2Manifest?, templateOrAppType: String): List<String> = buildList {
        manifest?.primaryEntryPage()?.let { add(it) }
        manifest?.runtime?.entry?.let { add(it) }
        when {
            isNotEmpty() -> Unit
            templateOrAppType == "tool-only" || templateOrAppType == "tool_only" -> {
                add("dist/main.js"); add("schemas/execute.input.json")
            }
            else -> {
                add("pages/index.html"); add("pages/app.js"); add("pages/app.css")
            }
        }
    }.distinct()
}
