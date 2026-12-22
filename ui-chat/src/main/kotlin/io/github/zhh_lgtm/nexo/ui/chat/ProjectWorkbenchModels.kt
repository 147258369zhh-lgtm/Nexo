package io.github.zhh_lgtm.nexo.ui.chat

import java.util.Locale

internal fun filterProjectFiles(files: List<ProjectFileRow>, query: String) =
    files.filter { it.path.substringAfterLast('/').contains(query.trim(), ignoreCase = true) }

internal fun ProjectFileRow.sizeLabel(): String {
    if (directory) return "文件夹"
    val size = bytes ?: return "—"
    return when {
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", size / 1024.0)
        else -> String.format(Locale.ROOT, "%.1f MB", size / 1048576.0)
    }
}

internal fun projectBranches(output: String): List<Pair<String, Boolean>> =
    output.lineSequence().filterNot { it.contains(" -> ") }.mapNotNull { line ->
        val name = line.drop(2).trim().removePrefix("remotes/origin/")
        if (name.isEmpty() || name.startsWith('(') || name.startsWith("remotes/")) null
        else name to line.startsWith("* ")
    }.distinctBy { it.first }.toList()

internal data class ProjectChange(val path: String, val kind: String, val diff: String, val added: Int, val removed: Int)

internal fun projectGitState(status: String): ProjectGitState = when {
    status.startsWith("UBUNTU_ENVIRONMENT_NOT_READY") -> ProjectGitState.UBUNTU_NOT_READY
    status.trimStart().startsWith("fatal: not a git repository", ignoreCase = true) -> ProjectGitState.NOT_REPOSITORY
    status.isBlank() || status.startsWith("正在检查 Git 状态") -> ProjectGitState.LOADING
    status.startsWith("##") -> ProjectGitState.REPOSITORY
    else -> ProjectGitState.ERROR
}

internal enum class ProjectGitState { LOADING, REPOSITORY, NOT_REPOSITORY, UBUNTU_NOT_READY, ERROR }

internal fun projectChanges(status: String, patch: String): List<ProjectChange> {
    val changes = linkedMapOf<String, ProjectChange>()
    status.lineSequence().filter { it.length >= 4 && !it.startsWith("##") }.forEach { line ->
        val path = line.drop(3).substringAfter(" -> ").removeSurrounding("\"")
        val code = line.take(2)
        val kind = when {
            'D' in code -> "D"
            'A' in code || code == "??" -> "A"
            else -> "M"
        }
        changes[path] = ProjectChange(path, kind, "", 0, 0)
    }
    val starts = Regex("(?m)^diff --git ").findAll(patch).map { it.range.first }.toList() + patch.length
    starts.zipWithNext().forEach { (start, end) ->
        val block = patch.substring(start, end).trimEnd()
        val lines = block.lines()
        val kind = when {
            lines.take(4).any { it.startsWith("deleted file mode") } -> "D"
            lines.take(4).any { it.startsWith("new file mode") } -> "A"
            else -> "M"
        }
        val path = lines.takeWhile { !it.startsWith("@@") }
            .firstOrNull { it.startsWith("+++ b/") || it.startsWith("+++ \"b/") }
            ?.drop(4)?.trimEnd()?.removeSurrounding("\"")?.removePrefix("b/")
            ?: lines.first().substringAfterLast(" b/").substringAfterLast("\"b/").trimEnd('"')
        val hunks = lines.dropWhile { !it.startsWith("@@") }
        changes[path] = ProjectChange(path, changes[path]?.kind ?: kind, block,
            hunks.count { it.startsWith('+') }, hunks.count { it.startsWith('-') })
    }
    return changes.values.toList()
}
