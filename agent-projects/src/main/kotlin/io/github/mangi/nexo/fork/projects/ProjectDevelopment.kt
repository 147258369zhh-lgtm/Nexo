package io.github.mangi.nexo.fork.projects

import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.json.JSONObject

object ProjectDevelopment {
    fun github(input: String): ProjectDraft {
        val url = input.trim().trimEnd('/').removeSuffix(".git")
        require(url.matches(Regex("https://github[.]com/[A-Za-z0-9_-][A-Za-z0-9_.-]*/[A-Za-z0-9_-][A-Za-z0-9_.-]*"))) {
            "请输入不含凭据的 GitHub HTTPS 仓库地址"
        }
        return ProjectDraft(url.substringAfterLast('/'), "github", url.lowercase(), url, "APP_WORKSPACE")
    }

    fun local(name: String) = ProjectDraft(name, "app", "local:${UUID.randomUUID()}", name, "APP_WORKSPACE")

    fun directory(uri: Uri): ProjectDraft {
        require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
        val name = DocumentsContract.getTreeDocumentId(uri).substringAfterLast('/').substringAfterLast(':')
            .ifBlank { uri.authority ?: "目录" }
        return ProjectDraft(name, "saf", uri.toString(), name, "SAF")
    }

    fun statusLabel(status: String): String {
        val lines = status.lineSequence().filter(String::isNotBlank).toList()
        val branch = lines.firstOrNull()?.removePrefix("## ")?.substringBefore("...")
            ?.removePrefix("No commits yet on ")?.takeIf { it.isNotBlank() } ?: return "待检查"
        return "$branch · ±${lines.size - 1} 文件"
    }
}

fun ProjectWorkspace.projectFile(path: String): File {
    ensurePrepared()
    val root = File(binding.hostPath).canonicalFile
    var current = root
    if (path.isNotEmpty()) path.split('/').forEach {
        require(it.isNotBlank() && it != "." && it != ".." && !it.equals(".git", true) && '\\' !in it)
        current = File(current, it)
        require(!Files.isSymbolicLink(current.toPath()))
    }
    return current.canonicalFile.also { require(it.toPath().startsWith(root.toPath())) }
}

fun ProjectWorkspace.entries(path: String): List<Pair<String, Boolean>> =
    entriesWithSize(path).map { (path, directory, _) -> path to directory }

fun ProjectWorkspace.entriesWithSize(path: String): List<Triple<String, Boolean, Long?>> {
    val folder = projectFile(path)
    val root = File(binding.hostPath)
    return checkNotNull(folder.listFiles()) { "无法读取目录" }
        .filter { !it.name.equals(".git", true) && !Files.isSymbolicLink(it.toPath()) }
        .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
        .map {
            val directory = it.isDirectory
            Triple(it.relativeTo(root).invariantSeparatorsPath, directory, if (directory) null else it.length())
        }
}

suspend fun ProjectGitSession.perform(action: String, value: String = "", body: String = ""): String {
    val args = JSONObject().put("action", action)
    when (action) {
        "checkout", "create_branch" -> args.put("branch", value)
        "clone" -> args.put("url", ProjectDevelopment.github(value).rootDisplayName)
        "commit" -> args.put("message", value)
        "create_pull_request" -> args.put("title", value).put("body", body)
        "restore_snapshot" -> args.put("snapshot_id", value)
    }
    val result = JSONObject(execute(args))
    check(result.optBoolean("ok")) { result.optString("stderr").ifBlank { "Git 操作失败" } }
    return result.optString("stdout")
}
